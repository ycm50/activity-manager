package com.activity.manager

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Append-only failure log used from inside hooked app processes.
 *
 * Mirrors [HookEventLog] exactly — same directory, same best-effort contract, different file
 * — because it must survive the same hostile conditions: an arbitrary host app, the main
 * thread, and a storage provider that can refuse the write at any time.
 *
 * Kept small: the file only ever holds the handful of distinct failure reasons a single app
 * can produce, and the reader surfaces it as diagnostics rather than as content.
 */
class HookErrorLog(context: Context) {

    private val logFile: File? = context.getExternalFilesDir(null)?.let { filesDir ->
        File(File(filesDir, HookEventCodec.DIRECTORY_NAME), HookErrorCodec.FILE_NAME)
    }

    /**
     * Appends one failure. Safe to call from any thread; never throws.
     *
     * @return true when the line was written; false when the host blocks external storage, in
     * which case there is nowhere left to report to.
     */
    fun append(timestamp: Long, packageName: String, reason: String): Boolean = synchronized(this) {
        val target = logFile ?: return false
        try {
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) return false
            FileOutputStream(target, true).use { out ->
                out.write((HookErrorCodec.encode(timestamp, packageName, reason) + "\n").toByteArray())
                out.flush()
            }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
