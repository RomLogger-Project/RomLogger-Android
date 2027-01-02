package io.github.zawa356.romlogger.core.sync

import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncPacingTest {
    private val f = SyncTestFixture()

    @After fun tearDown() = f.close()

    @Test fun onlyACommittedFullBatchSkipsThePause() {
        assertEquals(0, SyncPacing.pauseMs(SyncCycleResult.PROGRESS, true, 3_000))
        assertEquals(400, SyncPacing.pauseMs(SyncCycleResult.PROGRESS, true, 100), "a fast Server is not flooded")
        assertEquals(2_000, SyncPacing.pauseMs(SyncCycleResult.PROGRESS, false, 3_000))
        for (r in SyncCycleResult.entries - SyncCycleResult.PROGRESS) assertEquals(2_000, SyncPacing.pauseMs(r, true, 0), "$r")
        assertEquals(2_000, SyncPacing.pauseMs(null, true, 0), "skipped cycle")
    }

    @Test fun engineReportsAFullBatchOnlyWhenItWasCommitted() {
        val run = f.newRun()
        f.addEcu(run, 130)
        val e = f.engine()
        f.server.batchFaults += FakeAgentServer.Fault.DisconnectBeforeCommit
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertFalse(e.lastBatchFull, "nothing committed")
        f.clock.advance(60_000)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertTrue(e.lastBatchFull)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertFalse(e.lastBatchFull, "the last 2 records")
        assertEquals(SyncCycleResult.NOTHING_TO_DO, e.runOnce())
        assertFalse(e.lastBatchFull)
    }

    /** An earlier drive out of coverage waits while the next one is recorded: a few new records are no reason to pause. */
    @Test fun theBacklogOfAnEarlierRunIsSentWithoutPausesDuringARecording() {
        val old = f.newRun(startAt = f.clock.now - 3_600_000)
        f.addEcu(old, 12_800)
        val live = f.newRun()
        val e = f.engine()
        var t = 0L
        while (t < 120_000) {
            val r = e.runOnce()
            val step = 600 + SyncPacing.pauseMs(r, e.lastBatchFull, 600) // one request of 0.6 s per cycle
            t += step
            f.clock.advance(step)
            f.addEcu(live, (30 * step / 1_000).toInt())
        }
        val left = f.spool.stats().pendingRecords
        assertTrue(left < 128, "left $left") // 100 batches of backlog, 28 of new records, in 200 requests
    }

    /** rc.1 on the X10: about 41 records/s were stored but only one batch was sent per cycle + 2 s. */
    @Test fun slowServerKeepsUpWithTheRecordingRate() {
        for (cycleMs in listOf(2_000L, 3_000L)) {
            val run = f.newRun()
            val e = f.engine()
            f.drain(e)
            f.addEcu(run, 725) // the backlog seen on the vehicle
            var owed = 0.0
            var pending = 0L
            var atHalf = 0L
            var t = 0L
            while (t < 300_000) {
                val r = e.runOnce()
                val step = cycleMs + SyncPacing.pauseMs(r, e.lastBatchFull, cycleMs)
                t += step
                f.clock.advance(step)
                owed += 41.0 * step / 1_000
                f.addEcu(run, owed.toInt()); owed -= owed.toInt()
                pending = f.spool.stats().pendingRecords
                if (atHalf == 0L && t >= 150_000) atHalf = pending
            }
            assertTrue(pending <= atHalf, "cycle $cycleMs ms: $atHalf -> $pending")
            f.drain(e)
        }
    }
}
