package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
private fun iso(id: Int, vararg p: Int, flags: Int = 0) = PassThruMsg(J2534Protocol.ISO15765, 0, flags, 0, J2534CanData.build(id, b(*p)))
private fun raw(id: Int, vararg p: Int, flags: Int = 0) = PassThruMsg(J2534Protocol.CAN, 0, flags, 0, J2534CanData.build(id, b(*p)))

class Obd2PolicyAndPidsTest {
    private val policy = Obd2ReadOnlyPolicy()

    @Test
    fun allowsMode01And09() {
        assertNull(policy.check(iso(0x7DF, 0x01, 0x00)))
        assertNull(policy.check(iso(0x7E0, 0x01, 0x0C)))
        assertNull(policy.check(iso(0x7E7, 0x01, 0x0C, 0x0D, 0x05, 0x0F, 0x10, 0x11)))
        assertNull(policy.check(iso(0x7E0, 0x09, 0x02)))
        assertNull(policy.check(iso(0x18DB33F1, 0x01, 0x00, flags = J2534TxFlags.CAN_29BIT_ID)))
        assertNull(policy.check(iso(0x18DA10F1, 0x09, 0x02, flags = J2534TxFlags.CAN_29BIT_ID)))
    }

    @Test
    fun refusesWritesAndOtherServices() {
        val clear = assertNotNull(policy.check(iso(0x7DF, 0x04)))
        assertTrue(clear.contains("forbidden"), clear)
        assertNotNull(Obd2ReadOnlyPolicy(allowReadDtc = true).check(iso(0x7DF, 0x04)), "0x04 stays forbidden even with DTC reading on")
        for (sid in listOf(0x02, 0x05, 0x06, 0x08, 0x0A, 0x10, 0x11, 0x14, 0x19, 0x22, 0x27, 0x2E, 0x2F, 0x31, 0x34, 0x36, 0x3B, 0x3D, 0x85)) {
            assertNotNull(policy.check(iso(0x7E0, sid, 0x01)), "sid 0x%02X".format(sid))
        }
        assertNotNull(policy.check(iso(0x7E0, 0x03)), "read DTC off by default")
        assertNull(Obd2ReadOnlyPolicy(allowReadDtc = true).check(iso(0x7E0, 0x03)))
        assertNull(Obd2ReadOnlyPolicy(allowReadDtc = true).check(iso(0x7E0, 0x07)))
        assertNotNull(Obd2ReadOnlyPolicy(allowReadDtc = true).check(iso(0x7E0, 0x03, 0x00)))
    }

    @Test
    fun refusesMalformedRequests() {
        assertNotNull(policy.check(iso(0x7E0, 0x01)))
        assertNotNull(policy.check(iso(0x7E0, 0x01, 1, 2, 3, 4, 5, 6, 7)))
        assertNotNull(policy.check(iso(0x7E0, 0x09)))
        assertNotNull(policy.check(iso(0x7E0, 0x09, 0x02, 0x04)))
        assertNotNull(policy.check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0))))
    }

    @Test
    fun refusesNonObdDestinationsAndProtocols() {
        assertNotNull(policy.check(iso(0x7E8, 0x01, 0x0C)), "response id")
        assertNotNull(policy.check(iso(0x123, 0x01, 0x0C)))
        assertNotNull(policy.check(iso(0x7DF, 0x01, 0x0C, flags = J2534TxFlags.CAN_29BIT_ID)), "0x7DF as 29-bit")
        assertNotNull(policy.check(iso(0x18DAF110, 0x01, 0x0C, flags = J2534TxFlags.CAN_29BIT_ID)), "ECU->tester direction")
        assertNotNull(policy.check(iso(0x7E0, 0x01, 0x0C, flags = J2534TxFlags.ISO15765_ADDR_TYPE)))
        assertNotNull(policy.check(PassThruMsg(J2534Protocol.J1850VPW, 0, 0, 0, b(0x68, 0x6A, 0xF1, 0x01, 0x0C))), "J1850 not covered")
    }

    @Test
    fun rawCanFrames() {
        assertNull(policy.check(raw(0x7DF, 0x02, 0x01, 0x0C, 0, 0, 0, 0, 0)))
        assertNotNull(policy.check(raw(0x7DF, 0x01, 0x04, 0, 0, 0, 0, 0, 0)), "clear DTC in a raw SF")
        assertNull(policy.check(raw(0x7E0, 0x30, 0x00, 0x00)), "flow control to physical id")
        assertNotNull(policy.check(raw(0x7DF, 0x30, 0x00, 0x00)), "flow control to functional id")
        assertNotNull(policy.check(raw(0x7E0, 0x10, 0x0A, 0x2E, 1, 2, 3, 4, 5)), "first frame")
        assertNotNull(policy.check(raw(0x7E0, 0x21, 1, 2, 3)), "consecutive frame")
        assertNotNull(policy.check(raw(0x7E0, 0x05, 0x01, 0x0C)), "SF_DL beyond DLC")
    }

    @Test
    fun pidFormulas() {
        val p = Obd2Pids.ALL
        assertEquals(83.0, p.getValue(0x05).decode(b(0x7B)))
        assertEquals(-40.0, p.getValue(0x05).decode(b(0x00)))
        assertEquals(1726.0, p.getValue(0x0C).decode(b(0x1A, 0xF8)))
        assertEquals(16383.75, p.getValue(0x0C).decode(b(0xFF, 0xFF)))
        assertEquals(255.0, p.getValue(0x0D).decode(b(0xFF)))
        assertEquals(30.0, p.getValue(0x0F).decode(b(0x46)))
        assertEquals(655.35, p.getValue(0x10).decode(b(0xFF, 0xFF)))
        assertEquals(100.0, p.getValue(0x11).decode(b(0xFF)))
        assertEquals(14.0, p.getValue(0x42).decode(b(0x36, 0xB0)))
        assertEquals(setOf("°C", "rpm", "km/h", "g/s", "%", "V", "kPa", "°", "s", "km", "ratio", "L/h", "Nm"), p.values.map { it.unit }.toSet())
    }

    @Test
    fun bitmapsRoundTrip() {
        val set = setOf(0x01, 0x05, 0x0C, 0x0D, 0x20)
        val bytes = Obd2Pids.encodeBitmap(0x00, set)
        assertContentEquals(b(0x88, 0x18, 0x00, 0x01), bytes)
        assertEquals(set, Obd2Pids.decodeBitmap(0x00, bytes))
        assertEquals(setOf(0x42), Obd2Pids.decodeBitmap(0x40, Obd2Pids.encodeBitmap(0x40, setOf(0x42, 0x05))))
        assertTrue(Obd2Pids.isBitmapPid(0x40) && !Obd2Pids.isBitmapPid(0x41) && !Obd2Pids.isBitmapPid(0x100))
    }

    @Test
    fun dtcAndNrcFormatting() {
        assertEquals("P0171", Obd2Pids.formatDtc(0x01, 0x71))
        assertEquals("C0300", Obd2Pids.formatDtc(0x43, 0x00))
        assertEquals("B1A2F", Obd2Pids.formatDtc(0x9A, 0x2F))
        assertEquals("U3FFF", Obd2Pids.formatDtc(0xFF, 0xFF))
        assertEquals("requestOutOfRange", Obd2Pids.nrcName(0x31))
        assertEquals("NRC 0x99", Obd2Pids.nrcName(0x99))
    }
}
