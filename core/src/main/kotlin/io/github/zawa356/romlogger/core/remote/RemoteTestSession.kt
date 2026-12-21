package io.github.zawa356.romlogger.core.remote

/**
 * Owner-enabled remote measurement test session (S5, updated instructions 2026-12-21).
 *
 * Remote claim/apply are OFF by default in every build. A build that allows it (only the
 * integrated Field Test candidate; [buildAllowed] is a code constant) lets the owner turn it
 * on ON THE DEVICE for one recording run, after confirming the test scope at the stopped
 * vehicle. Nothing on the Server can turn it on.
 *
 * The session is in memory only (a process restart ends it) and ends by itself when
 * - the bound run ends or a different run starts,
 * - [maxDurationMs] passes,
 * - the user stops logging or ends it ([end]).
 *
 * It never re-enables itself; after it ends the owner has to enable it again.
 */
class RemoteTestSession(
    private val buildAllowed: Boolean,
    private val nowMs: () -> Long,
    private val currentRunId: () -> String?,
    private val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
) {
    private data class Active(val runId: String, val untilMs: Long)

    @Volatile private var active: Active? = null

    sealed class EnableResult {
        data class Enabled(val runId: String, val untilMs: Long) : EnableResult()
        data class Refused(val reason: String) : EnableResult()
    }

    /** Local user action only (device UI). Requires a running run; binds the session to it. */
    @Synchronized
    fun enableByOwner(durationMs: Long = maxDurationMs): EnableResult {
        if (!buildAllowed) return EnableResult.Refused("not_allowed_in_this_build")
        val run = currentRunId() ?: return EnableResult.Refused("not_logging")
        val until = nowMs() + durationMs.coerceIn(1L, maxDurationMs)
        active = Active(run, until)
        return EnableResult.Enabled(run, until)
    }

    /** Local user action, logging stop, or any safety stop. */
    @Synchronized fun end() { active = null }

    /** True only while the bound run is the current run and the time limit has not passed. */
    @Synchronized fun isActive(): Boolean {
        val a = active ?: return false
        if (!buildAllowed || nowMs() >= a.untilMs || currentRunId() != a.runId) {
            active = null
            return false
        }
        return true
    }

    /** Remaining time while active (for the UI), else null. */
    @Synchronized fun remainingMs(): Long? = if (isActive()) active?.let { (it.untilMs - nowMs()).coerceAtLeast(0) } else null

    companion object {
        /** Upper bound of one test session (stopped-vehicle acceptance). */
        const val DEFAULT_MAX_DURATION_MS = 60L * 60_000L
    }
}
