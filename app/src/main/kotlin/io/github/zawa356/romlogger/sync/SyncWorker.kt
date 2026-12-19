package io.github.zawa356.romlogger.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.zawa356.romlogger.RomLoggerApplication
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncRunner
import kotlinx.coroutines.CancellationException

/**
 * Background drain of the spool when the measurement service is not running (or in
 * addition to it; [SyncCoordinator.shared] serialises cycles). The runner owns its own
 * backoff and auth/incompatibility blocking, so the worker reports success for those.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val runner: () -> SyncRunner = {
            (applicationContext as RomLoggerApplication).graph.sync
        }
        return try {
            when (SyncCoordinator.shared.drain(BUDGET_MS, runner)) {
                // PROGRESS = budget exhausted with work left: let WorkManager reschedule soon.
                SyncCycleResult.PROGRESS -> Result.retry()
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BACKING_OFF, SyncCycleResult.BLOCKED -> Result.success()
            }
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
    }
}
