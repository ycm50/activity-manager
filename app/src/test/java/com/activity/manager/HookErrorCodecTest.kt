package com.activity.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The failure log is the only way to tell "nothing was launched" apart from "the hook could
 * not write", so its format has to survive the same junk an event line does.
 */
class HookErrorCodecTest {

    @Test
    fun roundTripsThroughEncodeAndParse() {
        val line = HookErrorCodec.encode(1_700_000_000_000L, "com.example.app", "events.log write rejected")
        val parsed = HookErrorCodec.parse(line)

        assertEquals(1, parsed.size)
        assertEquals(1_700_000_000_000L, parsed.single().timestamp)
        assertEquals("com.example.app", parsed.single().packageName)
        assertEquals("events.log write rejected", parsed.single().reason)
    }

    @Test
    fun reasonIsClampedSoStackTracesCannotBloatTheFile() {
        val line = HookErrorCodec.encode(1L, "com.a", "x".repeat(500))
        val reason = HookErrorCodec.parse(line).single().reason

        assertEquals(HookErrorCodec.MAX_REASON_LENGTH + 1, reason.length)
        assertTrue(reason.endsWith("…"))
    }

    @Test
    fun separatorsInTheReasonCannotBreakTheLine() {
        val line = HookErrorCodec.encode(1L, "com.a|b", "why|because\nreally")
        val parsed = HookErrorCodec.parse(line)

        assertEquals(1, parsed.size)
        // One line in, one line out: the separator count is still the encoded one.
        assertEquals(2, line.count { it == HookEventCodec.SEPARATOR })
    }

    @Test
    fun malformedLinesAreSkipped() {
        val parsed = HookErrorCodec.parse(
            listOf("junk", "nope|com.a|x", "1|com.a", "1||x", "").joinToString("\n")
        )
        assertTrue(parsed.isEmpty())
    }

    @Test
    fun emptyInputYieldsNothing() {
        assertTrue(HookErrorCodec.parse("").isEmpty())
    }
}
