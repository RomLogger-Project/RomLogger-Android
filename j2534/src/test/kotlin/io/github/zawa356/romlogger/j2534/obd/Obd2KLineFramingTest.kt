package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.obd.Obd2KLineFraming.Format
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

class Obd2KLineFramingTest {
    @Test
    fun iso9141Request() {
        val r = Obd2KLineFraming.request(Format.ISO9141_2, b(0x01, 0x0C))
        assertContentEquals(b(0x68, 0x6A, 0xF1, 0x01, 0x0C), r)
        assertContentEquals(b(0x68, 0x6A, 0xF1, 0x01, 0x0C, 0xD0), Obd2KLineFraming.withChecksum(r))
    }

    @Test
    fun iso14230Request() {
        val r = Obd2KLineFraming.request(Format.ISO14230_4, b(0x01, 0x0C))
        assertContentEquals(b(0xC2, 0x33, 0xF1, 0x01, 0x0C), r)
        assertEquals(0xF3, Obd2KLineFraming.checksum(r))
        assertFailsWith<IllegalArgumentException> { Obd2KLineFraming.request(Format.ISO14230_4, ByteArray(8)) }
    }

    @Test
    fun parseResponses() {
        val r9141 = assertNotNull(Obd2KLineFraming.parse(Format.ISO9141_2, Obd2KLineFraming.withChecksum(b(0x48, 0x6B, 0x10, 0x41, 0x0D, 0x3C)), true))
        assertEquals(0x10, r9141.source)
        assertContentEquals(b(0x41, 0x0D, 0x3C), r9141.payload)
        val kwp = assertNotNull(Obd2KLineFraming.parse(Format.ISO14230_4, Obd2KLineFraming.withChecksum(b(0x84, 0xF1, 0x11, 0x41, 0x0C, 0x1A, 0xF8)), true))
        assertEquals(false, kwp.functional)
        assertEquals(0x11, kwp.source)
        assertContentEquals(b(0x41, 0x0C, 0x1A, 0xF8), kwp.payload)
        val longForm = assertNotNull(Obd2KLineFraming.parse(Format.ISO14230_4, b(0x80, 0xF1, 0x11, 0x02, 0x41, 0x0D), false))
        assertContentEquals(b(0x41, 0x0D), longForm.payload)
    }

    @Test
    fun rejectsBadFrames() {
        assertNull(Obd2KLineFraming.parse(Format.ISO9141_2, b(0x48, 0x6B, 0x10, 0x41, 0x0D, 0x3C, 0x00), true), "bad checksum")
        assertNull(Obd2KLineFraming.parse(Format.ISO14230_4, b(0x85, 0xF1, 0x11, 0x41, 0x0C), false), "length mismatch")
        assertNull(Obd2KLineFraming.parse(Format.ISO14230_4, b(0x02, 0x41, 0x0C, 0x00), false), "no-address format")
        assertNull(Obd2KLineFraming.parse(Format.ISO9141_2, b(0x80, 0x10, 0xF0, 0x01), false), "SSM2 header is not ISO 9141-2 OBD")
        assertNull(Obd2KLineFraming.parse(Format.ISO9141_2, b(0x68, 0x6A), false))
    }

    @Test
    fun policyOnKLine() {
        val p = Obd2ReadOnlyPolicy()
        fun msg(proto: Int, data: ByteArray) = PassThruMsg(proto, 0, 0, 0, data)
        assertNull(p.check(msg(J2534Protocol.ISO9141, Obd2KLineFraming.request(Format.ISO9141_2, b(0x01, 0x0C)))))
        assertNull(p.check(msg(J2534Protocol.ISO14230, Obd2KLineFraming.request(Format.ISO14230_4, b(0x09, 0x02)))))
        assertTrue(p.check(msg(J2534Protocol.ISO14230, Obd2KLineFraming.request(Format.ISO14230_4, b(0x04))))!!.contains("forbidden"))
        assertNotNull(p.check(msg(J2534Protocol.ISO14230, b(0x82, 0x10, 0xF1, 0x01, 0x0C))), "physical header refused")
        assertNotNull(p.check(msg(J2534Protocol.ISO9141, b(0x48, 0x6B, 0x10, 0x41, 0x0C))), "response direction refused")
        assertNotNull(p.check(msg(J2534Protocol.ISO9141, b(0x80, 0x10, 0xF0, 0x05, 0xA8, 0x00, 0x00, 0x00, 0x08))), "SSM2 is not generic OBD")
        assertNotNull(p.check(msg(J2534Protocol.ISO14230, b(0xC2, 0x33, 0xF1, 0x10, 0x81))), "KWP StartDiagnosticSession refused")
    }
}
