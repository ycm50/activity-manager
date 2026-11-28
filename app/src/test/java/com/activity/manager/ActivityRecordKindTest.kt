package com.activity.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rows label the event kind; a cold start must stay unlabelled, or every ordinary row would
 * grow a badge for nothing.
 */
class ActivityRecordKindTest {

    private fun record(kind: HookEventKind) = ActivityRecord(
        key = "k",
        packageName = "com.example.app",
        activityClass = "com.example.app.MainActivity",
        kind = kind
    )

    @Test
    fun coldStartHasNoLabel() {
        assertNull(record(HookEventKind.CREATED).kindLabel)
    }

    @Test
    fun newIntentAndResumeAreLabelled() {
        assertEquals("新 Intent", record(HookEventKind.NEW_INTENT).kindLabel)
        assertEquals("回到前台", record(HookEventKind.RESUMED).kindLabel)
    }

    @Test
    fun callerPrefersLaunchedFromPackageThenReferrer() {
        val both = record(HookEventKind.CREATED).copy(
            launchedFromPackage = "com.caller",
            referrer = "com.other"
        )
        assertEquals("com.caller", both.caller)

        val lazyOnly = record(HookEventKind.CREATED).copy(referrer = "com.other")
        assertEquals("com.other", lazyOnly.caller)

        val blank = record(HookEventKind.CREATED).copy(launchedFromPackage = "  ", referrer = null)
        assertNull(blank.caller)
    }
}
