package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.spool.SpoolStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UploadBacklogLogTest {
    @Test fun aCycleIsOneComparableLine() {
        assertEquals("backlog batches=3 PROGRESS pending=130 bytes=52000 oldest=75000ms",
            UploadBacklogLog.line(3, SyncCycleResult.PROGRESS, SpoolStats(130, 52_000, 0, 25_000), nowMs = 100_000))
        assertEquals("backlog batches=1 BACKING_OFF pending=5 bytes=900 oldest=0ms",
            UploadBacklogLog.line(1, SyncCycleResult.BACKING_OFF, SpoolStats(5, 900, 0, 100_500), nowMs = 100_000))
        assertEquals("backlog batches=1 PROGRESS pending=0", UploadBacklogLog.line(1, SyncCycleResult.PROGRESS, SpoolStats(0, 0, 0, null), 1))
    }

    @Test fun anIdleCycleIsNotLogged() =
        assertNull(UploadBacklogLog.line(1, SyncCycleResult.NOTHING_TO_DO, SpoolStats(0, 0, 0, null), 1))
}
