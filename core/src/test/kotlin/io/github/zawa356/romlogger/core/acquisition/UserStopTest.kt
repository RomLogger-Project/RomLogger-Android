package io.github.zawa356.romlogger.core.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserStopTest {
    private var stored: StoredUserStop? = null
    private var elapsed = 500_000L
    private var slept = 20_000L
    private var boot: Int? = 7
    private fun load() = UserStop(stored, { stored = it }, { elapsed }, { slept }, { boot })

    @Test fun aStopIsStoredAndHoldsAfterARestartOfTheProcess() {
        val s = load()
        assertFalse(s.active); assertNull(s.atElapsedMs)
        s.stop()
        assertTrue(s.active)
        elapsed += 90_000; slept += 70_000
        val again = load()
        assertTrue(again.active)
        assertEquals(500_000L, again.atElapsedMs)
        assertEquals(20_000L, again.sleptMs)
        again.clear()
        assertNull(stored); assertNull(again.atElapsedMs)
        assertFalse(load().active)
    }

    /** Switching the device off is a new drive, but a request made before that boot still counts as older than the stop. */
    @Test fun aRebootEndsTheStopButNotItsOrder() {
        load().stop()
        boot = 8; elapsed = 30_000; slept = 0
        val s = load()
        assertFalse(s.active)
        assertEquals(0L, s.atElapsedMs)
    }

    /** Without a boot count the order is not known: nothing requested before this start of the app may win. */
    @Test fun anUnknownBootCountsAsAStopJustNow() {
        load().stop()
        boot = null; elapsed = 30_000
        val s = load()
        assertTrue(s.active)
        assertEquals(30_000L, s.atElapsedMs)
    }
}
