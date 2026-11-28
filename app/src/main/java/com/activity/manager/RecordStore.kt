package com.activity.manager

import android.content.Context
import android.util.Log
import java.io.File

/**
 * File-backed history of every event this module has ever read.
 *
 * Lives in the module's **own** private files directory (unlike the hook logs, which must sit
 * in each hooked app's external directory), so it survives the user clearing the device logs
 * of some other app and costs no privilege to read.
 *
 * Writes are best-effort and logged: losing history is annoying, but it must never break a
 * refresh. [RecordArchive] owns the merge policy; this class only moves bytes.
 */
class RecordStore(context: Context) {

    private val file = File(File(context.filesDir, HookEventCodec.DIRECTORY_NAME), RecordArchive.FILE_NAME)

    /** Everything stored, newest first. Empty when nothing was ever archived. */
    fun load(): List<ParsedHookLine> {
        if (!file.exists()) return emptyList()
        return try {
            HookEventReader.dedupe(HookEventCodec.parse(file.readText()))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read archive: " + e.message)
            emptyList()
        }
    }

    /**
     * Adds freshly read lines and rewrites the file.
     *
     * @return the merged lines, newest first — the caller gets the archive contents it just
     *   produced instead of re-reading and re-parsing the file on every refresh.
     */
    fun append(incoming: Collection<String>): List<String> = synchronized(this) {
        try {
            val merged = RecordArchive.merge(load().map { it.raw }, incoming.toList())
            val parent = file.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) return merged
            // rewrite, not append: the merge also trims the oldest lines
            file.writeText(merged.joinToString("\n", postfix = if (merged.isEmpty()) "" else "\n"))
            merged
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write archive: " + e.message)
            RecordArchive.merge(load().map { it.raw }, incoming.toList())
        }
    }

    /** Deletes the archive; used by 清空 so "clear" keeps meaning "forget everything". */
    fun clear(): Boolean = synchronized(this) {
        try {
            if (!file.exists()) return true
            file.delete()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete archive: " + e.message)
            false
        }
    }

    fun size(): Int = load().size

    private companion object {
        const val TAG = "ActivityMonitor"
    }
}
