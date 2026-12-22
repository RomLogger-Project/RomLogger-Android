package io.github.zawa356.romlogger.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** Enqueues [SyncWorker] as unique work. Safe to call repeatedly (KEEP policies). */
object SyncScheduler {
    const val PERIODIC_WORK = "romlogger-sync-periodic"
    const val ONE_TIME_WORK = "romlogger-sync-now"
    /** Marks the one-time drain so [SyncWorker] may retry it while the engine backs off. */
    const val ONE_TIME_TAG = "romlogger-sync-now-tag"

    private val connected: Constraints
        get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Periodic 15 min drain plus an immediate one-time drain, both needing a network. */
    fun schedule(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        val periodic = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, periodic)
        requestNow(context)
    }

    /**
     * One-time drain as soon as a network is available (KEEP: no duplicate queueing; a
     * drain already queued or running covers the request). Also called when recording
     * stops (S3-C finding 3) so leftovers do not wait for the 15 min periodic job; when
     * offline the network constraint holds it until connectivity returns.
     */
    fun requestNow(context: Context) = enqueue(context, ExistingWorkPolicy.KEEP)

    /**
     * S11: after a registration or definition change. REPLACE, because a drain that is already running
     * may have passed the changed state and one waiting in its retry backoff (up to minutes) belongs to
     * the old state. An interrupted cycle loses nothing: only confirmed records are marked as sent.
     */
    fun requestAfterChange(context: Context) = enqueue(context, ExistingWorkPolicy.REPLACE)

    private fun enqueue(context: Context, policy: ExistingWorkPolicy) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .addTag(ONE_TIME_TAG)
            .setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(ONE_TIME_WORK, policy, req)
    }
}
