package com.activity.manager

/**
 * Read-only view of "why is something missing", built from the logs that already exist.
 *
 * Two failure modes used to be indistinguishable from the UI: a scoped app that never wrote an
 * event (because the hook did not install in its process, or because nothing was launched) and
 * a scoped app whose writes were rejected. [HookErrorCodec] covers the second; this covers the
 * first by comparing the framework's scope with the log files that actually exist.
 *
 * Pure, so [DiagnosticsTest] can pin the classification on the JVM.
 */
object Diagnostics {

    /** One scoped package and what we know about it. */
    data class PackageStatus(
        val packageName: String,
        /** True when the app has an `activity_monitor/events.log` on disk. */
        val hasLog: Boolean,
        /** Records currently known for this package (from the in-memory list or the cache). */
        val recordCount: Int,
        /** Failure lines this app reported, newest first. */
        val errors: List<HookErrorCodec.HookError>
    ) {
        /** Nothing to show and nothing written: the hook most likely never ran here. */
        val isSilent: Boolean get() = !hasLog && recordCount == 0 && errors.isEmpty()
    }

    data class Report(
        val scopeKnown: Boolean,
        val packages: List<PackageStatus>
    ) {
        /** Scoped apps that produced neither a log nor an error. */
        val silent: List<PackageStatus> get() = packages.filter { it.isSilent }
        val withErrors: List<PackageStatus> get() = packages.filter { it.errors.isNotEmpty() }
        val totalErrors: Int get() = packages.sumOf { it.errors.size }
        val ok: Boolean get() = scopeKnown && silent.isEmpty() && totalErrors == 0
    }

    /**
     * Cross-references the scope, the log files found on disk, the records in hand and the
     * hook's own failure log.
     *
     * @param scope package names the framework reports as hooked; empty means the scope is
     *   unknown (the Xposed service has not bound yet), which is reported rather than guessed.
     * @param logPackages packages an `events.log` was found for.
     * @param recordCounts records per package, from the list the UI is showing.
     */
    fun build(
        scope: Set<String>,
        logPackages: Set<String>,
        recordCounts: Map<String, Int>,
        errors: List<HookErrorCodec.HookError>
    ): Report {
        val errorsByPackage = errors
            .groupBy { it.packageName }
            .mapValues { (_, list) -> list.sortedByDescending { it.timestamp } }

        // Packages that only appear through an error or a log still deserve a row: they are
        // exactly the interesting ones when the scope is stale (app removed from LSPosed but
        // its log is still on disk).
        val all = LinkedHashSet<String>()
        all += scope
        all += logPackages
        all += recordCounts.keys
        all += errorsByPackage.keys

        val packages = all.sorted().map { pkg ->
            PackageStatus(
                packageName = pkg,
                hasLog = pkg in logPackages,
                recordCount = recordCounts[pkg] ?: 0,
                errors = errorsByPackage[pkg].orEmpty()
            )
        }
        return Report(scopeKnown = scope.isNotEmpty(), packages = packages)
    }
}
