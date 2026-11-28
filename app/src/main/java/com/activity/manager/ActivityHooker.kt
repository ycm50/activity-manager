package com.activity.manager

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/**
 * LSPosed / libxposed API 102 module entry.
 *
 * Hooks `Activity.onCreate` **and** `Activity.onNewIntent` in every scoped app and records the
 * launch. The second hook exists because a `singleTop` / `singleTask` / `singleInstance`
 * activity is reused instead of recreated: launching such an app a second time fires
 * `onNewIntent` only, so an `onCreate`-only hook recorded nothing at all for those launches.
 *
 * Transport is a per-app **append-only log file**, not a ContentProvider. The provider
 * approach cannot work from a hooked process: Android 11+ package visibility prevents it
 * from resolving the module's authority (observed on-device as
 * `Failed to find provider info for <applicationId>.provider`, even with
 * `android:forceQueryable="true"`). A file is not subject to package visibility.
 *
 * Each app writes to **its own** external files directory — an app may always write there;
 * writing into the module's directory is what Android forbids. The module reads the logs
 * back through Shizuku/Sui, which holds `ext_data_rw`.
 */
class ActivityHooker : XposedModule() {

    /** Created lazily on first Activity, once the host Application is available. */
    @Volatile
    private var eventLog: HookEventLog? = null

    /** Failure log for the same host app; see [HookErrorCodec]. */
    @Volatile
    private var failureLog: HookErrorLog? = null

    /**
     * True once the framework methods have been hooked in this process.
     *
     * The targets are framework classes, so hooking them twice records every launch twice with
     * different timestamps — and line de-duplication only collapses byte-identical lines, so
     * the duplicate would survive as a real duplicate entry. The runtime creates one module
     * instance per process, so a per-instance flag is enough.
     */
    @Volatile
    private var activityHooked = false

    /**
     * True when the resume hook has been installed.
     *
     * Kept separate from [activityHooked] on purpose: a single boolean meant "the framework
     * classes have been hooked", so a second, independently failing hook (`onResume`) would
     * have been skipped entirely once the first one succeeded — the failure would be silent.
     */
    @Volatile
    private var resumeHooked = false

    /**
     * The activity instance whose create/resume pair was just recorded.
     *
     * `onCreate` is always followed by `onResume` for the same instance, so recording both
     * would double every cold start. Only an identity comparison is needed, and it must be
     * cheap: this runs on the host's main thread.
     */
    @Volatile
    private var lastCreated: Activity? = null

