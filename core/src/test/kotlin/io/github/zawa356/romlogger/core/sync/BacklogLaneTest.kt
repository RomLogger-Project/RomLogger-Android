package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonArray
import org.junit.After
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** New records and the backlog go out in two streams (X10, 2027-01-02: the new ones waited behind 200,000 old ones). */
class BacklogLaneTest {
    private val f = SyncTestFixture()
    private val gate = GnssUploadGate(true, f.spool)

    @After fun tearDown() = f.close()

    private fun engine(order: SendOrder) = SyncEngine(f.spool, { f.api },
        { ConnectionScopes.current(f.settings, f.tokens, requireTokenBinding = false) }, f.clock, UuidGenerator, f.config,
        requireTokenBinding = false, gnssGate = gate, order = order)

    private val live = engine(SendOrder.NEWEST)
    private val backlog = BacklogLane(engine(SendOrder.BACKLOG), live.status)

    private fun left(run: SyncTestFixture.RunHandle) = f.spool.allRecords().count { it.runId == run.runId && f.spool.stateOf(it.recordId) == SyncState.PENDING }

    @Test fun newRecordsNeverWaitForTheBacklog() {
        val old = f.newRun(startAt = f.clock.now - 3_600_000)
        f.addEcu(old, 1_000)
        val now = f.newRun()
        live.runOnce() // registers the profile
        repeat(5) {
            f.clock.advance(3_000)
            now.t = f.clock.now
            f.addEcu(now, 100)
            val before = left(old)
            assertEquals(SyncCycleResult.PROGRESS, live.runOnce())
            assertEquals(0, left(now), "new records are sent at once")
            assertEquals(before, left(old))
            assertEquals(SyncCycleResult.PROGRESS, backlog.runOnce())
            assertEquals(before - 128, left(old))
            assertTrue(backlog.lastBatchFull)
        }
    }

    @Test fun theBacklogStreamLeavesNewRecordsAlone() {
        val run = f.newRun()
        f.addEcu(run, 10)
        live.runOnce()
        f.addEcu(run, 10)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, backlog.runOnce())
        assertEquals(10, left(run))
        f.clock.advance(60_000)
        assertEquals(SyncCycleResult.PROGRESS, backlog.runOnce())
        assertEquals(0, left(run))
    }

    @Test fun bothStreamsMaySendAtTheSameTime() {
        val both = CyclicBarrier(2)
        val t = thread { gate.withSendPermit { both.await(10, TimeUnit.SECONDS) } }
        gate.withSendPermit { both.await(10, TimeUnit.SECONDS) }
        t.join()
    }

    @Test fun afterAnOutageTheBacklogStartsAgainWithTheNewRecords() {
        val old = f.newRun(startAt = f.clock.now - 3_600_000)
        f.addEcu(old, 300)
        live.runOnce()
        repeat(8) {
            f.server.batchFaults += FakeAgentServer.Fault.DisconnectBeforeCommit
            assertEquals(SyncCycleResult.BACKING_OFF, backlog.runOnce())
            f.clock.advance(300_000)
        }
        f.server.batchFaults += FakeAgentServer.Fault.DisconnectBeforeCommit
        assertEquals(SyncCycleResult.BACKING_OFF, backlog.runOnce())
        assertEquals(SyncCycleResult.BACKING_OFF, backlog.runOnce(), "waits minutes")
        f.clock.advance(1_000)
        f.addEcu(f.newRun(), 5)
        live.runOnce()
        assertEquals(SyncCycleResult.PROGRESS, backlog.runOnce())
    }

    private fun sizes() = f.server.requests.filter { it.first.endsWith("/telemetry/batches") }.map { (it.second!!["records"] as JsonArray).size }

    @Test fun largeBatchesOnlyForTheBacklogOfAServerThatAllowsThem() {
        val old = f.newRun(startAt = f.clock.now - 3_600_000)
        f.addEcu(old, 12_000)
        repeat(3) { backlog.runOnce() }
        assertEquals(listOf(128, 128, 128), sizes(), "the Server has not said anything")
        f.server.announcedBatchBytes = 512 * 1024
        repeat(6) { backlog.runOnce() }
        assertEquals(listOf(128, 256, 512, 1_000, 1_000, 1_000), sizes().drop(3))
        live.runOnce()
        assertEquals(128, sizes().last(), "the stream of new records keeps its small batches")

        f.server.onAnswer = { f.clock.advance(4_000) } // slow: the new records would wait for it
        repeat(5) { backlog.runOnce() }
        assertEquals(listOf(1_000, 500, 250, 128, 128), sizes().takeLast(5))

        f.server.onAnswer = {}
        repeat(2) { backlog.runOnce() }
        f.server.announcedBatchBytes = null // an older Server again
        while (left(old) > 0) assertEquals(SyncCycleResult.PROGRESS, backlog.runOnce())
        assertEquals(0, f.spool.countOf(SyncState.QUARANTINED))
    }

    @Test fun aLargeBatchStaysWithinTheAnnouncedSize() {
        f.addEcu(f.newRun(startAt = f.clock.now - 3_600_000), 3_000)
        f.server.announcedBatchBytes = 60_000
        f.server.maxBatchBytes = 60_000
        repeat(12) { assertEquals(SyncCycleResult.PROGRESS, backlog.runOnce()) }
        assertTrue(sizes().max() > 128, "${sizes()}")
        assertEquals(sizes().sum(), f.server.records.size)
    }

    @Test fun pausesOnlyWhenNothingOldWaits() {
        assertEquals(0, BacklogLane.pauseMs(SyncCycleResult.PROGRESS, true, 3_000))
        assertEquals(BacklogLane.IDLE_MS, BacklogLane.pauseMs(SyncCycleResult.NOTHING_TO_DO, false, 5))
        assertEquals(BacklogLane.IDLE_MS, BacklogLane.pauseMs(null, false, 0))
    }
}
