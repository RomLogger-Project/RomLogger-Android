package io.github.zawa356.romlogger.core.remote.display

import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.StandardParameters
import kotlin.test.Test
import kotlin.test.assertEquals

/** Synthetic snapshots of the given speeds (test data only). */
internal fun speedSnapshot(
    nowMs: Long, ecuKmh: Double? = null, gnssMs: Double? = null, gnssAccuracy: Double? = null,
    provenance: Provenance = Provenance.SYNTHETIC, gnssProvenance: Provenance = provenance,
    state: LoggerState = LoggerState.LOGGING, runId: String = "run-1",
): SessionSnapshot {
    val latest = buildMap {
        fun add(p: io.github.zawa356.romlogger.core.model.ParameterDef, v: Double?, pr: Provenance) {
            if (v != null) put(p.parameterId, LatestValue(ParamValue(p.parameterId, v), p.channel, pr, nowMs))
        }
        add(StandardParameters.VEHICLE_SPEED, ecuKmh, provenance)
        add(StandardParameters.GNSS_SPEED, gnssMs, gnssProvenance)
        add(StandardParameters.GNSS_SPEED_ACCURACY, gnssAccuracy, gnssProvenance)
    }
    return SessionSnapshot(state, runId, null, null, latest, emptyMap(), nowMs, null, 0, null)
}

class VehicleMotionDetectorTest {
    private val t0 = 1_800_000_000_000L
    private val d = VehicleMotionDetector()

    private fun run(seconds: Int, from: Long = t0, snap: (Long) -> SessionSnapshot): VehicleMotion {
        var r = VehicleMotion.UNKNOWN
        for (i in 0..seconds) { val n = from + i * 1000L; r = d.observe(snap(n), n) }
        return r
    }

    @Test fun stoppedNeedsAnUninterruptedStandstill() {
        assertEquals(VehicleMotion.UNKNOWN, run(2) { speedSnapshot(it, ecuKmh = 0.0) })
        assertEquals(VehicleMotion.STOPPED, run(1, t0 + 3000) { speedSnapshot(it, ecuKmh = 0.0) })
        assertEquals(VehicleMotion.MOVING, run(0, t0 + 5000) { speedSnapshot(it, ecuKmh = 4.0) })
        assertEquals(VehicleMotion.UNKNOWN, run(1, t0 + 6000) { speedSnapshot(it, ecuKmh = 0.0) })
    }

    @Test fun aGapInObservationOrAnotherRunStartsOver() {
        run(5) { speedSnapshot(it, ecuKmh = 0.0) }
        assertEquals(VehicleMotion.UNKNOWN, run(0, t0 + 60_000) { speedSnapshot(it, ecuKmh = 0.0) })
        run(5, t0 + 61_000) { speedSnapshot(it, ecuKmh = 0.0) }
        assertEquals(VehicleMotion.UNKNOWN, run(0, t0 + 67_000) { speedSnapshot(it, ecuKmh = 0.0, runId = "run-2") })
    }

    @Test fun oldMissingOrNotRecordingIsUnknown() {
        assertEquals(VehicleMotion.UNKNOWN, run(5) { speedSnapshot(it) })
        assertEquals(VehicleMotion.UNKNOWN, run(9) { speedSnapshot(t0 - 4000, ecuKmh = 0.0) })
        assertEquals(VehicleMotion.UNKNOWN, run(5) { speedSnapshot(it, ecuKmh = 0.0, state = LoggerState.STOPPED) })
        assertEquals(VehicleMotion.UNKNOWN, run(5) { speedSnapshot(it + 60_000, ecuKmh = 0.0) })
    }

    @Test fun gnssAloneNeedsAGoodAccuracy() {
        assertEquals(VehicleMotion.STOPPED, run(5) { speedSnapshot(it, gnssMs = 0.1, gnssAccuracy = 0.3) })
        assertEquals(VehicleMotion.UNKNOWN, run(5) { speedSnapshot(it, gnssMs = 0.1) })
        assertEquals(VehicleMotion.UNKNOWN, run(5) { speedSnapshot(it, gnssMs = 0.1, gnssAccuracy = 4.0) })
        assertEquals(VehicleMotion.MOVING, run(5) { speedSnapshot(it, gnssMs = 3.0, gnssAccuracy = 0.5) })
    }

    @Test fun anyMovementWinsAndSyntheticNeverProvesARealStandstill() {
        assertEquals(VehicleMotion.MOVING, run(5) { speedSnapshot(it, ecuKmh = 0.0, gnssMs = 10.0, gnssAccuracy = 0.5) })
        assertEquals(VehicleMotion.UNKNOWN, run(5) {
            speedSnapshot(it, ecuKmh = 0.0, gnssAccuracy = 0.5, gnssProvenance = Provenance.MEASURED)
        })
        assertEquals(VehicleMotion.STOPPED, run(5) { speedSnapshot(it, ecuKmh = 0.0, provenance = Provenance.MEASURED) })
    }
}
