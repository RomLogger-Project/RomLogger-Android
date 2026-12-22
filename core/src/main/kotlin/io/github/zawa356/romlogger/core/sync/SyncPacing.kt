package io.github.zawa356.romlogger.core.sync

/** Pause of the recording sync loop between two cycles. */
object SyncPacing {
    const val INTERVAL_MS = 2_000L

    /** Shortest distance between the starts of two cycles while a backlog is sent (at most 2 batches/s). */
    const val MIN_CYCLE_MS = 500L

    /**
     * [result] null = cycle skipped (another one is running). Only a committed full batch means a
     * backlog; everything else, back-off included, keeps [INTERVAL_MS].
     */
    fun pauseMs(result: SyncCycleResult?, batchFull: Boolean, cycleMs: Long): Long =
        if (result == SyncCycleResult.PROGRESS && batchFull) (MIN_CYCLE_MS - cycleMs).coerceIn(0, MIN_CYCLE_MS) else INTERVAL_MS
}
