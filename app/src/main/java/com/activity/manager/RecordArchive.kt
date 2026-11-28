package com.activity.manager

/**
 * Merge rules for the on-device record archive.
 *
 * Reading the logs is a full `find … -exec cat` over every scoped package, and the hook keeps
 * appending to files that are only ever cleared by hand. Without an archive the list therefore
 * shows "whatever is on disk right now": clearing the logs erased the history, and a package
 * that left the scope took its records with it.
 *
 * The archive stores **raw event lines** — the exact bytes the hook wrote — so there is one
 * format, one parser and one de-duplication key for live reads and stored history alike. This
 * object holds the merge policy and nothing else, so it stays pure and unit-testable.
 */
object RecordArchive {

    /**
     * Hard cap on stored lines.
     *
     * Each line is well under 1 KB, so this is a few megabytes at worst, and it is far more
     * than any human scrolls through. Trimming drops the **oldest** events, which is the same
     * direction the UI already truncates in.
     */
    const val MAX_LINES = 5000

    /** Archive file name, inside the module's own private files directory. */
    const val FILE_NAME = "archive.log"

    /**
     * Merges stored lines with freshly read ones.
     *
     * @return the merged lines, newest first, de-duplicated by exact line text and capped at
     *   [limit]. Ordering is by the timestamp encoded in the line, not by input order, so the
     *   result is stable whichever way the caller read them.
     */
    fun merge(
        existing: List<String>,
        incoming: List<String>,
        limit: Int = MAX_LINES
    ): List<String> {
        if (incoming.isEmpty() && existing.size <= limit) {
            // The common case on every refresh: nothing new, nothing to rewrite.
            return existing
        }
        val seen = LinkedHashSet<String>(existing.size + incoming.size)
        existing.forEach { if (it.isNotBlank()) seen += it }
        incoming.forEach { if (it.isNotBlank()) seen += it }

        return seen
            .mapNotNull { line -> HookEventCodec.parse(line).firstOrNull() }
            .sortedByDescending { it.event.timestamp }
            .take(limit)
            .map { it.raw }
    }

    /** Lines in the file that are not worth keeping (unparsable leftovers). */
    fun sanitize(lines: List<String>): List<String> =
        lines.mapNotNull { line -> HookEventCodec.parse(line).firstOrNull()?.raw }
}
