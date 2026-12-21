package io.github.zawa356.romlogger.core.remote

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemotePollSchedulerTest {
    private val s = RemotePollScheduler()
    private var now = 1_000_000L

    private fun step(fast: Boolean, outcome: Any? = PollOutcome.NoCommand): Boolean {
        val d = s.due(now, fast)
        if (d) s.onPolled(now, outcome)
        return d
    }

    @Test fun slowWhenOffFastWhenOnAndImmediateOnEnable() {
        assertTrue(step(false))
        now += 2_000; assertFalse(step(false))
        now += 1_000; assertTrue(step(true), "turning fast on polls at once")
        now += 1_999; assertFalse(step(true))
        now += 1; assertTrue(step(true))
        now += 2_000; assertFalse(step(false), "back to 30 s when off")
        now += 28_000; assertTrue(step(false))
    }

    @Test fun failuresBackOffAndRetryAfterIsHonoured() {
        assertTrue(step(true, PollOutcome.ClaimFailed("network")))
        now += 2_000; assertTrue(step(true, PollOutcome.ClaimFailed("network")))     // backoff 2 s
        now += 2_000; assertFalse(step(true))                                         // backoff 4 s
        now += 2_000; assertTrue(step(true, PollOutcome.ClaimFailed("http_429", 20))) // Retry-After 20 s
        now += 19_999; assertFalse(step(true))
        now += 1; assertTrue(step(true, PollOutcome.NoCommand))
        assertEquals(0, s.consecutiveFailures)
        now += 2_000; assertTrue(step(true), "success resets to 2 s")
    }

    @Test fun backoffIsCapped() {
        repeat(12) { now += 120_000; step(true, null) }
        now += 60_000; assertTrue(s.due(now, true))
    }
}
