package com.activity.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "This app shows nothing" had three indistinguishable causes. These rules are what the
 * diagnostics dialog uses to separate them, so they are pinned without a device.
 */
class DiagnosticsTest {

    private fun error(pkg: String, ts: Long = 1L, reason: String = "write rejected") =
        HookErrorCodec.HookError(ts, pkg, reason)

    @Test
    fun silentPackageHasNoLogNoRecordsAndNoErrors() {
        val report = Diagnostics.build(
            scope = setOf("com.a", "com.b"),
            logPackages = setOf("com.a"),
            recordCounts = mapOf("com.a" to 3),
            errors = emptyList()
        )

        assertEquals(listOf("com.b"), report.silent.map { it.packageName })
        assertFalse(report.ok)
        assertTrue(report.scopeKnown)
    }

    @Test
    fun aPackageWithOnlyErrorsIsNotSilent() {
        val report = Diagnostics.build(
            scope = setOf("com.a"),
            logPackages = emptySet(),
            recordCounts = emptyMap(),
            errors = listOf(error("com.a"))
        )

        assertTrue(report.silent.isEmpty())
        assertEquals(1, report.totalErrors)
        assertEquals(listOf("com.a"), report.withErrors.map { it.packageName })
    }

    @Test
    fun unknownScopeIsReportedRatherThanTreatedAsAllSilent() {
        val report = Diagnostics.build(
            scope = emptySet(),
            logPackages = setOf("com.a"),
            recordCounts = mapOf("com.a" to 1),
            errors = emptyList()
        )

        assertFalse(report.scopeKnown)
        assertFalse(report.ok)
        assertTrue(report.packages.any { it.packageName == "com.a" })
    }

    @Test
    fun packagesOutsideTheScopeStillAppearWhenTheyHaveEvidence() {
        val report = Diagnostics.build(
            scope = emptySet(),
            logPackages = setOf("com.old"),
            recordCounts = emptyMap(),
            errors = listOf(error("com.ghost"))
        )

        assertEquals(
            listOf("com.ghost", "com.old"),
            report.packages.map { it.packageName }
        )
    }

    @Test
    fun errorsAreNewestFirstPerPackage() {
        val report = Diagnostics.build(
            scope = setOf("com.a"),
            logPackages = setOf("com.a"),
            recordCounts = mapOf("com.a" to 1),
            errors = listOf(error("com.a", ts = 1L, reason = "old"), error("com.a", ts = 5L, reason = "new"))
        )

        assertEquals(
            listOf("new", "old"),
            report.packages.single().errors.map { it.reason }
        )
    }

    @Test
    fun aHealthyReportIsOk() {
        val report = Diagnostics.build(
            scope = setOf("com.a"),
            logPackages = setOf("com.a"),
            recordCounts = mapOf("com.a" to 2),
            errors = emptyList()
        )

        assertTrue(report.ok)
    }
}
