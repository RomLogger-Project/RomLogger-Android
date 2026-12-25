package io.github.zawa356.romlogger.j2534.stream

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TcpStreamLinkTest {
    private fun withPair(block: (TcpStreamLink, Socket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            TcpStreamLink.connect("127.0.0.1", server.localPort).use { link ->
                server.accept().use { block(link, it) }
            }
        }
    }

    @Test
    fun exchangesBytesInAnyPieces() = withPair { link, peer ->
        link.write(ascii("ATI\r"))
        assertContentEquals(ascii("ATI\r"), peer.getInputStream().readNBytes(4))
        peer.getOutputStream().write(ascii("ELM327 v1.5\r\r>"))
        assertEquals("ELM327 v1.5\r\r>", link.readExactly(14, chunk = 3))
    }

    @Test
    fun silenceIsZeroAndThePeerClosingIsAnError() = withPair { link, peer ->
        val b = ByteArray(8)
        assertEquals(0, link.read(b, 0))
        assertEquals(0, link.read(b, 20))
        peer.getOutputStream().write(ascii("z"))
        peer.close()
        assertEquals("z", link.readExactly(1))
        assertFailsWith<IOException> { link.read(b, 1_000) }
        assertFailsWith<IOException> { link.write(ascii("x")) }
        assertFailsWith<IOException> { link.read(b, 0) }
    }

    @Test
    fun closeFromAnotherThreadEndsABlockedRead() = withPair { link, _ ->
        val r = inBackground { link.read(ByteArray(8), 60_000) }
        link.close()
        link.close()
        assertEquals("link is closed", assertIoFailure(r).message)
        assertFailsWith<IOException> { link.write(ascii("x")) }
    }

    @Test
    fun refusedConnectionIsAnIoExceptionWithoutTheAddress() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val e = assertFailsWith<IOException> { TcpStreamLink.connect("127.0.0.1", port, 1_000) }
        assertFalse(e.message!!.contains("127."), e.message)
    }
}

class PumpedStreamLinkTest {
    @Test
    fun bufferedBytesThenEndOfStream() {
        val adapter = PipedOutputStream()
        val sent = ByteArrayOutputStream()
        PumpedStreamLink("test", PipedInputStream(adapter), sent) { }.use { link ->
            assertEquals(0, link.read(ByteArray(4), 10))
            link.write(ascii("ATI\r"))
            assertContentEquals(ascii("ATI\r"), sent.toByteArray())
            adapter.write(ascii("ELM327>"))
            adapter.close()
            assertEquals("ELM327>", link.readExactly(7))
            assertFailsWith<IOException> { link.read(ByteArray(4), 3_000) }
            assertFailsWith<IOException> { link.write(ascii("x")) }
        }
    }

    @Test
    fun overflowIsReportedNotSwallowed() {
        val gate = CountDownLatch(1)
        val source = object : InputStream() {
            private var calls = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray): Int = when (calls++) {
                0 -> { "abc".toByteArray().copyInto(b); 3 }
                1 -> { "defgh".toByteArray().copyInto(b); 5 }
                else -> { gate.await(); -1 }
            }
        }
        PumpedStreamLink("test", source, ByteArrayOutputStream(), receiveCapacity = 6) { gate.countDown() }.use { link ->
            // The pump stops on its own; writes start to fail once it has.
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
            while (runCatching { link.write(ascii("x")) }.isSuccess && System.nanoTime() < end) Thread.sleep(1)
            assertEquals("abc", link.readExactly(3), "the bytes before the gap")
            assertTrue(assertFailsWith<IOException> { link.read(ByteArray(8), 0) }.message!!.contains("overflow"))
        }
    }

    @Test
    fun closeEndsBlockedReadAndBlockedWriteAndIsIdempotent() {
        val released = CountDownLatch(1)
        val closes = AtomicInteger()
        val stuckIn = object : InputStream() {
            override fun read(): Int { released.await(); throw IOException("socket closed") }
            override fun read(b: ByteArray): Int = read()
        }
        val stuckOut = object : OutputStream() {
            override fun write(b: Int) { released.await(); throw IOException("socket closed") }
            override fun write(b: ByteArray) = write(0)
        }
        val link = PumpedStreamLink("test", stuckIn, stuckOut) { closes.incrementAndGet(); released.countDown() }
        val r = inBackground { link.read(ByteArray(4), 60_000) }
        val w = inBackground { link.write(ascii("x")) }
        repeat(2) { link.close() }
        assertEquals("link is closed", assertIoFailure(r).message)
        assertEquals("link is closed", assertIoFailure(w).message)
        assertEquals(1, closes.get())
    }
}

class DeadlineTest {
    @Test
    fun aFinishedCallIsNeverAborted() {
        val aborts = AtomicInteger()
        assertEquals(7, Deadline.run(40, "connect", { aborts.incrementAndGet() }) { 7 })
        Thread.sleep(80)
        assertEquals(0, aborts.get())
        assertEquals("own", assertFailsWith<IOException> { Deadline.run(1_000, "connect", {}) { throw IOException("own") } }.message)
    }

    @Test
    fun theDeadlineAbortsABlockedCall() {
        val closed = CountDownLatch(1)
        val e = assertFailsWith<IOException> {
            Deadline.run(30, "connect", { closed.countDown() }) {
                assertTrue(closed.await(WAIT_S, TimeUnit.SECONDS))
                throw IOException("socket closed")
            }
        }
        assertTrue(e.message!!.contains("timed out"), e.message)
    }

    @Test
    fun aCallThatReturnsAfterTheAbortIsStillATimeout() {
        val closed = CountDownLatch(1)
        assertFailsWith<IOException> {
            Deadline.run(30, "connect", { closed.countDown() }) { closed.await(WAIT_S, TimeUnit.SECONDS) }
        }
    }
}
