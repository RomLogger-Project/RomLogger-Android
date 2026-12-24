package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.RawObservation
import kotlinx.coroutines.flow.StateFlow

/**
 * S6 review P1-1: readiness of the NEW ECU link after a remote measurement switch.
 *
 * A switch is only reported `verified` after the new link opened (adapter identify, firmware,
 * pin 16), the ECU init and the post-init rebind/capacity check passed and at least one
 * observation with at least one ECU value arrived ([onObservation]: polling only begins after
 * all of those) AND (review a67efd1) such a value of the new revision was actually written to the
 * spool ([await]'s `persisted`): a value that was only seen, queued, dropped or failed to write is
 * never success. A final link failure, no value within the bound or a local stop is a failure
 * with a reason ([EcuReadinessReasons]); the caller then stops the ECU (explicit safe state).
 */
class EcuLinkReadiness {
    private val lock = Object()
    @Volatile var valueSeen: Boolean = false
        private set

    /** Tap of every observation of the link (cheap; called on the polling thread). */
    fun onObservation(o: RawObservation) {
        if (valueSeen || o.values.none { it.value != null }) return
        synchronized(lock) {
            valueSeen = true
            lock.notifyAll()
        }
    }

    /**
     * Waits at most [timeoutMs] for the first ECU value. Returns null when ready, else a reason.
     * [aborted] (local stop, run ended, not logging) is checked every [pollMs] and wins over waiting.
     * `UNAVAILABLE` (transient USB open failure, retried within the run's reconnect budget) keeps
     * waiting; `ERROR` is final for the switch (the source stopped or is about to reconnect after a
     * failed init: never reported as success).
     */
    fun await(
        state: StateFlow<SourceState>,
        timeoutMs: Long,
        aborted: () -> Boolean,
        persisted: () -> Boolean,
        pollMs: Long = 20,
    ): String? {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            // Stop / link failure are checked before any success (a seen value alone never wins).
            if (aborted()) return EcuReadinessReasons.STOPPED
            val st = state.value
            when (st.status) {
                SourceStatus.ERROR -> return EcuReadinessReasons.forError(st.detail)
                SourceStatus.IDLE -> if (startedSeen) return EcuReadinessReasons.STOPPED
                else -> startedSeen = true
            }
            if (valueSeen && persisted()) return null
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return if (valueSeen) EcuReadinessReasons.NOT_PERSISTED else EcuReadinessReasons.NO_VALUE
            val waitMs = minOf(pollMs, left).coerceAtLeast(1)
            if (valueSeen) Thread.sleep(waitMs) else synchronized(lock) { if (!valueSeen) lock.wait(waitMs) }
        }
    }

    /**
     * S13: after [await] succeeded, watches the new link for [SwitchQualityRule]'s window. Skipped (null
     * at once) when the link before the switch gives nothing to compare with. Stop and link errors win.
     */
    fun awaitQuality(
        state: StateFlow<SourceState>,
        before: LinkQuality?,
        meter: EcuLinkQualityMeter,
        aborted: () -> Boolean,
        pollMs: Long = 20,
    ): String? {
        if (!SwitchQualityRule.isNormal(before)) return null
        val end = System.nanoTime() + EcuLinkQualityMeter.MAX_WINDOW_MS * 1_000_000 + 500_000_000
        while (System.nanoTime() < end) {
            if (aborted()) return EcuReadinessReasons.STOPPED
            val st = state.value
            if (st.status != SourceStatus.RUNNING) {
                return if (st.status == SourceStatus.ERROR) EcuReadinessReasons.forError(st.detail) else EcuReadinessReasons.LINK_ERROR
            }
            val now = meter.summary()
            if (now != null) return SwitchQualityRule.degradation(before, now)
            if (meter.unjudgeable) return null
            Thread.sleep(pollMs)
        }
        return null
    }

    @Volatile private var startedSeen = false
}

/** `result_reason` codes of a failed switch verification (reported as `verification_failed:<code>`). */
object EcuReadinessReasons {
    /** Bound of the wait so that approval -> verified stays inside the 10 s target. */
    const val SWITCH_READY_TIMEOUT_MS = 8_000L

    const val NO_LINK = "ecu_not_ready:no_new_link"
    const val LINK_REFUSED = "ecu_not_ready:link_refused"
    const val INIT_FAILED = "ecu_not_ready:ecu_init_failed"
    const val PLAN_REFUSED = "ecu_not_ready:plan_refused_after_init"
    const val NO_RESPONSE = "ecu_not_ready:ecu_no_response"
    const val LINK_ERROR = "ecu_not_ready:link_error"
    const val NO_VALUE = "ecu_not_ready:no_ecu_value_within_timeout"
    /** A value was read but none of the new revision was written to the spool within the bound. */
    const val NOT_PERSISTED = "ecu_not_ready:ecu_value_not_persisted"
    const val STOPPED = "ecu_not_ready:stopped_before_ready"

    /** Maps the [io.github.zawa356.romlogger.core.vehicle.SsmEcuSource] ERROR detail to a code (no IDs/addresses). */
    fun forError(detail: String?): String {
        val d = detail.orEmpty()
        return when {
            d.startsWith("vehicle link refused") -> LINK_REFUSED
            d.startsWith("ECU init failed") -> INIT_FAILED
            d.startsWith("ECU plan refused after init") || d.startsWith("none of the requested") ||
                d.startsWith("too many ECU parameters") -> PLAN_REFUSED
            d.startsWith("ECU stopped responding") -> NO_RESPONSE
            else -> LINK_ERROR
        }
    }
}
