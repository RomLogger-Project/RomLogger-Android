package io.github.zawa356.romlogger.j2534.vehicle

import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu
import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.ssm.SsmJ2534Init
import io.github.zawa356.romlogger.j2534.ssm.SsmOverJ2534
import io.github.zawa356.romlogger.j2534.vehicle.synthetic.SyntheticVehicles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One logger loop over two virtual vehicles: SSM2 on a virtual K-Line and generic OBD-II on
 * a virtual CAN bus yield the same sample shape, each keeping its own origin and evidence.
 */
class CombinedLoggerTest {
    private val rpm = SsmMeasurementParameter(
        SsmParameterAddress.contiguous("rpm", 0x100, 2) { b -> (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0 },
        "Engine speed", "rpm",
    )
    private val coolant = SsmMeasurementParameter(SsmParameterAddress.contiguous("coolant", 0x102, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 }, "Coolant temperature", "°C")
    private val ghost = SsmMeasurementParameter(SsmParameterAddress.contiguous("ghost", 0x7777, 1) { b -> b[0].toDouble() }, "Unmapped address", "count")

    @Test
    fun ssmAndObdProduceTheSameRecordShape() {
        val clock = VirtualClock()
        val ssm = SsmOverJ2534(PassThruDevice(BackendFactory { VirtualKLineBackend(VirtualSsmEcu(), clock, clock) }, clock), clock)
        val ssmSource = SsmMeasurementSource(ssm, listOf(rpm, coolant, ghost), synthetic = true)
        val rig = SyntheticRig(SyntheticVehicles.DIESEL_LIKE)
        try {
            // Before the SSM session is open nothing is read and nothing is zero.
            assertEquals(listOf(MissingReason.LINK_DOWN), ssmSource.poll(listOf(rpm.key), 1L).map { it.missingReasonOrNull })

            assertEquals(J2534Status.STATUS_NOERROR, ssm.open())
            assertIs<SsmJ2534Init.Ok>(ssm.init())
            rig.source.refreshSupport()

            val sources: List<MeasurementSource> = listOf(ssmSource, rig.source)
            val wanted = mapOf(
                ssmSource to listOf(rpm.key, coolant.key, ghost.key),
                rig.source to listOf(0x0C, 0x05, 0x11).map { rig.source.keyOf(it) },
            )
            val samples = sources.flatMap { it.poll(wanted.getValue(it), nowMs = 5_000L) }.associateBy { it.key.id }

            assertEquals(setOf("ssm.rpm", "ssm.coolant", "ssm.ghost", "obd.01.0C", "obd.01.05", "obd.01.11"), samples.keys)
            assertTrue(samples.values.all { it.synthetic && it.capturedAtMs == 5_000L })

            // Same physical quantity, two protocols, two origins — never merged under one id.
            assertEquals(2000.0, samples.getValue("ssm.rpm").valueOrNull)
            assertEquals(2000.0, samples.getValue("obd.01.0C").valueOrNull)
            assertEquals(VehicleProtocol.SSM2_KLINE to DataOrigin.MANUFACTURER_SPECIFIC, samples.getValue("ssm.rpm").key.let { it.protocol to it.origin })
            assertEquals(VehicleProtocol.OBD2_ISO15765 to DataOrigin.STANDARD_OBD, samples.getValue("obd.01.0C").key.let { it.protocol to it.origin })
            assertEquals(85.0, samples.getValue("ssm.coolant").valueOrNull)
            assertEquals(80.0, samples.getValue("obd.01.05").valueOrNull)

            // Missing values keep different strengths of evidence on the two sides.
            val ssmGhost = samples.getValue("ssm.ghost")
            assertNull(ssmGhost.valueOrNull)
            assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, ssmGhost.missingReasonOrNull) // heuristic: silence for this address only
            assertEquals(SupportEvidence.DEFINITION_ONLY, ssmGhost.reading.evidence)
            val obdThrottle = samples.getValue("obd.01.11")
            assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, obdThrottle.missingReasonOrNull) // the ECU's bitmap said so
            assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, obdThrottle.reading.evidence)

            assertEquals(SupportEvidence.OBSERVED_RESPONSE, ssmSource.catalog().getValue(rpm.key))
            assertEquals(SupportEvidence.DEFINITION_ONLY, ssmSource.catalog().getValue(ghost.key))
            // A key of the other protocol is not this source's business.
            assertEquals(listOf(MissingReason.NOT_DEFINED), ssmSource.poll(listOf(rig.source.keyOf(0x0C)), 6L).map { it.missingReasonOrNull })
        } finally {
            ssm.close()
            rig.close()
        }
    }
}
