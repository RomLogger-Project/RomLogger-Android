package io.github.zawa356.romlogger.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncSchedulerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun schedulesUniquePeriodicAndOneTimeWithoutDuplicates() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        SyncScheduler.schedule(ctx)
        SyncScheduler.schedule(ctx)
        val wm = WorkManager.getInstance(ctx)
        val periodic = wm.getWorkInfosForUniqueWork(SyncScheduler.PERIODIC_WORK).get()
        val once = wm.getWorkInfosForUniqueWork(SyncScheduler.ONE_TIME_WORK).get()
        assertEquals(1, periodic.size)
        assertEquals(1, once.size)
        // Network constraint not met in the test driver: work stays enqueued (never runs here).
        assertEquals(WorkInfo.State.ENQUEUED, periodic.single().state)
        assertEquals(WorkInfo.State.ENQUEUED, once.single().state)
    }

    @Test fun requestNowAfterStopIsTaggedAndNotDuplicated() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        SyncScheduler.requestNow(ctx)
        SyncScheduler.requestNow(ctx) // e.g. stop right after app start: still one drain
        val once = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(SyncScheduler.ONE_TIME_WORK).get()
        assertEquals(1, once.size)
        assertTrue(once.single().tags.contains(SyncScheduler.ONE_TIME_TAG))
        // Waits for a network (constraint) instead of running offline.
        assertEquals(WorkInfo.State.ENQUEUED, once.single().state)
    }

    @Test fun workerRetriesOnlyTheOneTimeDrainWhileBackingOffAndOnlyAFewTimes() {
        // PROGRESS always reschedules soon; NOTHING_TO_DO / BLOCKED never retry.
        assertTrue(SyncWorker.shouldRetry(SyncCycleResult.PROGRESS, oneTime = false, runAttemptCount = 0))
        assertFalse(SyncWorker.shouldRetry(SyncCycleResult.NOTHING_TO_DO, oneTime = true, runAttemptCount = 0))
        assertFalse(SyncWorker.shouldRetry(SyncCycleResult.BLOCKED, oneTime = true, runAttemptCount = 0))
        // BACKING_OFF: one-time drain retries (bounded); periodic leaves it to its period.
        assertTrue(SyncWorker.shouldRetry(SyncCycleResult.BACKING_OFF, oneTime = true, runAttemptCount = 0))
        assertTrue(SyncWorker.shouldRetry(SyncCycleResult.BACKING_OFF, oneTime = true,
            runAttemptCount = SyncWorker.MAX_ONE_TIME_BACKOFF_RETRIES - 1))
        assertFalse(SyncWorker.shouldRetry(SyncCycleResult.BACKING_OFF, oneTime = true,
            runAttemptCount = SyncWorker.MAX_ONE_TIME_BACKOFF_RETRIES))
        assertFalse(SyncWorker.shouldRetry(SyncCycleResult.BACKING_OFF, oneTime = false, runAttemptCount = 0))
    }
}
