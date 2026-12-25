package io.github.zawa356.romlogger.j2534.vehicle

import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2MeasurementSource
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.Obd2Value
import io.github.zawa356.romlogger.j2534.obd.obd2ResultToReading
import io.github.zawa356.romlogger.j2534.vehicle.synthetic.SyntheticVehicle
import io.github.zawa356.romlogger.j2534.vehicle.synthetic.SyntheticVehicles
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One fictional vehicle on its own virtual bus, read through the read-only OBD stack. */
internal class SyntheticRig(val vehicle: SyntheticVehicle, timeoutMs: Int = 150) : AutoCloseable {
    val bus = VirtualCanBus()
    val ecu = vehicle.attach(bus)
    private val backend = VirtualCanBackend(bus).also { it.open() }
    private val channel = backend.connect(
        J2534Protocol.ISO15765, if (vehicle.canIds.extended) J2534ConnectFlags.CAN_29BIT_ID else 0, 500_000,
    ).also { assertEquals(J2534Status.STATUS_NOERROR, BackendChannelObd2Transport.installFilter(it, ids = vehicle.canIds)) }
    val transport = BackendChannelObd2Transport(channel, vehicle.canIds)
    val client = Obd2Client(transport, responseTimeoutMs = timeoutMs)
    val source = Obd2MeasurementSource(client, synthetic = true)

    fun read(pid: Int, nowMs: Long = 1_000L): MeasurementSample = source.poll(listOf(source.keyOf(pid)), nowMs).single()

    /** Mode 01 requests for non-bitmap [pid] the ECU has seen. */
    fun requestsFor(pid: Int): Int = ecu.requests.count { it.size == 2 && it[0] == 0x01.toByte() && (it[1].toInt() and 0xFF) == pid }

    override fun close() {
        backend.close()
        ecu.close()
    }
}

class SyntheticVehiclesTest {
    private val rigs = mutableListOf<SyntheticRig>()

    private fun rig(v: SyntheticVehicle) = SyntheticRig(v).also { rigs += it }

    @After
    fun tearDown() = rigs.forEach { it.close() }

    private fun missing(s: MeasurementSample): Reading.Missing {
        assertNull(s.valueOrNull, "a missing value is never a number")
        return assertIs<Reading.Missing>(s.reading)
    }

    @Test
    fun bitmapChainStopsEarlyOrContinuesTo0x60() {
        // Hybrid-like: nothing above 0x1F, so only bitmap 0x00 is requested.
        val hybrid = rig(SyntheticVehicles.HYBRID_LIKE)
        assertEquals(setOf(0x04, 0x05, 0x0C, 0x0D, 0x0F, 0x11, 0x1F), assertIs<Obd2Result.Ok<Set<Int>>>(hybrid.source.refreshSupport()).value)
        assertEquals(listOf(0x00), hybrid.ecu.requests.map { it[1].toInt() and 0xFF })

        // Small petrol: continues to 0x40 and stops there.
        val na = rig(SyntheticVehicles.SMALL_PETROL_NA)
        val naSet = assertIs<Obd2Result.Ok<Set<Int>>>(na.source.refreshSupport()).value
        assertTrue(0x20 in naSet && 0x40 in naSet && 0x42 in naSet && 0x60 !in naSet, "$naSet")
        assertEquals(listOf(0x00, 0x20, 0x40), na.ecu.requests.map { it[1].toInt() and 0xFF })

        // Turbo: a PID above 0x60 exists, so the walk goes on to bitmap 0x60.
        val turbo = rig(SyntheticVehicles.TURBO_PETROL)
        val turboSet = assertIs<Obd2Result.Ok<Set<Int>>>(turbo.source.refreshSupport()).value
        assertTrue(0x60 in turboSet && 0x61 in turboSet && 0x80 !in turboSet, "$turboSet")
        assertEquals(listOf(0x00, 0x20, 0x40, 0x60), turbo.ecu.requests.map { it[1].toInt() and 0xFF })
    }

    @Test
    fun samePidIsNormalSilentUnsupportedOrUndecodableDependingOnTheVehicle() {
        val pid = 0x11

        val na = rig(SyntheticVehicles.SMALL_PETROL_NA).also { it.source.refreshSupport() }
        val ok = na.read(pid, nowMs = 42L)
        assertEquals(38 * 100.0 / 255.0, ok.valueOrNull!!, 1e-9)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, ok.reading.evidence)
        assertEquals(listOf(0x26.toByte()), (ok.reading as Reading.Value).raw)
        assertEquals(ParameterKey("obd.01.11", VehicleProtocol.OBD2_ISO15765, DataOrigin.STANDARD_OBD, "Throttle position", "%"), ok.key)
        assertTrue(ok.synthetic && ok.capturedAtMs == 42L)

