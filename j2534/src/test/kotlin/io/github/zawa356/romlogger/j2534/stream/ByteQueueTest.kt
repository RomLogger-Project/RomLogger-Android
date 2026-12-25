package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ByteQueueTest {
    private fun ByteQueue.text(size: Int, timeoutMs: Int = 0): String {
        val b = ByteArray(size)
        return String(b, 0, read(b, timeoutMs), Charsets.US_ASCII)
    }

    @Test
    fun keepsOrderAcrossPartialReadsAndWrapAround() {
        val q = ByteQueue(5)
        assertTrue(q.offer(ascii("abcd")))
        assertEquals("abc", q.text(3))
        assertTrue(q.offer(ascii("efgh")))
        assertEquals("defgh", q.text(10))
        assertEquals("", q.text(10))
    }

    @Test
    fun overflowDeliversTheContiguousPrefixThenFailsForGood() {
        val q = ByteQueue(4)
        assertTrue(q.offer(ascii("abc")))
        assertFalse(q.offer(ascii("de")))
        assertFalse(q.offer(ascii("f")), "nothing may follow a gap")
        assertEquals("abc", q.text(8))
        repeat(2) { assertTrue(assertFailsWith<IOException> { q.text(8) }.message!!.contains("overflow")) }
    }

    @Test
    fun failureComesAfterBufferedBytesAndKeepsTheFirstReason() {
        val q = ByteQueue(8)
        q.offer(ascii("ok"))
        q.fail("first")
        q.fail("second")
        assertEquals("ok", q.text(8))
        assertEquals("first", assertFailsWith<IOException> { q.text(8) }.message)
    }

    @Test
    fun offerFailAndCloseWakeABlockedReader() {
        val q = ByteQueue(8)
        val r = inBackground { q.text(8, 60_000) }
        q.offer(ascii("x"))
        assertEquals("x", r.get(WAIT_S, TimeUnit.SECONDS))

        val q2 = ByteQueue(8)
        val r2 = inBackground { q2.text(8, 60_000) }
        q2.fail("gone")
        assertEquals("gone", assertIoFailure(r2).message)

        val q3 = ByteQueue(8)
        q3.offer(ascii("dropped"))
        q3.close()
        assertFailsWith<IOException> { q3.text(8) }
    }

    @Test
    fun interruptIsReportedAndPreserved() {
        val q = ByteQueue(8)
        Thread.currentThread().interrupt()
        assertFailsWith<InterruptedIOException> { q.text(8, 1_000) }
        assertTrue(Thread.interrupted(), "interrupt flag must survive")
    }

    @Test
    fun concurrentProducerLosesNothing() {
        val q = ByteQueue(1 shl 20)
        val total = 200_000
        val producer = Thread { for (i in 0 until total) q.offer(byteArrayOf(i.toByte())) }
        producer.start()
        val buf = ByteArray(777)
        var seen = 0
        while (seen < total) {
            val n = q.read(buf, 5_000)
            assertTrue(n > 0, "stalled at $seen")
            for (i in 0 until n) if (buf[i] != (seen + i).toByte()) throw AssertionError("gap at ${seen + i}")
            seen += n
        }
        assertEquals(total, seen)
    }
}
