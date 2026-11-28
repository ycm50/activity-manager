package com.activity.manager

/**
 * Line codec for the hook's failure log (`activity_monitor/error.log`).
 *
 * The hook swallows every exception on purpose — it runs on the host app's main thread during
 * Activity startup and must never break that app. The cost is that failures were completely
 * unobservable: "this app has no records" could mean "no launch happened", "the hook is not
 * installed" or "the write failed", and the only clue was logcat on a rooted device.
 *
 * The writer therefore records *why* a write failed here, next to `events.log`, and the module
 * reads it back over the same Shizuku channel and shows it in the diagnostics dialog.
 *
 * Format: `timestamp|packageName|reason` — deliberately the same shape as an event line so
 * the same reader command and the same tolerance rules apply. Pure, so [HookErrorCodecTest]
 * pins it on the JVM.
 */
object HookErrorCodec {

    const val FILE_NAME = "error.log"

    /** Longest reason kept; a stack-trace-shaped string would bloat the file. */
    const val MAX_REASON_LENGTH = 120

    /** One failed write reported by the hook. */
    data class HookError(val timestamp: Long, val packageName: String, val reason: String)

    fun encode(timestamp: Long, packageName: String, reason: String): String =
        timestamp.toString() + HookEventCodec.SEPARATOR +
            sanitize(packageName) + HookEventCodec.SEPARATOR +
            sanitize(clamp(reason))

    fun parse(text: String): List<HookError> {
        if (text.isEmpty()) return emptyList()
        return text.split('\n').mapNotNull { parseLine(it) }
    }

    private fun parseLine(raw: String): HookError? {
        val line = raw.trim()
        if (line.isEmpty()) return null
        val parts = line.split(HookEventCodec.SEPARATOR, limit = 3)
        if (parts.size < 3) return null
        val timestamp = parts[0].toLongOrNull() ?: return null
        if (parts[1].isEmpty()) return null
        return HookError(timestamp, parts[1], parts[2])
    }

    private fun clamp(reason: String): String =
        if (reason.length <= MAX_REASON_LENGTH) reason else reason.substring(0, MAX_REASON_LENGTH) + "…"

    private fun sanitize(value: String): String = value
        .replace(HookEventCodec.SEPARATOR, '_')
        .replace('\n', '_')
        .replace('\r', '_')
}
