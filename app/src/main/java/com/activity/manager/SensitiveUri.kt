package com.activity.manager

/**
 * Redacts credentials carried in a URI's query string or fragment.
 *
 * [SensitiveKeys] only covers the Intent extras digest. `intentData` and a web `referrer`
 * are written verbatim, and real-world deep links routinely carry `?access_token=…`,
 * `?signature=…` or a `#token=…` fragment. The log is readable by shell/Shizuku and survives
 * until the user clears it, so those values must be masked at the same place the extras are.
 *
 * Textual on purpose (no `android.net.Uri`): it must stay pure so [SensitiveUriTest] can pin
 * it on the JVM, and it must never throw on the host app's main thread for a malformed URI —
 * anything it does not recognise is returned unchanged.
 */
object SensitiveUri {

    /** What a masked parameter value becomes; shared with [SensitiveKeys]. */
    const val MASK = SensitiveKeys.MASK

    private const val QUERY_START = '?'
    private const val FRAGMENT_START = '#'
    private const val PAIR_SEPARATOR = '&'
    private const val ASSIGN = '='

    /**
     * Masks the value of every sensitive parameter.
     *
     * The URI's scheme/authority/path, parameter order and non-sensitive values are kept
     * exactly as they were, so the log stays useful for tracing ("that deep link, with the
     * token hidden").
     */
    fun redact(value: String?): String? {
        if (value.isNullOrEmpty()) return value
        if (!value.contains(QUERY_START) && !value.contains(FRAGMENT_START)) return value

        val hash = value.indexOf(FRAGMENT_START)
        val head = if (hash >= 0) value.substring(0, hash) else value
        val fragment = if (hash >= 0) value.substring(hash + 1) else null

        val question = head.indexOf(QUERY_START)
        val base = if (question >= 0) head.substring(0, question) else head
        val query = if (question >= 0) head.substring(question + 1) else null

        val out = StringBuilder(value.length)
        out.append(base)
        if (query != null) out.append(QUERY_START).append(redactPairs(query))
        if (fragment != null) out.append(FRAGMENT_START).append(redactPairs(fragment))
        return out.toString()
    }

    private fun redactPairs(text: String): String {
        if (text.isEmpty()) return text
        return text.split(PAIR_SEPARATOR).joinToString(PAIR_SEPARATOR.toString()) { pair ->
            val at = pair.indexOf(ASSIGN)
            // A flag without a value ("?debug") carries nothing to mask.
            if (at <= 0) pair
            else {
                val key = pair.substring(0, at)
                if (SensitiveKeys.isSensitive(key)) key + ASSIGN + MASK else pair
            }
        }
    }
}
