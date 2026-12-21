package io.github.zawa356.romlogger.j2534.can

import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Status
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CanFrameTest {
    @Test
    fun idRanges() {
        CanFrame.std(0x7FF)
        CanFrame.ext(0x1FFFFFFF)
        assertFailsWith<IllegalArgumentException> { CanFrame.std(0x800) }
        assertFailsWith<IllegalArgumentException> { CanFrame.ext(0x20000000) }
        assertFailsWith<IllegalArgumentException> { CanFrame(0x100, false, ByteArray(9)) }
    }

    @Test
    fun j2534DataIsBigEndianIdPlusPayload() {
        val d = J2534CanData.build(0x18DAF110, bytesOf(0x02, 0x01, 0x00))
        assertContentEquals(bytesOf(0x18, 0xDA, 0xF1, 0x10, 0x02, 0x01, 0x00), d)
        assertEquals(0x18DAF110, J2534CanData.readId(d))
        assertContentEquals(bytesOf(0x02, 0x01, 0x00), J2534CanData.payload(d))
        assertEquals(0x7E8, J2534CanData.readId(J2534CanData.build(0x7E8)))
    }

    @Test
    fun shortDataAndIdMismatchAreInvalidMsg() {
        val e = assertFailsWith<J2534Exception> { J2534CanData.readId(bytesOf(0, 0, 7)) }
        assertEquals(J2534Status.ERR_INVALID_MSG, e.status)
        assertEquals(J2534Status.ERR_INVALID_MSG, assertFailsWith<J2534Exception> { J2534CanData.checkId(0x800, false) }.status)
        J2534CanData.checkId(0x800, true)
    }

    @Test
    fun equalityAndToString() {
        assertEquals(CanFrame.std(0x7E8, 1, 2), CanFrame.std(0x7E8, 1, 2))
        assertEquals("7E8 [2] 01 02", CanFrame.std(0x7E8, 1, 2).toString())
        assertEquals("18DAF110 [1] FF", CanFrame.ext(0x18DAF110, 0xFF).toString())
    }
}
