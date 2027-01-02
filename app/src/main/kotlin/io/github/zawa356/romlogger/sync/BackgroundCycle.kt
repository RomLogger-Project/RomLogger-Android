package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.capability.CapabilitySyncResult
import io.github.zawa356.romlogger.core.remote.RemotePollScheduler
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.coroutines.flow.StateFlow

/**
 * Wraps the telemetry SyncEngine so the service/WorkManager single-flight also covers
 * status reports and remote command polling. Failures of the side tasks never affect
 * telemetry ACK handling. Not thread-safe: run through SyncCoordinator only.
 */
class BackgroundCycle(
    private val telemetry: SyncRunner,
    private val clock: Clock,
    /** Its [ApiResult] also tells when the Server can be reached again. */
    private val statusReport: () -> Any?,
    private val remoteReconcile: () -> Any?,
    private val remotePoll: () -> Any?,
    /** Deletes only ACKED records past retention / over the byte cap (never PENDING). */
    private val purgeAcked: () -> Unit = {},
    private val purgeIntervalMs: Long = 3_600_000,
    private val statusIntervalMs: Long = 10_000,
    private val remoteIntervalMs: Long = RemotePollScheduler.DEFAULT_SLOW_MS,
    /**
     * S5 addendum: true while recording with remote measurement changes enabled. Then claim is
     * polled every 2 s (SyncPacing of the service loop) and BEFORE telemetry, so an upload
     * backlog cannot delay an approved plan; failures back off (RemotePollScheduler).
     */
    private val remoteFast: () -> Boolean = { false },
    /** S13: unsent remote results exist; they are polled at the fast pace (with the same back-off). */
    private val remoteResultsPending: () -> Boolean = { false },
    private val remoteScheduler: RemotePollScheduler = RemotePollScheduler(slowMs = remoteIntervalMs),
    /** Takes the definition registered on the Server; does nothing during a run. True = waiting to try again. */
    private val definitionSync: () -> Boolean = { false },
    /** S11: sends the capability snapshot when it changed; owns its backoff. Last, so it delays nothing else of the cycle. */
    private val capabilitySync: () -> CapabilitySyncResult = { CapabilitySyncResult.NOTHING },
    /**
     * S12: display delivery, same cadence as the measurement claim but its own backoff and always
     * last, so it can delay neither a measurement change nor telemetry.
     */
    private val displayPoll: () -> Any? = { },
    private val displayScheduler: RemotePollScheduler = RemotePollScheduler(slowMs = remoteIntervalMs),
    /**
     * Asks for a request to start a recording: first while nothing is recorded, last otherwise (then it only
     * confirms that the recording runs). [recordingUrgent]: one is being worked on or its result is not sent yet.
     */
    private val recordingPoll: () -> Any? = { },
    private val recordingUrgent: () -> Boolean = { false },
    private val recordingScheduler: RemotePollScheduler = RemotePollScheduler(slowMs = RECORDING_POLL_MS),
    /** Telemetry of the vehicles not in use: a batch per cycle, only while the one in use has no backlog. */
    private val otherVehicles: () -> SyncCycleResult = { SyncCycleResult.NOTHING_TO_DO },
    /** Learned values of the vehicle in use, after its telemetry. True = more to do later. */
    private val learningUpload: () -> Boolean = { false },
    /** Told after the telemetry part of every cycle: how many batches were tried and how it ended. */
    private val onTelemetry: (Int, SyncCycleResult) -> Unit = { _, _ -> },
) : SyncRunner {
    override val status: StateFlow<SyncStatus> get() = telemetry.status
    override val lastBatchFull: Boolean get() = telemetry.lastBatchFull

    private var lastStatusMs = Long.MIN_VALUE / 2
    private var lastPurgeMs = Long.MIN_VALUE / 2
    private var reconciled = false
    private var unreachable = false

    override fun runOnce(): SyncCycleResult {
        val fast = runCatching(remoteFast).getOrDefault(false)
        if (fast) remoteStep(fast) else recordingStep()
        var result = sendTelemetry()
        val now = clock.nowMs()
        if (now - lastStatusMs >= statusIntervalMs) {
            lastStatusMs = now
            when (runCatching(statusReport).getOrNull()) {
                is ApiResult.NetworkError -> unreachable = true
                is ApiResult.Ok<*> -> {
                    // Only on the change: a Server that answers this but fails every batch keeps its growing delay.
                    if (unreachable && telemetry.onServerReachableAgain()) result = SyncCycleResult.PROGRESS
                    unreachable = false
                }
                else -> Unit
            }
        }
        if (!fast) remoteStep(fast)
        val displayNow = clock.nowMs()
        if (displayScheduler.due(displayNow, fast)) displayScheduler.onPolled(displayNow, runCatching(displayPoll).getOrNull())
        if (fast) recordingStep()
        if (now - lastPurgeMs >= purgeIntervalMs) {
            lastPurgeMs = now
            runCatching { purgeAcked() }
        }
        // Before the capability snapshot, which then already names the new definition.
        val definitionRetry = runCatching(definitionSync).getOrDefault(false)
        val capability = runCatching(capabilitySync).getOrDefault(CapabilitySyncResult.NOTHING)
        val backlog = result == SyncCycleResult.PROGRESS && telemetry.lastBatchFull
        val learningRetry = !backlog && runCatching(learningUpload).getOrDefault(true)
        val retry = capability == CapabilitySyncResult.RETRY_LATER || definitionRetry || learningRetry || resultsPending()
        val others = if (backlog) SyncCycleResult.NOTHING_TO_DO else runCatching(otherVehicles).getOrDefault(SyncCycleResult.BACKING_OFF)
        return when {
            result == SyncCycleResult.PROGRESS || others == SyncCycleResult.PROGRESS -> SyncCycleResult.PROGRESS
            // A vehicle in use without a registration must not keep the others from being tried again.
            others == SyncCycleResult.BACKING_OFF || result == SyncCycleResult.NOTHING_TO_DO && retry -> SyncCycleResult.BACKING_OFF
            else -> result
        }
    }

    /**
     * One batch, or a few while a backlog waits: otherwise every full batch would wait for the 3-4 small
     * requests below, which on a slow link kept uploads behind the recording (X10, 2026-12-23). Bounded,
     * so a measurement change is delayed by a few seconds at most.
     */
    private fun sendTelemetry(): SyncCycleResult {
        val started = clock.nowMs()
        var result = telemetry.runOnce()
        var batches = 1
        while (result == SyncCycleResult.PROGRESS && telemetry.lastBatchFull && batches < MAX_BATCHES &&
            clock.nowMs() - started < MORE_BATCHES_WITHIN_MS
        ) {
            result = telemetry.runOnce()
            batches++
        }
        runCatching { onTelemetry(batches, result) }
        return result
    }

    private fun resultsPending() = runCatching(remoteResultsPending).getOrDefault(false)

    private fun remoteStep(fast: Boolean) {
        val now = clock.nowMs()
        if (!remoteScheduler.due(now, fast || resultsPending())) return
        val outcome = runCatching {
            if (!reconciled) { remoteReconcile(); reconciled = true }
            remotePoll()
        }.getOrNull()
        remoteScheduler.onPolled(now, outcome)
    }

    private fun recordingStep() {
        val now = clock.nowMs()
        if (!recordingScheduler.due(now, runCatching(recordingUrgent).getOrDefault(false))) return
        recordingScheduler.onPolled(now, runCatching(recordingPoll).getOrNull())
    }

    companion object {
        /** A request is valid for 30 s at least (recording start v1). */
        const val RECORDING_POLL_MS = 10_000L
        private const val MAX_BATCHES = 5
        private const val MORE_BATCHES_WITHIN_MS = 3_000L
    }
}
