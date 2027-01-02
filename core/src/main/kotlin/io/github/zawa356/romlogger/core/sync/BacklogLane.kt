package io.github.zawa356.romlogger.core.sync

import kotlinx.coroutines.flow.StateFlow

/**
 * The second stream of telemetry ([SendOrder.BACKLOG]): what piled up out of coverage is sent beside the
 * new records, so neither waits for the other (zawa, 2027-01-02). Cycles of one lane run serially.
 */
class BacklogLane(private val backlog: SyncRunner, private val live: StateFlow<SyncStatus>) : SyncRunner by backlog {
    private var seenAckAtMs: Long? = null

    override fun runOnce(): SyncCycleResult {
        // The new records got through: a delay left over from the outage is no longer needed.
        val ack = live.value.lastAckAtMs
        if (ack != seenAckAtMs) { seenAckAtMs = ack; backlog.onServerReachableAgain() }
        return backlog.runOnce()
    }

    companion object {
        /** Pause while nothing old waits or the lane backs off. */
        const val IDLE_MS = 10_000L

        fun pauseMs(result: SyncCycleResult?, batchFull: Boolean, cycleMs: Long): Long =
            if (result == SyncCycleResult.PROGRESS) SyncPacing.pauseMs(result, batchFull, cycleMs) else IDLE_MS
    }
}
