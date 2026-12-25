package io.github.zawa356.romlogger.core.acquisition

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * S6 review P1-2/P1-3: one process-wide order for run start, run stop and device maintenance
 * (adapter check, definition import, source mode change).
 *
 * - Start and stop run one after another on a single worker thread; a stop requested while a
 *   start is still in progress marks that start cancelled at once ([Attempt.cancelled]): the
 *   start checks it before binding/opening anything ([Attempt.ensureActive]) and gives up, and
 *   the queued stop task then ends whatever the start already began.
 * - Every run has a generation; the end of run N ([Callbacks.end]) is handed N, so it can never
 *   revoke what run N+1 created.
 * - Maintenance ([tryBeginMaintenance]) is refused while a run is starting, recording or stopping;
 *   a start waits (bounded, [maintenanceWaitMs]) for a maintenance in progress, else it is refused.
 *
 * Callbacks run on the worker thread; exceptions are passed to [Callbacks.failed].
 */
class RunSequencer(
    private val maintenanceWaitMs: Long = DEFAULT_MAINTENANCE_WAIT_MS,
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "run-sequencer").apply { isDaemon = true }
    },
) {
    enum class Phase { IDLE, STARTING, RUNNING, STOPPING }

    /** One start attempt (= one run generation). */
    inner class Attempt internal constructor(val generation: Long) {
        val cancelled: Boolean get() = synchronized(lock) { cancelledGeneration >= generation }

        /** Throws [RunCancelledException] when a stop was requested for this run. */
        fun ensureActive() {
            if (cancelled) throw RunCancelledException()
        }
    }

    interface Callbacks {
        /** Builds and starts the run. Call [Attempt.ensureActive] before each step that binds or opens something. */
        fun start(attempt: Attempt)
        /** The start was cancelled by a stop before it completed: undo what it created (no session was started). */
        fun cancelled(attempt: Attempt)
        /** The start failed with [error] (refusal, exception). */
        fun failed(attempt: Attempt, error: Throwable)
    }

    sealed class StartDecision {
        class Accepted(val generation: Long) : StartDecision()
        /** A run is already starting/recording/stopping. */
        object Busy : StartDecision()
    }

    private val lock = Object()
    private var phase = Phase.IDLE
    private var generation = 0L
    private var cancelledGeneration = 0L
    private var maintenance = 0
    private var exclusive = false
    /** Generation whose start completed (session started) and that has not ended yet. */
    private var startedGeneration = 0L

    val currentPhase: Phase get() = synchronized(lock) { phase }

    /** Starting, recording or stopping: definitions, source mode and adapter checks are locked. */
    val runActive: Boolean get() = synchronized(lock) { phase != Phase.IDLE }

    /** Generation of the run in progress (0 = none yet). */
    val currentGeneration: Long get() = synchronized(lock) { generation }

    /**
     * Requests a run start. [callbacks] run on the worker; [onMaintenanceTimeout] is called (on the
     * worker) instead of [Callbacks.start] when a maintenance did not end within [maintenanceWaitMs].
     */
    fun requestStart(callbacks: Callbacks, onMaintenanceTimeout: (Attempt) -> Unit): StartDecision {
        val attempt = synchronized(lock) {
            if (phase != Phase.IDLE) return StartDecision.Busy
            phase = Phase.STARTING
            generation++
            Attempt(generation)
        }
        worker.execute { runStart(attempt, callbacks, onMaintenanceTimeout) }
        return StartDecision.Accepted(attempt.generation)
    }

    private fun runStart(attempt: Attempt, callbacks: Callbacks, onMaintenanceTimeout: (Attempt) -> Unit) {
        if (!awaitNoMaintenance(attempt)) {
            finishStart(attempt, started = false)
            runCatching { onMaintenanceTimeout(attempt) }
            return
        }
        try {
            attempt.ensureActive()
            callbacks.start(attempt)
            finishStart(attempt, started = true)
        } catch (e: RunCancelledException) {
            finishStart(attempt, started = false)
            runCatching { callbacks.cancelled(attempt) }
        } catch (e: Throwable) {
            finishStart(attempt, started = false)
            runCatching { callbacks.failed(attempt, e) }
        }
    }

    /** False on timeout. A stop requested meanwhile ends the wait at once (the start is then cancelled). */
    private fun awaitNoMaintenance(attempt: Attempt): Boolean = synchronized(lock) {
        val end = System.nanoTime() + maintenanceWaitMs * 1_000_000
        while (maintenance > 0 && !attempt.cancelled) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return false
            lock.wait(left)
        }
        true
    }

    private fun finishStart(attempt: Attempt, started: Boolean) = synchronized(lock) {
        if (attempt.generation != generation) return@synchronized
        if (started) {
            startedGeneration = attempt.generation
            // A stop that arrived meanwhile keeps STOPPING (its task is queued behind this one).
            if (phase == Phase.STARTING) phase = Phase.RUNNING
        } else if (phase == Phase.STARTING) {
            phase = Phase.IDLE
            lock.notifyAll()
        }
        // started = false while STOPPING: the queued stop task returns the phase to IDLE.
    }

    /**
     * Requests the stop of the current run (also while it is still starting). [end] runs on the
     * worker after any start in progress, with the generation of the run to end and whether its
     * session was started; it runs even when nothing was started (to release the service).
     * Returns false when no run was starting/recording.
     */
    fun requestStop(end: (generation: Long, sessionStarted: Boolean) -> Unit): Boolean {
        val gen = synchronized(lock) {
            if (phase != Phase.STARTING && phase != Phase.RUNNING) return false
            phase = Phase.STOPPING
            cancelledGeneration = generation
            lock.notifyAll()
            generation
        }
        worker.execute {
            val started = synchronized(lock) { startedGeneration == gen }
            try {
                end(gen, started)
            } finally {
                synchronized(lock) {
                    if (startedGeneration == gen) startedGeneration = 0
                    if (generation == gen && phase == Phase.STOPPING) phase = Phase.IDLE
                    lock.notifyAll()
                }
            }
        }
        return true
    }

    /** Device maintenance (adapter check, definition import, mode change). False while a run is active. */
    fun tryBeginMaintenance(): Boolean = synchronized(lock) {
        if (phase != Phase.IDLE || exclusive) return false
        maintenance++
        true
    }

    /** A maintenance that tolerates no other one (change of the vehicle). Ended by [endMaintenance]. */
    fun tryBeginExclusiveMaintenance(): Boolean = synchronized(lock) {
        if (phase != Phase.IDLE || maintenance > 0) return false
        maintenance = 1
        exclusive = true
        true
    }

    fun endMaintenance() = synchronized(lock) {
        if (maintenance > 0) maintenance--
        if (maintenance == 0) exclusive = false
        lock.notifyAll()
    }

    /** Waits until the worker has run everything queued so far (tests). */
    fun awaitIdle(timeoutMs: Long = 10_000): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        worker.execute { done.countDown() }
        return done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    companion object {
        /** A start waits at most this long for an adapter check / definition import to finish. */
        const val DEFAULT_MAINTENANCE_WAIT_MS = 5_000L
    }
}

class RunCancelledException : RuntimeException("run stop requested before the start completed")
