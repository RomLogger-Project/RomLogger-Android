package io.github.zawa356.romlogger.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.zawa356.romlogger.RomLoggerApplication
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Background drain of the spool when the measurement service is not running (or in
 * addition to it; [SyncCoordinator.shared] serialises cycles). The runner owns its own
 * backoff and auth/incompatibility blocking, so the worker reports success for those
 * (except a short retry of the one-time drain while backing off, see [shouldRetry]).
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val runner: () -> SyncRunner = {
            (applicationContext as RomLoggerApplication).graph.sync
        }
        return try {
            val r = coroutineScope {
                launch {
                    try {
                        SyncCoordinator.backlog.drain(BUDGET_MS) { (applicationContext as RomLoggerApplication).graph.backlogSync }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "backlog cycle failed: ${e.javaClass.simpleName}")
                    }
                }
                SyncCoordinator.shared.drain(BUDGET_MS, runner)
            }
            if (shouldRetry(r, tags.contains(SyncScheduler.ONE_TIME_TAG), runAttemptCount)) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sync cycle failed: ${e.javaClass.simpleName}")
            Result.retry()
        } catch (e: NotImplementedError) {
            // AppGraph placeholder not wired yet (pre-integration builds).
            Log.w(TAG, "sync runner not wired")
            Result.success()
        }
    }

    companion object {
        private const val TAG = "SyncWorker"
        /** Well below the 10 minute WorkManager execution limit. */
        const val BUDGET_MS = 8L * 60 * 1000
        /** One-time drain retries while backing off: 30 s, 1, 2, 4, 8 min (about 15 min). */
        const val MAX_ONE_TIME_BACKOFF_RETRIES = 5

        /**
         * PROGRESS = budget exhausted with work left: let WorkManager reschedule soon.
         * BACKING_OFF on the one-time drain (e.g. recording stopped right after the Server
         * came back while the engine still waits): retry a few times with WorkManager
         * backoff instead of leaving the rest to the 15 min periodic job. The periodic job
         * never retries for BACKING_OFF (its backoff would stretch the period in a long
         * outage). NOTHING_TO_DO / BLOCKED (auth, incompatibility) end the work.
         */
        internal fun shouldRetry(result: SyncCycleResult, oneTime: Boolean, runAttemptCount: Int): Boolean = when (result) {
            SyncCycleResult.PROGRESS -> true
            SyncCycleResult.BACKING_OFF -> oneTime && runAttemptCount < MAX_ONE_TIME_BACKOFF_RETRIES
            SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> false
        }
    }
}
