package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeUsbSerial(override val inPacketSize: Int = 64) : UsbSerialPort {
    val controls = mutableListOf<String>()
    val written = mutableListOf<Byte>()
    val incoming = LinkedBlockingQueue<ByteArray>()
    val closes = AtomicInteger()
    var failControlAt = -1
    var shortWrite = false

    @Volatile
    var gone = false

    override fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, timeoutMs: Int): Int {
        controls += "%02x %02x %04x %d %s".format(requestType, request, value, index, data.joinToString("") { "%02x".format(it) }).trim()
        return if (controls.size - 1 == failControlAt) -1 else data.size
    }

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (shortWrite) return -1
        written += bytes.toList()
        return bytes.size
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (gone) return -1
        val p = incoming.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return if (gone) -1 else 0
        check(p.size <= buffer.size) { "caller buffer smaller than the transfer" }
        p.copyInto(buffer)
        return p.size
    }

    override fun close() { closes.incrementAndGet() }
}

class CdcAcmLinkTest {
    @Test
    fun lineSetUpAndPlainBytes() {
        val usb = FakeUsbSerial()
        CdcAcmLink.open(usb, commInterface = 2, baud = 115_200).use { link ->
            assertEquals(listOf("21 20 0000 2 00c20100000008", "21 22 0003 2"), usb.controls)
            link.write(ascii("ATI\r"))
            assertContentEquals(ascii("ATI\r"), usb.written.toByteArray())
            usb.incoming += ascii("ELM327 v1.5\r\r>")
            assertEquals("ELM327 v1.5\r\r>", link.readExactly(14, chunk = 3))
            assertEquals(0, link.read(ByteArray(4), 0))
        }
        assertTrue(usb.closes.get() >= 1)
    }

    @Test
    fun failedSetUpClosesThePort() {
        for (at in 0..1) {
            val usb = FakeUsbSerial().apply { failControlAt = at }
            assertFailsWith<IOException> { CdcAcmLink.open(usb, 0) }
            assertEquals(1, usb.closes.get())
        }
    }

    @Test
    fun unplugAndShortWriteAreErrors() {
        val usb = FakeUsbSerial()
        val link = CdcAcmLink.open(usb, 0)
        val r = inBackground { link.read(ByteArray(4), 60_000) }
        usb.gone = true
        assertIoFailure(r)
        assertFailsWith<IOException> { link.write(ascii("x")) }

        val usb2 = FakeUsbSerial().apply { shortWrite = true }
        val link2 = CdcAcmLink.open(usb2, 0)
        assertFailsWith<IOException> { link2.write(ascii("x")) }
        assertFailsWith<IOException> { link2.read(ByteArray(4), 0) }
    }

    @Test
    fun closeEndsABlockedReadWithinASlice() {
        val link = CdcAcmLink.open(FakeUsbSerial(), 0)
        val r = inBackground { link.read(ByteArray(4), 60_000) }
        link.close()
        assertEquals("link is closed", assertIoFailure(r).message)
    }
}

class FtdiLinkTest {
    @Test
    fun openPortIsNotTakenForASerialCable() {
        assertTrue(FtdiLink.supports(0x0403, 0x6001))
        assertFalse(FtdiLink.supports(0x0403, 0xCC4D))
        assertFalse(FtdiLink.supports(0x1A86, 0x7523))
    }

    @Test
    fun divisorsMatchTheApplicationNote() {
        assertEquals(0x4138, FtdiLink.divisor(9_600)) // 312.5
        assertEquals(0xC04E, FtdiLink.divisor(38_400)) // 78.125
        assertEquals(0x001A, FtdiLink.divisor(115_200)) // 26
        assertEquals(0x0006, FtdiLink.divisor(500_000))
        assertFailsWith<IllegalArgumentException> { FtdiLink.divisor(100) }
    }

    @Test
    fun setUpRequests() {
        val usb = FakeUsbSerial()
        FtdiLink.open(usb, 38_400).close()
        assertEquals(listOf("40 00 0000 0", "40 03 c04e 0", "40 04 0008 0", "40 02 0000 0", "40 01 0101 0", "40 01 0202 0"), usb.controls)
    }

    @Test
    fun statusBytesAreRemovedFromEveryPacket() {
        val usb = FakeUsbSerial(inPacketSize = 8)
        FtdiLink.open(usb).use { link ->
            val status = byteArrayOf(0x01, 0x60)
            usb.incoming += status
            assertEquals(0, link.read(ByteArray(4), 20), "status only is not data")
            usb.incoming += status + ascii("ELM327") + status + ascii(" v1")
            assertEquals("ELM327 v1", link.readExactly(9, chunk = 4))
        }
    }

    @Test
    fun lineErrorsWithDataBreakTheLink() {
        val usb = FakeUsbSerial()
        FtdiLink.open(usb).use { link ->
            usb.incoming += byteArrayOf(0x01, 0x62, 0x41)
            assertTrue(assertFailsWith<IOException> { link.read(ByteArray(4), 1_000) }.message!!.contains("line error"))
            assertFailsWith<IOException> { link.read(ByteArray(4), 0) }
        }
    }
}
