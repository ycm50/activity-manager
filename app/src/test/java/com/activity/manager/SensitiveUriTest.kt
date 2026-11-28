package com.activity.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `intentData` and a web referrer are written to a shell-readable log verbatim, and deep
 * links routinely carry credentials in their query string. Masking has to happen in the hook,
 * before the bytes are ever written, so it is pinned here.
 */
class SensitiveUriTest {

    @Test
    fun masksSensitiveQueryValues() {
        assertEquals(
            "https://example.com/cb?uid=12&token=***&state=ok",
            SensitiveUri.redact("https://example.com/cb?uid=12&token=s3cr3t&state=ok")
        )
        assertEquals(
            "https://example.com/path?password=***&id=7",
            SensitiveUri.redact("https://example.com/path?password=hunter2&id=7")
        )
    }

    @Test
    fun masksSensitiveFragmentValues() {
        assertEquals(
            "app://callback#access_token=***",
            SensitiveUri.redact("app://callback#access_token=abc123")
        )
    }

    @Test
    fun keepsOrdinaryValuesUntouched() {
        assertEquals(
            "https://example.com/a?b=c&d=e",
            SensitiveUri.redact("https://example.com/a?b=c&d=e")
        )
    }

    @Test
    fun leavesMultipleSecretsMaskedAndOthersIntact() {
        val redacted = SensitiveUri.redact(
            "content://media/1?password=x&keyword=cat&signature=abc&page=2"
        )
        assertEquals(
            "content://media/1?password=***&keyword=cat&signature=***&page=2",
            redacted
        )
    }

    @Test
    fun handlesFlagsWithoutValues() {
        assertEquals("https://example.com/a?debug&token=***", SensitiveUri.redact("https://example.com/a?debug&token=zzz"))
    }

    @Test
    fun nullAndPlainStringsPassThrough() {
        assertNull(SensitiveUri.redact(null))
        assertEquals("", SensitiveUri.redact(""))
        assertEquals("com.example.app", SensitiveUri.redact("com.example.app"))
    }

    @Test
    fun queryAndFragmentAreBothProcessed() {
        assertEquals(
            "app://x/p?token=***#session=***",
            SensitiveUri.redact("app://x/p?token=a#session=b")
        )
    }
}