        // Announced in the bitmap, never answered: a timeout, still "declared supported" — not "unsupported".
        val turbo = rig(SyntheticVehicles.TURBO_PETROL).also { it.source.refreshSupport() }
        val silent = missing(turbo.read(pid))
        assertEquals(MissingReason.TIMEOUT, silent.reason)
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, silent.evidence)
        assertEquals(1, turbo.requestsFor(pid))

        // Bit clear: declared unsupported by the ECU, and the request is not even sent.
        val diesel = rig(SyntheticVehicles.DIESEL_LIKE).also { it.source.refreshSupport() }
        val unsupported = missing(diesel.read(pid))
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, unsupported.reason)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, unsupported.evidence)
        assertEquals(0, diesel.requestsFor(pid))

        // Answered without its data byte: a decode failure, not 0 %.
        val hybrid = rig(SyntheticVehicles.HYBRID_LIKE).also { it.source.refreshSupport() }
        val short = missing(hybrid.read(pid))
        assertEquals(MissingReason.DECODE_FAILED, short.reason)
        assertEquals(1, hybrid.requestsFor(pid))
    }

    @Test
    fun withoutBitmapSilenceIsOnlyATimeout() {
        val diesel = rig(SyntheticVehicles.DIESEL_LIKE)
        assertTrue(diesel.source.catalog().values.all { it == SupportEvidence.NO_EVIDENCE })
        val m = missing(diesel.read(0x11))
        assertEquals(MissingReason.TIMEOUT, m.reason)
        assertEquals(SupportEvidence.NO_EVIDENCE, m.evidence)

        diesel.source.refreshSupport()
        val catalog = diesel.source.catalog().mapKeys { it.key.id }
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, catalog["obd.01.11"])
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, catalog["obd.01.5E"])
        assertEquals(io.github.zawa356.romlogger.j2534.obd.Obd2Pids.ALL.size, catalog.size)
    }

    @Test
    fun negativeResponsesKeepTheirMeaning() {
        // NRC 0x22 conditionsNotCorrect: the ECU has the PID but will not answer now.
        val turbo = rig(SyntheticVehicles.TURBO_PETROL).also { it.source.refreshSupport() }
        val busy = missing(turbo.read(0x5C))
        assertEquals(MissingReason.NEGATIVE_RESPONSE, busy.reason)
        assertTrue(busy.detail.contains("0x22"), busy.detail)
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, busy.evidence)

        // NRC 0x31 requestOutOfRange: the ECU itself says it does not have it, whatever its bitmap claimed.
        val diesel = rig(SyntheticVehicles.DIESEL_LIKE).also { it.source.refreshSupport() }
        val refused = missing(diesel.read(0x2F))
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, refused.reason)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, refused.evidence)
        // Other PIDs of the same ECU still read.
        assertEquals(7.0, diesel.read(0x5E).valueOrNull!!, 1e-9)
        assertEquals("L/h", diesel.read(0x5E).key.unit)
    }

    @Test
    fun typicalDifferencesBetweenTheFictionalVehicles() {
        val na = rig(SyntheticVehicles.SMALL_PETROL_NA).also { it.source.refreshSupport() }
        assertEquals(35.0, na.read(0x0B).valueOrNull) // MAP based
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, na.read(0x10).missingReasonOrNull) // no MAF

        val hybrid = rig(SyntheticVehicles.HYBRID_LIKE).also { it.source.refreshSupport() }
        val rpm = hybrid.read(0x0C)
        assertEquals(0.0, rpm.valueOrNull, "0 rpm is an answered value, not a missing one")
        assertIs<Reading.Value>(rpm.reading)
        assertEquals(40.0, hybrid.read(0x0D).valueOrNull)
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, hybrid.read(0x42).missingReasonOrNull)
    }

    @Test
    fun twentyNineBitEcuReadsLikeAnElevenBitOne() {
        val turbo = rig(SyntheticVehicles.TURBO_PETROL).also { it.source.refreshSupport() }
        assertEquals(3500.0, turbo.read(0x0C).valueOrNull)
        assertEquals(80.0, turbo.read(0x10).valueOrNull)
        assertEquals(0.875, turbo.read(0x44).valueOrNull!!, 1e-12)
        val frames = turbo.bus.traceFrames()
        assertTrue(frames.isNotEmpty() && frames.all { it.extended }, "only 29-bit frames on this bus")
        assertEquals(setOf(0x18DA10F1, 0x18DAF110), frames.map { it.id }.toSet())

        val na = rig(SyntheticVehicles.SMALL_PETROL_NA)
        assertEquals(750.0, na.read(0x0C).valueOrNull)
        assertEquals(setOf(0x7E0, 0x7E8), na.bus.traceFrames().map { it.id }.toSet())
    }

    @Test
    fun keysOutsideTheCatalogueAreNotRequested() {
        val turbo = rig(SyntheticVehicles.TURBO_PETROL).also { it.source.refreshSupport() }
        val before = turbo.ecu.requests.size
        // The ECU announces 0x61, but this client has no decoder: no value is made up.
        val noDecoder = missing(turbo.read(0x61))
        assertEquals(MissingReason.NOT_DEFINED, noDecoder.reason)
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, noDecoder.evidence)
        val foreign = ParameterKey("ssm.rpm", VehicleProtocol.SSM2_KLINE, DataOrigin.MANUFACTURER_SPECIFIC, "Engine speed", "rpm")
        val vendorLookalike = ParameterKey("obd.01.0C", VehicleProtocol.OBD2_ISO15765, DataOrigin.MANUFACTURER_SPECIFIC, "x", "rpm")
        val samples = turbo.source.poll(listOf(foreign, vendorLookalike), 5L)
        assertEquals(listOf(MissingReason.NOT_DEFINED, MissingReason.NOT_DEFINED), samples.map { it.missingReasonOrNull })
        assertEquals(before, turbo.ecu.requests.size)
    }

    @Test
    fun pollReturnsOneSamplePerKeyInOrderAndLinkLossIsNotAValue() {
        val na = rig(SyntheticVehicles.SMALL_PETROL_NA).also { it.source.refreshSupport() }
        val keys = listOf(0x0D, 0x10, 0x05, 0x0D).map { na.source.keyOf(it) }
        val samples = na.source.poll(keys, 7L)
        assertEquals(keys, samples.map { it.key })
        assertEquals(listOf(0.0, null, 85.0, 0.0), samples.map { it.valueOrNull })

        na.bus.disconnect()
        val down = missing(na.read(0x05))
        assertEquals(MissingReason.LINK_DOWN, down.reason)
    }

    @Test
    fun mode09ReturnsOnlyTheSyntheticIdentifier() {
        val charset = Regex("[A-HJ-NPR-Z0-9]{17}")
        for (v in SyntheticVehicles.ALL) {
            assertTrue(v.profile.vin.startsWith("SYNTH") && charset.matches(v.profile.vin), v.name)
            assertTrue(v.name.startsWith("Fictional ") && v.name.endsWith("(synthetic)"), v.name)
            val r = rig(v)
            assertEquals(v.profile.vin, assertIs<Obd2Result.Ok<String>>(r.client.readVin()).value, v.name)
        }
        assertEquals(SyntheticVehicles.ALL.size, SyntheticVehicles.ALL.map { it.profile.vin }.toSet().size)
    }

    @Test
    fun forbiddenServicesStayRefusedOnEveryVehicle() {
        val policy = Obd2ReadOnlyPolicy()
        for (v in SyntheticVehicles.ALL) {
            val r = rig(v)
            for (request in listOf(byteArrayOf(0x04), byteArrayOf(0x02, 0x0C, 0x00), byteArrayOf(0x08, 0x01), byteArrayOf(0x11, 0x01), byteArrayOf(0x14, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), byteArrayOf(0x22, 0xF1.toByte(), 0x90.toByte()), byteArrayOf(0x03))) {
                assertNotNull(policy.checkPayload(request))
                for (functional in listOf(false, true)) {
                    val e = assertIs<Obd2TransportException>(runCatching { r.transport.send(request, functional) }.exceptionOrNull())
                    assertEquals(J2534Status.ERR_INVALID_MSG, e.status)
                }
            }
            assertIs<Obd2Result.Refused>(r.client.readStoredDtcs())
            Thread.sleep(30)
            assertTrue(r.ecu.requests.isEmpty() && r.bus.traceFrames().isEmpty(), "${v.name}: nothing reached the bus")
        }
    }

    @Test
    fun resultMappingCoversEveryCase() {
        fun map(r: Obd2Result<Obd2Value>, declared: SupportEvidence = SupportEvidence.NO_EVIDENCE) =
            assertIs<Reading.Missing>(obd2ResultToReading(r, declared))

        assertEquals(MissingReason.REFUSED_BY_POLICY, map(Obd2Result.Refused("policy")).reason)
        assertEquals(MissingReason.LINK_DOWN, map(Obd2Result.TransportError(J2534Status.ERR_DEVICE_NOT_CONNECTED, "gone")).reason)
        assertEquals(MissingReason.DECODE_FAILED, map(Obd2Result.DecodeError("short", ByteArray(0))).reason)
        val timeout = map(Obd2Result.NoResponse(100))
        assertEquals(MissingReason.TIMEOUT to SupportEvidence.NO_EVIDENCE, timeout.reason to timeout.evidence)
        for (nrc in listOf(0x11, 0x12, 0x31)) {
            val m = map(Obd2Result.Negative(0x01, nrc), SupportEvidence.ECU_DECLARED_SUPPORTED)
            assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU to SupportEvidence.ECU_DECLARED_UNSUPPORTED, m.reason to m.evidence)
        }
        for (nrc in listOf(0x10, 0x21, 0x22)) assertEquals(MissingReason.NEGATIVE_RESPONSE, map(Obd2Result.Negative(0x01, nrc)).reason)
        // "Unsupported" without a bitmap statement is a client-side gap, not an ECU statement.
        assertEquals(MissingReason.NOT_DEFINED, map(Obd2Result.Unsupported("no decoder")).reason)
        val v = assertIs<Reading.Value>(obd2ResultToReading(Obd2Result.Ok(Obd2Value(0x0D, "Vehicle speed", 0.0, "km/h", byteArrayOf(0))), SupportEvidence.NO_EVIDENCE))
        assertEquals(0.0 to listOf<Byte>(0), v.value to v.raw)
    }
}
