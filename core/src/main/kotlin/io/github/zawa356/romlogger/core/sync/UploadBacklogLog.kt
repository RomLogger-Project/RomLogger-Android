package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.spool.SpoolStats

/**
 * One line per upload cycle, to compare how far uploads are behind the recording between versions: what is
 * still unsent and the age of its oldest record. No identifiers and no values.
 */
object UploadBacklogLog {
    /** Null when there was nothing to send. */
    fun line(batches: Int, result: SyncCycleResult, left: SpoolStats, nowMs: Long): String? {
        if (result == SyncCycleResult.NOTHING_TO_DO && left.pendingRecords == 0L) return null
        val oldest = left.oldestPendingAtMs?.let { " bytes=${left.pendingBytes} oldest=${(nowMs - it).coerceAtLeast(0)}ms" }.orEmpty()
        return "backlog batches=$batches $result pending=${left.pendingRecords}$oldest"
    }
}
