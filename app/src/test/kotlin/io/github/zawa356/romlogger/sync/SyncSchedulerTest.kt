package io.github.zawa356.romlogger.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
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
}
