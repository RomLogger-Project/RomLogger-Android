package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure JVM (no android.* calls) so it is unit-testable without Robolectric.
 *
 * Process-wide single-flight gate for sync cycles. [SyncRunner] must never run cycles
 * concurrently; the foreground service loop and [SyncWorker] both go through [shared].
 */
class SyncCoordinator(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: Clock = SystemClock,
) {
    private val mutex = Mutex()

    /** True while a cycle is executing. */
    val isBusy: Boolean get() = mutex.isLocked

    /**
     * Runs one cycle unless another one is in flight. Returns null when skipped.
     * Used by the low-latency service loop: skipping is fine, the next tick retries.
     */
    suspend fun runCycleIfIdle(runner: () -> SyncRunner): SyncCycleResult? {
        if (!mutex.tryLock()) return null
        try {
            return execute(runner)
        } finally {
            mutex.unlock()
        }
    }

    /** Waits for any in-flight cycle, then runs one. */
    suspend fun runCycle(runner: () -> SyncRunner): SyncCycleResult =
        mutex.withLock { execute(runner) }

    /**
     * Runs cycles until the runner reports NOTHING_TO_DO / BACKING_OFF / BLOCKED or the
     * time budget is spent. Returns the last result (PROGRESS when cut by the budget).
     */
    suspend fun drain(budgetMs: Long, runner: () -> SyncRunner): SyncCycleResult {
        val deadline = clock.nowMs() + budgetMs
        var last: SyncCycleResult
        do {
            last = runCycle(runner)
            if (last != SyncCycleResult.PROGRESS) return last
        } while (clock.nowMs() < deadline)
        return last
    }

    private suspend fun execute(runner: () -> SyncRunner): SyncCycleResult =
        withContext(dispatcher) { runner().runOnce() }

    companion object {
        /** The one instance shared by service and WorkManager inside this process. */
        val shared: SyncCoordinator by lazy { SyncCoordinator() }

        /** The same for the backlog stream, which runs beside [shared]. */
        val backlog: SyncCoordinator by lazy { SyncCoordinator() }
    }
}
