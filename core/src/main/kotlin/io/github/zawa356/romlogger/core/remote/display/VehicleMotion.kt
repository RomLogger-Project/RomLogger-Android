package io.github.zawa356.romlogger.core.remote.display

import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.StandardParameters

enum class VehicleMotion { STOPPED, MOVING, UNKNOWN }

/**
 * Decides whether the vehicle is certainly standing still, from the values the logger already
 * reads (nothing is requested from the ECU for this). Used only to decide when a remotely received
 * layout may replace the one on screen.
 *
 * - Any fresh speed above the threshold = MOVING, whatever the other source says.
 * - STOPPED needs a fresh ECU speed of 0, or a fresh low GNSS speed with a good reported accuracy,
 *   seen without interruption for [settleMs].
 * - Everything else (not recording, old, missing or contradictory values) = UNKNOWN.
 * - Synthetic speeds never prove that a real vehicle stands still: once any measured value is
 *   present, only measured speeds count.
 *
 * Not thread-safe; [RemoteDisplayPresetReceiver] serializes access.
 */
class VehicleMotionDetector(
    private val freshMs: Long = 3_000,
    private val settleMs: Long = 3_000,
) {
    private var candidateSince: Long? = null
    private var lastSeen: Long? = null
    private var candidateRun: String? = null

    fun observe(snapshot: SessionSnapshot, nowMs: Long): VehicleMotion {
        val instant = instant(snapshot, nowMs)
        val gap = lastSeen?.let { nowMs - it } ?: 0
        lastSeen = nowMs
        if (instant != VehicleMotion.STOPPED) {
            candidateSince = null
            return instant
        }
        // A pause between two looks (or a clock step) proves nothing about the time in between.
        if (gap !in 0..freshMs || candidateRun != snapshot.runId) candidateSince = null
        candidateRun = snapshot.runId
        val since = candidateSince ?: nowMs.also { candidateSince = it }
        return if (nowMs - since >= settleMs) VehicleMotion.STOPPED else VehicleMotion.UNKNOWN
    }

    /** One look, without the settle time. */
    private fun instant(s: SessionSnapshot, nowMs: Long): VehicleMotion {
        if (s.loggerState != LoggerState.LOGGING) return VehicleMotion.UNKNOWN
        val measuredOnly = s.latest.values.any { it.provenance != Provenance.SYNTHETIC }
        fun fresh(id: String): Double? = s.latest[id]?.takeIf { usable(it, measuredOnly, nowMs) }?.value?.value
        val ecuKmh = fresh(StandardParameters.VEHICLE_SPEED.parameterId)
        val gnssMs = fresh(StandardParameters.GNSS_SPEED.parameterId)
        val gnssAccuracy = fresh(StandardParameters.GNSS_SPEED_ACCURACY.parameterId)
        if (ecuKmh != null && ecuKmh >= MOVING_KMH) return VehicleMotion.MOVING
        // GNSS speed jitters while parked: above its own error it is movement.
        if (gnssMs != null && gnssMs >= maxOf(GNSS_STOPPED_MS, gnssAccuracy ?: 0.0)) return VehicleMotion.MOVING
        if (ecuKmh != null) return VehicleMotion.STOPPED
        return if (gnssMs != null && gnssMs < GNSS_STOPPED_MS && gnssAccuracy != null && gnssAccuracy <= GNSS_GOOD_ACCURACY_MS) {
            VehicleMotion.STOPPED
        } else {
            VehicleMotion.UNKNOWN
        }
    }

    private fun usable(v: LatestValue, measuredOnly: Boolean, nowMs: Long): Boolean =
        v.value.value.isFinite() && nowMs - v.capturedAtMs in -CLOCK_TOLERANCE_MS..freshMs &&
            (!measuredOnly || v.provenance != Provenance.SYNTHETIC)

    private companion object {
        const val MOVING_KMH = 1.0
        const val GNSS_STOPPED_MS = 0.7
        const val GNSS_GOOD_ACCURACY_MS = 1.0
        const val CLOCK_TOLERANCE_MS = 1_000L
    }
}
