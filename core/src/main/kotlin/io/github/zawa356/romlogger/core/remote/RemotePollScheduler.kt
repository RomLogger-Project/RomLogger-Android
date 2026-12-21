package io.github.zawa356.romlogger.core.remote

/**
 * When the sync loop polls `commands/claim` (S5 addendum: 2 s while recording with remote
 * changes enabled, so an approved plan is recording within ~10 s). Pure and single-threaded
 * (called from the single-flight sync cycle).
 *
 * - [fastMs] while `fast` (recording + remote enabled), else [slowMs] (unchanged 30 s; with
 *   remote off the processor sends nothing anyway).
 * - Turning fast on (owner enabled the session, recording started) polls at once.
 * - A failed reconcile/claim (network, 5xx, 429...) backs off exponentially from [fastMs] up
 *   to [maxBackoffMs] and honours Retry-After; the first success resets it. No parallel or
 *   unbounded retries: one poll per due slot.
 */
class RemotePollScheduler(
    private val slowMs: Long = DEFAULT_SLOW_MS,
    private val fastMs: Long = DEFAULT_FAST_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
) {
    private var lastPollMs: Long? = null
    private var wasFast = false
    private var failures = 0
    private var notBeforeMs = Long.MIN_VALUE

    fun due(nowMs: Long, fast: Boolean): Boolean {
        val rising = fast && !wasFast
        wasFast = fast
        if (nowMs < notBeforeMs) return false
        val last = lastPollMs ?: return true
        if (rising && failures == 0) return true
        return nowMs - last >= if (fast) fastMs else slowMs
    }

    /** Call after each poll with its outcome ([PollOutcome] / [ReconcileOutcome]). */
    fun onPolled(nowMs: Long, outcome: Any?) {
        lastPollMs = nowMs
        val retryAfterSec = when (outcome) {
            is PollOutcome.ClaimFailed -> outcome.retryAfterSec ?: -1
            is PollOutcome.ReconcileFailed -> outcome.retryAfterSec ?: -1
            is ReconcileOutcome.Failed -> outcome.retryAfterSec ?: -1
            is PollOutcome.ReportsPending -> if (outcome.failed) (outcome.retryAfterSec?.takeIf { it > 0 } ?: -1) else null
            is PollOutcome.NotAligned -> -1
            null -> -1 // exception in the poll: treat as failure
            else -> null
        }
        if (retryAfterSec == null) {
            failures = 0
            notBeforeMs = Long.MIN_VALUE
            return
        }
        failures = (failures + 1).coerceAtMost(30)
        val backoff = (fastMs shl (failures - 1).coerceAtMost(20)).coerceAtMost(maxBackoffMs)
        val retryAfter = if (retryAfterSec > 0) retryAfterSec * 1000 else 0
        notBeforeMs = nowMs + maxOf(backoff, retryAfter)
    }

    val consecutiveFailures: Int get() = failures

    companion object {
        const val DEFAULT_SLOW_MS = 30_000L
        const val DEFAULT_FAST_MS = 2_000L
        const val DEFAULT_MAX_BACKOFF_MS = 60_000L
    }
}