    /**
     * The host app's context, cached from the first recorded Activity.
     *
     * The failure log needs a context but a hook failure can happen before any Activity
     * exists; in that case there is simply nothing to report to yet.
     */
    @Volatile
    private var lastApplicationContext: android.content.Context? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "ActivityMonitor loaded into " + param.processName)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val pkg = param.packageName

        // Skip our own module package and system virtual packages
        val myPkg = moduleApplicationInfo.packageName
        if (pkg == myPkg || pkg == "system" || pkg == "android") return

        synchronized(this) {
            if (activityHooked) return

            try {
                val activityClass = Class.forName("android.app.Activity")
                val bundleClass = Class.forName("android.os.Bundle")
                val intentClass = Class.forName("android.content.Intent")

                hook(activityClass.getDeclaredMethod("onCreate", bundleClass)).intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        record(activity, HookEventKind.CREATED, activity.intent)
                    }
                    chain.proceed()
                }

                // onNewIntent is `protected`, declared on the framework Activity; it fires for
                // a reused instance and is the only signal for those launches.
                hook(activityClass.getDeclaredMethod("onNewIntent", intentClass)).intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        val intent = chain.args.firstOrNull() as? Intent
                        record(activity, HookEventKind.NEW_INTENT, intent)
                    }
                    chain.proceed()
                }

                activityHooked = true
                log(Log.INFO, TAG, "Hooked Activity.onCreate/onNewIntent in " + pkg)
            } catch (e: Throwable) {
                log(Log.WARN, TAG, "Failed to hook " + pkg + ": " + e.message)
            }

            // Installed separately: if the resume hook is missing on some ROM the create/onNewIntent
            // hooks above must still work, and the failure is reported through the same channel
            // instead of taking the whole module down with it.
            if (!resumeHooked) {
                try {
                    val activityClass = Class.forName("android.app.Activity")
                    hook(activityClass.getDeclaredMethod("onResume")).intercept { chain ->
                        val activity = chain.thisObject as? Activity
                        if (activity != null) {
                            onActivityResumed(activity)
                        }
                        chain.proceed()
                    }
                    resumeHooked = true
                    log(Log.INFO, TAG, "Hooked Activity.onResume in " + pkg)
                } catch (e: Throwable) {
                    log(Log.WARN, TAG, "Failed to hook onResume in " + pkg + ": " + e.message)
                    reportFailure(pkg, "hook onResume: " + (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    /**
     * Records a resume, unless it is the tail of a cold start that was just recorded.
     *
     * Comparing instances (not class names) is what makes this exact: a reused Activity that
     * comes back from the background is a different instance from the one that was created,
     * or the same instance long after its create, so neither is suppressed.
     */
    private fun onActivityResumed(activity: Activity) {
        if (activity === lastCreated) {
            // The create hook already reported this launch; drop the paired resume.
            lastCreated = null
            return
        }
        record(activity, HookEventKind.RESUMED, activity.intent)
    }

    /**
     * Writes why a hook could not be installed or a record could not be stored.
     *
     * Best-effort like everything else here: it must never throw. Without it the module is
     * unobservable from the outside, which is what made "this app shows nothing" impossible
     * to diagnose without a rooted logcat session.
     */
    private fun reportFailure(packageName: String, reason: String) {
        try {
            val context = lastApplicationContext ?: return
            val log = failureLog ?: synchronized(this) {
                failureLog ?: HookErrorLog(context).also { failureLog = it }
            }
            log.append(System.currentTimeMillis(), packageName, reason)
        } catch (_: Throwable) {
            // Diagnostics must never be the reason the host app breaks.
        }
    }

    /**
     * Best-effort write. Runs on the host app's main thread during Activity startup, so it
     * must never throw or block noticeably — every platform call below is individually
     * guarded, because a single unexpected `SecurityException` would break the host app.
     */
    private fun record(activity: Activity, kind: HookEventKind, intent: Intent?) {
        if (kind == HookEventKind.CREATED) lastCreated = activity
        try {
            val app = activity.applicationContext ?: return
            lastApplicationContext = app
            val log = eventLog ?: synchronized(this) {
                eventLog ?: HookEventLog(app).also { eventLog = it }
            }
            val stored = log.append(
                HookEvent(
                    timestamp = System.currentTimeMillis(),
                    packageName = app.packageName,
                    activityClass = activity.javaClass.name,
                    kind = kind,
                    intentAction = intent?.action,
                    // A deep link routinely carries credentials in its query/fragment; the
                    // extras digest is masked but this field used to be written verbatim.
                    intentData = intent?.dataString?.let { SensitiveUri.redact(clamp(it, MAX_DATA_LENGTH)) },
                    referrer = describeReferrer(runCatching { activity.referrer }.getOrNull()),
                    launchedFromPackage = runCatching {
                        activity.launchedFromPackage?.takeIf { it.isNotEmpty() }
                    }.getOrNull(),
                    taskId = runCatching { activity.taskId }.getOrNull(),
                    processName = runCatching { Application.getProcessName() }.getOrNull(),
                    extrasSummary = describeExtras(intent)
                )
            )
            if (!stored) {
                // The write failed (host blocks external storage). Silently dropping it is how
                // "this app records nothing" used to be undiagnosable.
                reportFailure(app.packageName, "events.log write rejected")
            }
        } catch (t: Throwable) {
            // Never break the host app because of monitoring — but leave a trace.
            reportFailure(activity.packageName, "record " + kind.wire + ": " +
                (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * Normalises `getReferrer()` to something readable.
     *
     * It is normally `android-app://<package>`, in which case the package alone is the useful
     * part; a web referrer is kept as-is (truncated).
     */
    private fun describeReferrer(uri: Uri?): String? {
        if (uri == null) return null
        return try {
            if (uri.scheme == "android-app") {
                uri.host?.takeIf { it.isNotEmpty() }
            } else {
                // A web referrer is the other place a token can arrive from.
                SensitiveUri.redact(clamp(uri.toString(), MAX_DATA_LENGTH))
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Builds a small digest of the intent extras: `key:value` pairs, scalars only.
     *
     * Parcelables and serializables are skipped deliberately — reading them can run arbitrary
     * app code, and the values would be meaningless in a log anyway. Sensitive keys are
     * masked and values clamped by [SensitiveKeys].
     */
    private fun describeExtras(intent: Intent?): String? {
        val extras = intent?.extras ?: return null
        return try {
            val keys = extras.keySet()
            if (keys.isEmpty()) return null

            val parts = ArrayList<Pair<String, String>>(minOf(keys.size, MAX_EXTRA_FIELDS))
            for (key in keys) {
                if (parts.size >= MAX_EXTRA_FIELDS) break
                val value = when (val raw = extras.get(key)) {
                    is String -> raw
                    is Int -> raw.toString()
                    is Long -> raw.toString()
                    is Boolean -> raw.toString()
                    is Short -> raw.toString()
                    is Byte -> raw.toString()
                    is Char -> raw.toString()
                    is Float -> raw.toString()
                    is Double -> raw.toString()
                    else -> continue
                }
                parts += key to SensitiveKeys.display(key, value)
            }
            if (parts.isEmpty()) null else HookExtras.encodeSummary(parts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun clamp(value: String, max: Int): String =
        if (value.length <= max) value else value.substring(0, max) + "…"

    companion object {
        const val TAG = "ActivityMonitor"

        /** Kept small: this runs on the host's main thread during startup. */
        private const val MAX_EXTRA_FIELDS = 5

        /** Intent data / web referrer are truncated before the 512-char field cap applies. */
        private const val MAX_DATA_LENGTH = 200
    }
}
