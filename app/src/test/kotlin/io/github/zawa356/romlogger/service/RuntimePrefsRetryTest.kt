package io.github.zawa356.romlogger.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #31(1): the GNSS upload setting is retried before a save is reported as failed. Pure JVM. */
class RuntimePrefsRetryTest {
    @Test fun succeedsOnALaterAttempt() {
        var calls = 0
        assertTrue(RuntimePrefs.commitWithRetry(3) { ++calls == 2 })
        assertEquals(2, calls)
    }

    @Test fun reportsFailureAfterAllAttempts() {
        var calls = 0
        assertFalse(RuntimePrefs.commitWithRetry(3) { calls++; false })
        assertEquals(3, calls)
    }

    @Test fun anExceptionCountsAsAFailedAttempt() {
        var calls = 0
        assertTrue(RuntimePrefs.commitWithRetry(3) { calls++; if (calls == 1) error("disk") else true })
        assertEquals(2, calls)
    }

    @Test fun atLeastOneAttempt() {
        var calls = 0
        assertTrue(RuntimePrefs.commitWithRetry(0) { calls++; true })
        assertEquals(1, calls)
    }
}
