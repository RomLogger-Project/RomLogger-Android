package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun obdKey(pid: Int) =
    ParameterKey("obd.01.%02X".format(pid), VehicleProtocol.OBD2_ISO15765, DataOrigin.STANDARD_OBD, "pid%02X".format(pid), "")

internal fun ssmKey(id: String) =
    ParameterKey("ssm.$id", VehicleProtocol.SSM2_KLINE, DataOrigin.SYNTHETIC_FIXTURE, id, "")

internal fun value(key: ParameterKey, v: Double, t: Long = 0) = MeasurementSample(key, Reading.Value(v, emptyList()), t, true)

internal fun miss(key: ParameterKey, reason: MissingReason, evidence: SupportEvidence = SupportEvidence.NO_EVIDENCE, t: Long = 0) =
    MeasurementSample(key, Reading.Missing(reason, "", evidence), t, true)

internal fun List<MeasurementSample>.reasonOf(key: ParameterKey): MissingReason? = single { it.key == key }.missingReasonOrNull

internal fun List<MeasurementSample>.of(key: ParameterKey): MeasurementSample = single { it.key == key }

/**
 * The invariant of every fault test: a sample is either the true current value or missing
 * with a reason. Truth values are all non-zero, so a 0-filled or reused value fails here.
 */
internal fun assertNoFabrication(samples: List<MeasurementSample>, truth: Map<ParameterKey, Double>) {
    for (s in samples) {
        val v = s.valueOrNull
        if (v != null) {
            val expected = assertNotNull(truth[s.key], "${s.key.id}: a value was reported for a parameter with no true value")
            assertEquals(expected, v, 0.01, "${s.key.id}: reported value is not the current true value")
            assertNull(s.missingReasonOrNull)
        } else {
            assertNotNull(s.missingReasonOrNull, "${s.key.id}: neither value nor reason")
        }
    }
    assertTrue(truth.values.none { it == 0.0 }, "fixture truths must be non-zero")
}
