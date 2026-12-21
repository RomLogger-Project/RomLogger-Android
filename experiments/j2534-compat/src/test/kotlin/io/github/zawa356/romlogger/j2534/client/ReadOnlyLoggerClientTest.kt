package io.github.zawa356.romlogger.j2534.client

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.client.ReadOutcome.Kind
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/**
 * Error paths of [ReadOnlyLoggerClient]. SYNTHETIC: virtual K-Line + virtual SSM ECU, and
 * virtual CAN bus + virtual OBD-II ECU; no adapter, no vehicle.
 */
class ReadOnlyLoggerClientTest {
    private val clock = VirtualClock()
    private val ssmEcu = VirtualSsmEcu()
    private val kBackends = mutableListOf<VirtualKLineBackend>()
    private val kDevice = PassThruDevice(BackendFactory { VirtualKLineBackend(ssmEcu, clock, clock).also { kBackends += it } }, clock)
    private val ssm = ReadOnlyLoggerClient(kDevice)
    private val coolant = SsmIso9141Protocol.readAddressRequest(0x000102)
    private val throttle = SsmIso9141Protocol.readAddressRequest(0x000103)

    @Test fun `SSM timeout gives no value and the session refuses the next request until reopened`() {
        ssmEcu.responseDelayMs = 400 // the answer exists but arrives after the 100 ms budget
        val session = ssm.open(SsmIso9141Protocol())
        val late = session.read(coolant, 100)
        assertEquals(Kind.NO_RESPONSE, late.kind)
        assertNull(late.payload)
        assertFalse(late.isValue)
        // A different item of the same width must not be asked now: the late coolant answer
        // (E8 7D) would be indistinguishable from the throttle answer.
        val next = session.read(throttle, 1_000)
        assertEquals(Kind.DESYNCHRONISED, next.kind)
        assertNull(next.payload)
        assertEquals(1, ssmEcu.requests.size, "the refused request never reached the ECU")
        session.close()
        session.close() // idempotent
        assertContentEquals(intArrayOf(S.STATUS_NOERROR, S.STATUS_NOERROR), session.closeStatuses)
        assertFalse(kDevice.isOpen)

        clock.advance(1_000)
        ssmEcu.responseDelayMs = 20
        ssm.open(SsmIso9141Protocol()).use { fresh ->
            assertContentEquals(bytes(0xE8, 0x33), fresh.read(throttle, 500).payload)
            assertContentEquals(bytes(0xE8, 125), fresh.read(coolant, 500).payload) // a clean session keeps working
        }
        assertEquals(listOf(1, 1), kBackends.map { it.closeCalls })
    }

    @Test fun `SSM link drop is LINK_LOST with the status and last error, and cleanup still releases`() {
        ssmEcu.inject(VirtualSsmEcu.Fault.DISCONNECT)
        val session = ssm.open(SsmIso9141Protocol())
        val r = session.read(coolant, 500)
        assertEquals(Kind.LINK_LOST, r.kind)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, r.status)
        assertTrue(r.detail.contains("ERR_DEVICE_NOT_CONNECTED"), r.detail)
        assertNull(r.payload)
        assertEquals(Kind.DESYNCHRONISED, session.read(coolant, 500).kind)
        session.close()
        assertFalse(kDevice.isOpen)
        assertEquals(1, kBackends[0].closeCalls)
    }

    @Test fun `SSM answer with an unexpected code is not a value`() {
        ssmEcu.inject(VirtualSsmEcu.Fault.UNEXPECTED_CODE)
        ssm.open(SsmIso9141Protocol()).use { s ->
            val r = s.read(coolant, 500)
            assertEquals(Kind.UNEXPECTED_RESPONSE, r.kind)
            assertNull(r.payload)
            assertEquals(Kind.DESYNCHRONISED, s.read(coolant, 500).kind)
        }
    }

    @Test fun `failed set-up throws with status and last error and releases the device for a second open`() {
        val e = assertFailsWith<PassThruCallException> { ssm.open(SsmIso9141Protocol(9600)) }
        assertEquals("PassThruConnect", e.operation)
        assertEquals(S.ERR_INVALID_BAUDRATE, e.status)
        assertTrue(e.lastError.contains("4800"), e.lastError)
        assertFalse(kDevice.isOpen)
        assertEquals(1, kBackends[0].closeCalls)
        // An ISO15765 session on a K-Line-only adapter: protocol not available.
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, assertFailsWith<PassThruCallException> { ssm.open(ObdIso15765Protocol()) }.status)
        assertFalse(kDevice.isOpen)
        assertTrue(ssm.readOnce(SsmIso9141Protocol(), coolant, 500).isValue)
        assertFalse(kDevice.isOpen)
        assertEquals(listOf(1, 1, 1), kBackends.map { it.closeCalls })
    }

    @Test fun `OBD pending then value, negative response, and silent PID`() {
        val bus = VirtualCanBus()
        val ecu = VirtualObd2Ecu(bus)
        try {
            val device = PassThruDevice(BackendFactory { VirtualCanBackend(bus) }, SystemClock)
            val obd = ReadOnlyLoggerClient(device)
            ecu.responsePendingCount = 1
            obd.open(ObdIso15765Protocol()).use { s ->
                assertContentEquals(bytes(0x41, 0x0D, 0x3C), s.read(bytes(0x01, 0x0D), 1_000).payload)
                ecu.responsePendingCount = 0
                // Multi-frame answer (synthetic VIN): START_OF_MESSAGE indication is skipped.
                val vin = s.read(bytes(0x09, 0x02), 1_000)
                assertEquals(Kind.VALUE, vin.kind, vin.toString())
                assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, String(vin.payload!!.copyOfRange(3, 20), Charsets.US_ASCII))
                ecu.negativeOverrides = mapOf((0x01 to 0x0C) to 0x31)
                val neg = s.read(bytes(0x01, 0x0C), 1_000)
                assertEquals(Kind.NEGATIVE_RESPONSE, neg.kind)
                assertNull(neg.payload)
                assertTrue(neg.detail.contains("0x31"), neg.detail)
                // PID the synthetic ECU does not have: silence → no value (not "unsupported", not 0).
                val silent = s.read(bytes(0x01, 0x5C), 300)
                assertEquals(Kind.NO_RESPONSE, silent.kind)
                assertNull(silent.payload)
                assertEquals(Kind.DESYNCHRONISED, s.read(bytes(0x01, 0x0D), 300).kind)
            }
            assertFalse(device.isOpen)
        } finally {
            ecu.close()
        }
    }
}
