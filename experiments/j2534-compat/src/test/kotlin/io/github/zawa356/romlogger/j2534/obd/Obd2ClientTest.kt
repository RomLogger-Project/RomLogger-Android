package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** End to end on the synthetic stack: Obd2Client → transport → ISO15765 backend → virtual bus → virtual ECU. */
class Obd2ClientTest {
    private val bus = VirtualCanBus()
    private val ecu = VirtualObd2Ecu(bus)
    private val backend = VirtualCanBackend(bus).also { it.open() }
    private val channel: BackendChannel = backend.connect(J2534Protocol.ISO15765, 0, 500_000).also {
        assertEquals(J2534Status.STATUS_NOERROR, BackendChannelObd2Transport.installFilter(it))
    }

    private fun client(policy: Obd2ReadOnlyPolicy = Obd2ReadOnlyPolicy(), functional: Boolean = false, timeoutMs: Int = 300) =
        Obd2Client(BackendChannelObd2Transport(channel, policy = policy), policy, responseTimeoutMs = timeoutMs, functional = functional)

    @After
    fun tearDown() {
        backend.close()
        ecu.close()
    }

    @Test
    fun supportedPidsWalksAllBitmaps() {
        val r = client().supportedPids()
        assertEquals(setOf(0x05, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x20, 0x40, 0x42), assertIs<Obd2Result.Ok<Set<Int>>>(r).value)
    }

    @Test
    fun readsEveryDecodedPidWithUnits() {
        val c = client()
        val expected = mapOf(
            0x05 to (83.0 to "°C"), 0x0C to (1726.0 to "rpm"), 0x0D to (60.0 to "km/h"),
            0x0F to (30.0 to "°C"), 0x10 to (4.0 to "g/s"), 0x11 to (20.0 to "%"), 0x42 to (14.0 to "V"),
        )
        for ((pid, ev) in expected) {
            val v = assertIs<Obd2Result.Ok<Obd2Value>>(c.readPid(pid), "PID 0x%02X".format(pid)).value
            assertEquals(ev.first, v.value, 1e-9)
            assertEquals(ev.second, v.unit)
        }
    }

    @Test
    fun readsSyntheticVinOverMultiFrame() {
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(client().readVin()).value)
    }

    @Test
    fun functionalAddressingWorksForSingleFrameRequests() {
        val c = client(functional = true)
        assertEquals(60.0, assertIs<Obd2Result.Ok<Obd2Value>>(c.readPid(0x0D)).value.value)
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(c.readVin()).value)
    }

    @Test
    fun unsupportedFromBitmapIsNotEvenRequested() {
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01 - 0x11, Obd2VehicleProfile.SYNTHETIC_VIN)
        val c = client()
        assertIs<Obd2Result.Ok<Set<Int>>>(c.supportedPids())
        val before = ecu.requests.size
        assertIs<Obd2Result.Unsupported>(c.readPid(0x11))
        assertEquals(before, ecu.requests.size)
    }

    @Test
    fun unsupportedWithoutBitmapIsNoResponseNeverZero() {
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01 - 0x11, Obd2VehicleProfile.SYNTHETIC_VIN)
        val r = client().readPid(0x11)
        assertIs<Obd2Result.NoResponse>(r)
        assertNull(r.valueOrNull)
    }

    @Test
    fun pidWithoutClientDecoderIsUnsupported() {
        assertIs<Obd2Result.Unsupported>(client().readPid(0x1C)) // 0x1C (OBD standard) has no decoder here
        assertTrue(ecu.requests.isEmpty())
    }

    @Test
    fun negativeResponseIsReportedWithNrc() {
        ecu.negativeOverrides = mapOf((0x01 to 0x0C) to 0x31)
        val r = assertIs<Obd2Result.Negative>(client().readPid(0x0C))
        assertEquals(0x01, r.service)
        assertEquals(0x31, r.nrc)
        assertEquals("requestOutOfRange", r.nrcName)
    }

    @Test
    fun responsePendingIsWaitedFor() {
        ecu.responsePendingCount = 2
        assertEquals(1726.0, assertIs<Obd2Result.Ok<Obd2Value>>(client().readPid(0x0C)).value.value)
    }

    @Test
    fun silentEcuIsNoResponse() {
        ecu.silent = true
        assertIs<Obd2Result.NoResponse>(client(timeoutMs = 100).readPid(0x0C))
        assertIs<Obd2Result.NoResponse>(client(timeoutMs = 100).readVin())
        assertIs<Obd2Result.NoResponse>(client(timeoutMs = 100).supportedPids())
    }

    @Test
    fun truncatedDataIsDecodeError() {
        ecu.truncatedPids = setOf(0x0C)
        val r = assertIs<Obd2Result.DecodeError>(client().readPid(0x0C))
        assertTrue(r.reason.contains("needs 2"), r.reason)
    }

    @Test
    fun badVinIsDecodeError() {
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01, "IOQ34567890123456")
        assertIs<Obd2Result.DecodeError>(client().readVin())
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01, "SHORT")
        assertIs<Obd2Result.DecodeError>(client().readVin())
    }

    @Test
    fun readDtcRefusedByDefaultPolicyAndNeverSent() {
        val r = assertIs<Obd2Result.Refused>(client().readStoredDtcs())
        assertTrue(r.reason.contains("0x03"), r.reason)
        assertTrue(ecu.requests.isEmpty())
    }

    @Test
    fun readDtcWhenEnabled() {
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01, Obd2VehicleProfile.SYNTHETIC_VIN, listOf(0x0171, 0x0300, 0x0420))
        val dtcs = assertIs<Obd2Result.Ok<List<String>>>(client(Obd2ReadOnlyPolicy(allowReadDtc = true)).readStoredDtcs()).value
        assertEquals(listOf("P0171", "P0300", "P0420"), dtcs)
    }

    @Test
    fun transportRefusesForbiddenRequestEvenIfCalledDirectly() {
        val t = BackendChannelObd2Transport(channel)
        val e = runCatching { t.send(byteArrayOf(0x04), functional = true) }.exceptionOrNull()
        assertIs<Obd2TransportException>(e)
        assertEquals(J2534Status.ERR_INVALID_MSG, e.status)
        Thread.sleep(50)
        assertTrue(ecu.requests.isEmpty(), "clear-DTC never reached the bus")
    }

    @Test
    fun disconnectedBusIsTransportError() {
        bus.disconnect()
        val r = assertIs<Obd2Result.TransportError>(client().readPid(0x0C))
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, r.status)
    }

    @Test
    fun ecuAnswersUnsupportedServiceWithNrc11() {
        // Not via the client (policy would refuse); straight on the channel to check the ECU model.
        val t = BackendChannelObd2Transport(channel, policy = { null })
        t.send(byteArrayOf(0x22, 0xF1.toByte(), 0x90.toByte()), functional = false)
        val resp = t.receive(500)
        assertEquals(listOf(0x7F, 0x22, 0x11), resp?.map { it.toInt() and 0xFF })
        t.send(byteArrayOf(0x22, 0xF1.toByte(), 0x90.toByte()), functional = true)
        assertNull(t.receive(150), "functional requests get silence, not NRCs")
    }
}
