package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.remote.RemotePollScheduler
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
    private val statusReport: () -> Unit,
    private val remoteReconcile: () -> Any?,
    private val remotePoll: () -> Any?,
    /** Deletes only ACKED records past retention / over the byte cap (never PENDING). */
    private val purgeAcked: () -> Unit = {},
    private val purgeIntervalMs: Long = 3_600_000,
    private val statusIntervalMs: Long = 10_000,
    private val remoteIntervalMs: Long = RemotePollScheduler.DEFAULT_SLOW_MS,
    /**
     * S5 addendum: true while recording with remote measurement changes enabled. Then claim is
     * polled every 2 s (the service loop's SYNC_INTERVAL_MS) and BEFORE telemetry, so an upload
     * backlog cannot delay an approved plan; failures back off (RemotePollScheduler).
     */
    private val remoteFast: () -> Boolean = { false },
    /** S13: unsent remote results exist; they are polled at the fast pace (with the same back-off). */
    private val remoteResultsPending: () -> Boolean = { false },
    private val remoteScheduler: RemotePollScheduler = RemotePollScheduler(slowMs = remoteIntervalMs),
) : SyncRunner {
    override val status: StateFlow<SyncStatus> get() = telemetry.status

    private var lastStatusMs = Long.MIN_VALUE / 2
    private var lastPurgeMs = Long.MIN_VALUE / 2
    private var reconciled = false

    override fun runOnce(): SyncCycleResult {
        val fast = runCatching(remoteFast).getOrDefault(false)
        if (fast) remoteStep(fast)
        val result = telemetry.runOnce()
        val now = clock.nowMs()
        if (now - lastStatusMs >= statusIntervalMs) {
            lastStatusMs = now
            runCatching { statusReport() }
        }
        if (!fast) remoteStep(fast)
        if (now - lastPurgeMs >= purgeIntervalMs) {
            lastPurgeMs = now
            runCatching { purgeAcked() }
        }
        // S13: a one-time sync (after a stop, or when the network is back) retries while results are unsent.
        return if (result == SyncCycleResult.NOTHING_TO_DO && resultsPending()) SyncCycleResult.BACKING_OFF else result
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
}
