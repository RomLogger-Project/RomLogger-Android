package io.github.zawa356.romlogger.sync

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
    private val remoteReconcile: () -> Unit,
    private val remotePoll: () -> Unit,
    /** Deletes only ACKED records past retention / over the byte cap (never PENDING). */
    private val purgeAcked: () -> Unit = {},
    private val purgeIntervalMs: Long = 3_600_000,
    private val statusIntervalMs: Long = 10_000,
    private val remoteIntervalMs: Long = 30_000,
) : SyncRunner {
    override val status: StateFlow<SyncStatus> get() = telemetry.status

    private var lastStatusMs = Long.MIN_VALUE / 2
    private var lastRemoteMs = Long.MIN_VALUE / 2
    private var lastPurgeMs = Long.MIN_VALUE / 2
    private var reconciled = false

    override fun runOnce(): SyncCycleResult {
        val result = telemetry.runOnce()
        val now = clock.nowMs()
        if (now - lastStatusMs >= statusIntervalMs) {
            lastStatusMs = now
            runCatching { statusReport() }
        }
        if (now - lastRemoteMs >= remoteIntervalMs) {
            lastRemoteMs = now
            runCatching {
                if (!reconciled) { remoteReconcile(); reconciled = true }
                remotePoll()
            }
        }
        if (now - lastPurgeMs >= purgeIntervalMs) {
            lastPurgeMs = now
            runCatching { purgeAcked() }
        }
        return result
    }
}
