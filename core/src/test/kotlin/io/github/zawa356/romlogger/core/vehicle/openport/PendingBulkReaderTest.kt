package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A pipe whose packets arrive at given times. Data reaches the host only through a queued request. */
private class TimedPipe(private val clock: ManualClock) : PendingBulkPipe {
    val packets = ArrayDeque<Pair<Long, ByteArray>>()
    var queued = false
    var queueCalls = 0
    var queueFails = false
    /** A wait that returns early without a result, as Android's requestWait may. */
    var spuriousWakeups = 0

    override fun queue(): Boolean {
        check(!queued) { "a second request while one is pending" }
        queueCalls++
        if (queueFails) return false
        queued = true
        return true
    }

    override fun await(timeoutMs: Int): ByteArray? {
        check(queued)
        if (spuriousWakeups > 0) { spuriousWakeups--; return null }
        val end = clock.now + timeoutMs
        val next = packets.firstOrNull()
        if (next == null || next.first > end) { clock.now = end; return null }
        clock.now = maxOf(clock.now, next.first)
        queued = false
        return packets.removeFirst().second
    }

    override fun close() { queued = false }
}

class PendingBulkReaderTest {
    /** Answers that end exactly with, just before and just after a read slice (50 ms), over the whole receive path. */
    @Test
    fun noContinuousAnswerIsLost() {
        for (every in listOf(27L, 49L, 50L, 51L, 100L)) {
            val clock = ManualClock()
            val device = FakeOpenPortDevice(clock).apply { batteryMillivolts = 130; answerEveryMs = every; dataRecordChunk = 5 }
            val pipe = object : PendingBulkPipe {
                override fun queue() = true
                override fun await(timeoutMs: Int): ByteArray? {
                    val b = ByteArray(64)
                    val n = device.bulkIn(b, timeoutMs)
                    return if (n > 0) b.copyOf(n) else null
                }
                override fun close() {}
            }
            val pending = PendingBulkReader(pipe, clock) { true }
            val io = object : UsbBulkIo by device {
                override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = pending.read(buffer, timeoutMs)
            }
            val ecu = device.ecu!!
            // The ECU counts its answers in the value itself.
            ecu.continuousFilter = { n, frame -> ecu.putMemory(0x10, n + 1 and 0xFF); frame }
            val counter = SsmParameterAddress.contiguous("n", 0x10, 1) { (it[0].toInt() and 0xFF).toDouble() }
            val ssm = SsmReader(OpenPortSession(io, clock).openSsmTransport(), clock)
            assertEquals(0.0, ssm.startContinuous(listOf(counter)).values.single().value)
            val got = List(600) { ssm.nextContinuous().values.singleOrNull()?.value?.toInt() }
            assertEquals(List(600) { it and 0xFF }, got, "one answer every $every ms")
            assertEquals(null, ssm.stopContinuous())
        }
    }

    private val clock = ManualClock(0)
    private val pipe = TimedPipe(clock)
    private var attached = true
    private val reader = PendingBulkReader(pipe, clock) { attached }
    private val buf = ByteArray(64)

    @Test
    fun aTimeoutLeavesTheRequestPendingAndTheNextReadGetsTheData() {
        pipe.packets += 51L to byteArrayOf(1, 2, 3)
        assertEquals(0, reader.read(buf, 50))
        assertTrue(pipe.queued, "a timeout must not withdraw the request")
        assertEquals(3, reader.read(buf, 50))
        assertEquals(listOf<Byte>(1, 2, 3), buf.take(3))
        assertEquals(1, pipe.queueCalls)
        assertEquals(51, clock.now)
    }

    @Test
    fun aGoneDeviceIsADisconnectAndATimeoutIsNot() {
        repeat(10) { assertEquals(0, reader.read(buf, 50)) }
        attached = false
        assertEquals(-1, reader.read(buf, 50))
    }

    @Test
    fun repeatedImmediateFailuresAreADisconnectButASingleOneIsNot() {
        pipe.spuriousWakeups = 1
        assertEquals(0, reader.read(buf, 50))
        pipe.packets += 10L to byteArrayOf(9)
        assertEquals(1, reader.read(buf, 50))
        pipe.queueFails = true
        assertEquals(listOf(0, 0, -1), List(3) { reader.read(buf, 50) })
    }

    @Test
    fun repeatedCompletionsWithoutDataAreADisconnect() {
        repeat(3) { pipe.packets += 0L to ByteArray(0) }
        assertEquals(listOf(0, 0, -1), List(3) { reader.read(buf, 50) })
    }

    /** Sends the replies of a synthetic adapter through [TimedPipe], each packet [delayMs] after the write. */
    private inner class TimedAdapter(private val delayMs: () -> Long) : UsbBulkIo {
        val dev = FakeOpenPortDevice(null, FakeVehicleTransport().also { TestParams.fill(it) })
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
            val n = dev.bulkOut(bytes, timeoutMs)
            var at = clock.now + delayMs()
            while (true) {
                val b = ByteArray(16)
                val got = dev.bulkIn(b, 1)
                if (got <= 0) return n
                pipe.packets += at to b.copyOf(got)
                at += 1
            }
        }
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = reader.read(buffer, timeoutMs)
        override fun close() = pipe.close()
    }

    @Test
    fun repliesAroundTheReadSliceAreNeverLost() {
        var i = 0
        val io = TimedAdapter { 44L + i++ % 12 } // 44..55 ms: before, at and after the 50 ms slice
        val s = OpenPortSession(io, clock)
        val r = SsmReader(s.openSsmTransport(), clock)
        assertIs<SsmOutcome.Ok<*>>(r.init())
        val plan = r.plan(listOf(TestParams.rpm))
        repeat(200) { n ->
            val result = r.poll(plan)
            assertTrue(result.errors.isEmpty(), "poll $n: ${result.errors}")
        }
    }
}
