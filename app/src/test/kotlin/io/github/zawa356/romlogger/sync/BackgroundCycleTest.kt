package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.capability.CapabilitySyncResult
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundCycleTest {
    private var now = 1_000_000L
    private val clock = Clock { now }
    private var telemetryRuns = 0
    private val telemetry = object : SyncRunner {
        override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
        override fun runOnce(): SyncCycleResult { telemetryRuns++; return SyncCycleResult.NOTHING_TO_DO }
    }

    @Test fun sideTasksRunOnTheirIntervalsAndFailuresDoNotLeak() {
        var status = 0; var reconcile = 0; var poll = 0; var purge = 0
        val c = BackgroundCycle(telemetry, clock,
            statusReport = { status++; error("server down") },
            remoteReconcile = { reconcile++ },
            remotePoll = { poll++ },
            purgeAcked = { purge++ })
        assertEquals(SyncCycleResult.NOTHING_TO_DO, c.runOnce())
        now += 2_000; c.runOnce()
        assertEquals(listOf(2, 1, 1, 1, 1), listOf(telemetryRuns, status, reconcile, poll, purge))
        now += 31_000; c.runOnce()
        assertEquals(listOf(3, 2, 1, 2, 1), listOf(telemetryRuns, status, reconcile, poll, purge))
    }

    @Test fun theFirstStatusReportAfterAnOutageEndsTheWaitOnce() {
        var woken = 0
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.BACKOFF))
            override fun runOnce() = SyncCycleResult.BACKING_OFF
            override fun onServerReachableAgain(): Boolean { woken++; return true }
        }
        var report: ApiResult<Unit> = ApiResult.Ok(200, Unit)
        val c = BackgroundCycle(tel, clock, statusReport = { report }, remoteReconcile = {}, remotePoll = {})
        fun next(): SyncCycleResult { now += 10_000; return c.runOnce() }
        assertEquals("no outage seen", SyncCycleResult.BACKING_OFF, next())
        report = ApiResult.NetworkError("offline")
        assertEquals(SyncCycleResult.BACKING_OFF, next())
        report = ApiResult.Ok(200, Unit)
        assertEquals("the worker goes on at once", SyncCycleResult.PROGRESS, next())
        assertEquals("batches still fail: the growing delay applies", SyncCycleResult.BACKING_OFF, next())
        assertEquals(1, woken)
    }

    @Test fun otherVehiclesGetTheirTurnWhenTheOneInUseHasNoBacklog() {
        var own = SyncCycleResult.PROGRESS; var full = true; var asked = 0
        var others = SyncCycleResult.PROGRESS
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override val lastBatchFull get() = full
            override fun runOnce() = own
        }
        val c = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = {}, remotePoll = {}, otherVehicles = { asked++; others })
        assertEquals(SyncCycleResult.PROGRESS, c.runOnce())
        assertEquals("a backlog of the vehicle in use goes first", 0, asked)
        full = false; own = SyncCycleResult.BLOCKED // e.g. the vehicle in use is not registered
        assertEquals("the worker goes on for the other one", SyncCycleResult.PROGRESS, c.runOnce())
        others = SyncCycleResult.BACKING_OFF
        assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
        others = SyncCycleResult.NOTHING_TO_DO
        assertEquals(SyncCycleResult.BLOCKED, c.runOnce())
        assertEquals(3, asked)
    }

    @Test fun learnedValuesComeAfterTheTelemetryAndTheWorkerTriesThemAgain() {
        var own = SyncCycleResult.PROGRESS; var full = true; var asked = 0; var waiting = true
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override val lastBatchFull get() = full
            override fun runOnce() = own
        }
        val inUse = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = {}, remotePoll = {}, learningUpload = { asked++; waiting })
        for (c in listOf(inUse, TelemetryThen(tel) { asked++; waiting })) {
            asked = 0; waiting = true; own = SyncCycleResult.PROGRESS; full = true
            assertEquals(SyncCycleResult.PROGRESS, c.runOnce())
            assertEquals("a backlog goes first", 0, asked)
            own = SyncCycleResult.NOTHING_TO_DO; full = false
            assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
            waiting = false
            assertEquals(SyncCycleResult.NOTHING_TO_DO, c.runOnce())
            assertEquals(2, asked)
        }
    }

    @Test fun aBacklogIsReportedAndDoesNotPollTheServerMoreOften() {
        var poll = 0; var display = 0
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override val lastBatchFull = true
            override fun runOnce() = SyncCycleResult.PROGRESS
        }
        val c = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = {}, remotePoll = { poll++ }, remoteFast = { true },
            displayPoll = { display++ })
        repeat(9) { c.runOnce(); now += 500 } // 4 s of back-to-back batches
        assertEquals(true, c.lastBatchFull)
        assertEquals(listOf(3, 3), listOf(poll, display)) // at 0, 2 and 4 s
    }

    @Test fun aBacklogSendsAFewBatchesPerCycleSoSmallRequestsDoNotHoldItBack() {
        var batchMs = 0L; var full = true; var sent = 0; var told = 0
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override val lastBatchFull get() = full
            override fun runOnce(): SyncCycleResult { sent++; now += batchMs; return SyncCycleResult.PROGRESS }
        }
        val c = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = {}, remotePoll = {}, onTelemetry = { n, _ -> told = n })
        fun batches(): Int { sent = 0; c.runOnce(); assertEquals(sent, told); return sent }
        batchMs = 1_000
        assertEquals(3, batches())
        batchMs = 3_000 // a very slow link: the claim is not delayed further
        assertEquals(1, batches())
        batchMs = 1_000; full = false
        assertEquals("no backlog", 1, batches())
    }

    @Test fun anUndeliveredCapabilitySnapshotKeepsTheOneTimeWorkerRetrying() {
        var result = CapabilitySyncResult.RETRY_LATER
        var throws = false
        val c = BackgroundCycle(telemetry, clock, statusReport = {}, remoteReconcile = {}, remotePoll = {},
            capabilitySync = { if (throws) error("db") else result })
        assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
        for (r in CapabilitySyncResult.entries - CapabilitySyncResult.RETRY_LATER) {
            result = r
            assertEquals("$r", SyncCycleResult.NOTHING_TO_DO, c.runOnce())
        }
        throws = true
        assertEquals(SyncCycleResult.NOTHING_TO_DO, c.runOnce())
    }

    @Test fun theServerDefinitionIsTakenBeforeTheCapabilitySnapshotAndRetriedByTheWorker() {
        val order = mutableListOf<String>()
        val c = BackgroundCycle(telemetry, clock, statusReport = {}, remoteReconcile = {}, remotePoll = {},
            definitionSync = { order += "definition"; true },
            capabilitySync = { order += "capability"; CapabilitySyncResult.UP_TO_DATE })
        assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
        assertEquals(listOf("definition", "capability"), order)
    }

    @Test fun fastRemotePollsEveryTwoSecondsBeforeTelemetry() {
        val order = mutableListOf<String>()
        var fast = false
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override fun runOnce(): SyncCycleResult { order += "telemetry"; return SyncCycleResult.PROGRESS }
        }
        val c = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = { Unit }, remotePoll = { order += "poll"; Unit },
            remoteFast = { fast })
        c.runOnce()
        assertEquals(listOf("telemetry", "poll"), order)
        order.clear(); now += 2_000; c.runOnce()
        assertEquals(listOf("telemetry"), order) // slow: 30 s
        order.clear(); fast = true; now += 100; c.runOnce()
        assertEquals(listOf("poll", "telemetry"), order) // enabling polls at once, before telemetry
        order.clear(); now += 2_000; c.runOnce()
        assertEquals(listOf("poll", "telemetry"), order)
    }

    @Test fun recordingStartIsAskedForFirstWhileWaitingAndLastWhileRecording() {
        val order = mutableListOf<String>()
        var urgent = false
        var recording = false
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override fun runOnce(): SyncCycleResult { order += "telemetry"; return SyncCycleResult.NOTHING_TO_DO }
        }
        var now = 0L
        val c = BackgroundCycle(tel, { now }, statusReport = {}, remoteReconcile = { Unit }, remotePoll = { Unit },
            remoteFast = { recording }, recordingPoll = { order += "recording" }, recordingUrgent = { urgent })
        c.runOnce()
        assertEquals(listOf("recording", "telemetry"), order)
        order.clear(); now += 2_000; c.runOnce()
        assertEquals(listOf("telemetry"), order)
        order.clear(); urgent = true; now += 2_000; c.runOnce()
        assertEquals(listOf("recording", "telemetry"), order)
        order.clear(); recording = true; now += 2_000; c.runOnce()
        assertEquals(listOf("telemetry", "recording"), order)
    }

    @Test fun displayPollRunsLastAndItsFailureDelaysNeitherMeasurementNorTelemetry() {
        val order = mutableListOf<String>()
        val tel = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            override fun runOnce(): SyncCycleResult { order += "telemetry"; return SyncCycleResult.PROGRESS }
        }
        val c = BackgroundCycle(tel, clock, statusReport = {}, remoteReconcile = { Unit }, remotePoll = { order += "poll"; Unit },
            remoteFast = { true }, displayPoll = { order += "display"; error("display down") })
        c.runOnce()
        assertEquals(listOf("poll", "telemetry", "display"), order)
        order.clear()
        repeat(3) { now += 2_000; c.runOnce() }
        assertEquals(3, order.count { it == "poll" })
        assertEquals(3, order.count { it == "telemetry" })
        assertEquals(2, order.count { it == "display" }) // own backoff
    }

    /** S13: with remote changes off, unsent results are still retried soon, and only while there are any. */
    @Test fun unsentResultsKeepTheCycleRetryingAndPollFast() {
        var pending = true; var poll = 0
        val c = BackgroundCycle(telemetry, clock, statusReport = {}, remoteReconcile = { Unit }, remotePoll = { poll++; Unit },
            remoteResultsPending = { pending })
        assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
        now += 2_000
        assertEquals(SyncCycleResult.BACKING_OFF, c.runOnce())
        assertEquals(2, poll)
        pending = false; now += 2_000
        assertEquals(SyncCycleResult.NOTHING_TO_DO, c.runOnce())
        assertEquals(2, poll)
    }
}
