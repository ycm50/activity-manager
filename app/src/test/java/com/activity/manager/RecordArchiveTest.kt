package com.activity.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The archive is what stops 清空 — or a package leaving the scope — from erasing history, so
 * its merge policy is pinned: newest first, de-duplicated by exact line, oldest dropped first.
 */
class RecordArchiveTest {

    private fun line(ts: Long, pkg: String = "com.example.app", cls: String = "A") =
        HookEventCodec.encode(HookEvent(ts, pkg, cls))

    @Test
    fun mergeKeepsEverythingWhenNothingOverlaps() {
        val existing = listOf(line(1L), line(2L))
        val incoming = listOf(line(3L))

        assertEquals(listOf(line(3L), line(2L), line(1L)), RecordArchive.merge(existing, incoming))
    }

    @Test
    fun identicalLinesAppearOnlyOnce() {
        val shared = line(2L)
        val merged = RecordArchive.merge(listOf(line(1L), shared), listOf(shared, line(3L)))

        assertEquals(listOf(line(3L), shared, line(1L)), merged)
    }

    @Test
    fun newestFirstRegardlessOfInputOrder() {
        val merged = RecordArchive.merge(listOf(line(1L), line(5L)), listOf(line(3L)))

        assertEquals(listOf(5L, 3L, 1L), merged.map { it.substringBefore('|').toLong() })
    }

    @Test
    fun capDropsTheOldestEvents() {
        val existing = (1L..10L).map { line(it) }
        val merged = RecordArchive.merge(existing, listOf(line(11L)), limit = 3)

        assertEquals(3, merged.size)
        assertEquals(listOf(11L, 10L, 9L), merged.map { it.substringBefore('|').toLong() })
    }

    @Test
    fun unparsableLinesNeverEnterTheArchive() {
        val merged = RecordArchive.merge(listOf("garbage", line(2L)), listOf("also junk", line(3L)))

        assertEquals(listOf(line(3L), line(2L)), merged)
    }

    @Test
    fun noIncomingUnderTheCapReturnsTheInputUnchanged() {
        val existing = listOf(line(1L), line(2L))

        // Identity: the common refresh path must not rebuild the list.
        assertTrue(existing === RecordArchive.merge(existing, emptyList()))
    }

    @Test
    fun sanitizeDropsOnlyTheBrokenLines() {
        assertEquals(listOf(line(1L)), RecordArchive.sanitize(listOf("", "junk", line(1L), "1|")))
    }
}
