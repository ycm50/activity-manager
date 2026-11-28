package com.activity.manager.ui

import com.activity.manager.MonitorFilters
import com.activity.manager.TimeWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The filter bar gained a package panel and a "clear" affordance; both depend on state that is
 * easy to get subtly wrong (an empty set must mean "every package", not "no package").
 */
class FilterPanelStateTest {

    @Test
    fun blankQueryShowsEveryCandidatePackage() {
        val panel = FilterPanelState(packages = listOf("com.a", "com.b"))
        assertEquals(listOf("com.a", "com.b"), panel.visiblePackages)
    }

    @Test
    fun queryNarrowsThePackageListCaseInsensitively() {
        val panel = FilterPanelState(packages = listOf("com.Example", "org.other"), packageQuery = "example")
        assertEquals(listOf("com.Example"), panel.visiblePackages)
    }

    @Test
    fun defaultStateHasNoFilters() {
        assertFalse(MonitorUiState().hasFilters)
    }

    @Test
    fun everyNarrowingFieldIsReportedAsAFilter() {
        assertTrue(MonitorUiState(query = "x").hasFilters)
        assertTrue(MonitorUiState(timeWindow = TimeWindow.ONE_HOUR).hasFilters)
        assertTrue(MonitorUiState(packages = setOf("com.a")).hasFilters)
        assertTrue(MonitorUiState(activityPrefix = "Main").hasFilters)
        assertTrue(MonitorUiState(excludeSystem = true).hasFilters)
    }

    @Test
    fun archivedRowsDoNotCountAsAFilter() {
        // The archive is a data source, not a narrowing condition: showing it must not make the
        // "清除" affordance appear.
        assertFalse(MonitorUiState(archived = true, archiveSize = 12).hasFilters)
    }

    @Test
    fun stateFilterSnapshotMatchesTheFilterFields() {
        val state = MonitorUiState(
            query = "q",
            timeWindow = TimeWindow.TODAY,
            packages = setOf("com.a"),
            activityPrefix = "Main",
            excludeSystem = true
        )
        val filter = state.filter
        assertEquals("q", filter.query)
        assertEquals(TimeWindow.TODAY, filter.timeWindow)
        assertEquals(setOf("com.a"), filter.packages)
        assertEquals("Main", filter.activityPrefix)
        assertTrue(filter.excludeSystem)
    }

    @Test
    fun emptyPackagesSetMeansEveryPackage() {
        // Guards the classic bug: MonitorFilter(packages = emptySet()) must not filter anything.
        val records = listOf(
            com.activity.manager.ActivityRecord("k1", "com.a", "com.a.Main"),
            com.activity.manager.ActivityRecord("k2", "com.b", "com.b.Main")
        )
        assertEquals(records, MonitorFilters.apply(records, MonitorUiState().filter, now = 1L))
    }
}
