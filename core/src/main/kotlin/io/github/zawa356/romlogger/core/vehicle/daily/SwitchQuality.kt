package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.ArrayDeque

/** Measured reading quality of one ECU link over [windowMs]. */
data class LinkQuality(
    val requestedHz: Double,
    /** Cycles per second that delivered at least one value. */
    val achievedHz: Double,
    /** Item reads without a valid ECU answer / all item reads. */
    val failedRatio: Double,
    val windowMs: Long,
)

/** Rates and failed reads of one ECU link (S13). [onObservation] is cheap: called on the polling thread. */
class EcuLinkQualityMeter(private val requestedHz: Double, private val nanoTime: () -> Long = System::nanoTime) {
    init { require(requestedHz > 0) { "without a fixed rate pass the expected one (KLineCapacity.expectedHz)" } }

    private class Cycle(val atNs: Long, val values: Int, val failed: Int)

    private val cycles = ArrayDeque<Cycle>()
    private var stoppedAtNs: Long? = null
    @Volatile var firstValueAtMs: Long? = null
        private set
    @Volatile var lastValueAtMs: Long? = null
        private set

    @Synchronized fun onObservation(o: RawObservation) {
        if (stoppedAtNs != null) return
        val values = o.values.count { it.value != null }
        if (values > 0) {
            if (firstValueAtMs == null) firstValueAtMs = o.capturedAtMs
            lastValueAtMs = o.capturedAtMs
        }
        val now = nanoTime()
        cycles.addLast(Cycle(now, values, o.missing.count {
            it.reason == SsmMissingReasons.NO_RESPONSE || it.reason == SsmMissingReasons.BAD_RESPONSE
        }))
        while (now - cycles.peekFirst().atNs > KEEP_NS) cycles.pollFirst()
    }

    /** The requested rate is too slow for a verdict within the bound. */
    val unjudgeable: Boolean = window(requestedHz) == null

    /** The link ends here (switch or stop): the summary then describes its last seconds. */
    @Synchronized fun stop() { if (stoppedAtNs == null) stoppedAtNs = nanoTime() }

    /** From the oldest kept cycle with a value until now (or [stop]); null before there is a full [window]. */
    @Synchronized fun summary(): LinkQuality? {
        val needMs = window(requestedHz) ?: return null
        val first = cycles.firstOrNull { it.values > 0 } ?: return null
        val spanMs = ((stoppedAtNs ?: nanoTime()) - first.atNs) / 1_000_000
        if (spanMs < needMs) return null
        val used = cycles.dropWhile { it !== first }
        val reads = used.sumOf { it.values + it.failed }
        return LinkQuality(requestedHz, (used.count { it.values > 0 } - 1) * 1000.0 / spanMs,
            if (reads == 0) 0.0 else used.sumOf { it.failed }.toDouble() / reads, spanMs)
    }

    companion object {
        private const val KEEP_NS = 10_000_000_000L
        const val MIN_WINDOW_MS = 3_000L
        const val MAX_WINDOW_MS = 6_000L

        /** Three periods, at least 3 s; null for rates too slow to judge within the bound of a switch. */
        fun window(hz: Double): Long? =
            if (hz <= 0) null else maxOf(MIN_WINDOW_MS, (3_000 / hz).toLong()).takeIf { it <= MAX_WINDOW_MS }
    }
}

/**
 * S13 (FR-SAFE-007): a remote switch counts as clearly worse only when the link before it was read
 * normally and the new one misses its own requested rate by more than half, or fails half of its
 * reads. Rates are compared with what each configuration asked for, so a slower plan is not "worse".
 */
object SwitchQualityRule {
    const val RATE = "quality_degraded:rate"
    const val READ_FAILURES = "quality_degraded:read_failures"

    fun isNormal(q: LinkQuality?): Boolean =
        q != null && q.achievedHz >= 0.8 * q.requestedHz && q.failedRatio <= 0.1

    fun degradation(before: LinkQuality?, after: LinkQuality?): String? = when {
        !isNormal(before) || after == null -> null
        after.failedRatio >= 0.5 -> READ_FAILURES
        after.achievedHz < 0.5 * after.requestedHz -> RATE
        else -> null
    }
}

/** Facts of a failed switch for the run's record; unknown values are null, never zero. */
object SwitchEvidence {
    fun json(before: EcuLinkQualityMeter?, after: EcuLinkQualityMeter?, restored: EcuLinkQualityMeter?): JsonObject = buildJsonObject {
        fun quality(suffix: String, q: LinkQuality?) {
            put("requested_hz_$suffix", q?.requestedHz)
            put("achieved_hz_$suffix", q?.achievedHz)
            put("failed_read_ratio_$suffix", q?.failedRatio)
        }
        quality("before", before?.summary())
        quality("after", after?.summary())
        put("last_value_at_ms", after?.lastValueAtMs ?: before?.lastValueAtMs)
        put("resumed_at_ms", restored?.firstValueAtMs)
    }
}

/** S13: whether the previous configuration may be opened again after a failed switch. Unknown = no. */
object SwitchRestoreRule {
    /**
     * [linkOpenConfirmed]: the failed link's last open passed adapter, firmware and pin 16; when it did
     * not (USB loss, low voltage, still opening) the same open would be forced again.
     */
    fun refusal(failure: String, linkOpenConfirmed: Boolean, adapterPresent: Boolean, authorized: Boolean): String? = when {
        failure in NEVER -> "not_safe_after_failure"
        !authorized -> "vehicle_authorization_ended"
        !adapterPresent -> "adapter_not_available"
        !linkOpenConfirmed -> "adapter_or_voltage_not_confirmed"
        else -> null
    }

    /** Local stop, safety refusal and storage problems: another profile would not help. */
    private val NEVER = setOf(EcuReadinessReasons.STOPPED, EcuReadinessReasons.LINK_REFUSED,
        EcuReadinessReasons.NO_LINK, EcuReadinessReasons.NOT_PERSISTED)
}
