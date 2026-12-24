package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val K = J2534Protocol.ISO9141

private fun msg(vararg b: Int) = PassThruMsg(K, data = ByteArray(b.size) { b[it].toByte() })

/**
 * Sprint 2 (J2-C) API-compatibility audit tests, SYNTHETIC (scripted [FakeBackend] only).
 * Each test backs one row of docs/research/j2534-compat/api-compat-s2.md. Tests named
 * "documented difference" pin a behaviour that differs from (or is only one reading of) the
 * J2534-1 04.04 semantics; they are not claims of conformance.
 */
class PassThruDeviceCompatS2Test {
    private val clock = VirtualClock()
    private val backend = FakeBackend(clock)
    private val dev = PassThruDevice(BackendFactory { backend }, clock, PassThruDeviceOptions(rxBufferCapacity = 4))

    private fun open(): Int { val id = IntArray(1); assertEquals(S.STATUS_NOERROR, dev.passThruOpen(null, id)); return id[0] }
    private fun connect(d: Int): Int {
        val ch = IntArray(1); assertEquals(S.STATUS_NOERROR, dev.passThruConnect(d, K, 0, 4800, ch)); return ch[0]
    }
    private fun passAll(ch: Int): Int {
        val f = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.PASS_FILTER, msg(0), msg(0), null, f))
        return f[0]
    }
    private fun read(ch: Int, n: Int, timeout: Int): Pair<Int, Int> {
        val cnt = intArrayOf(n)
        return dev.passThruReadMsgs(ch, arrayOfNulls(n), cnt, timeout) to cnt[0]
    }

    // ---- fixes of this sprint (written failing first) -----------------------------------

    @Test fun `null message slot in a write batch is ERR_NULL_PARAMETER and stops the batch`() {
        val ch = connect(open())
        @Suppress("UNCHECKED_CAST")
        val batch = arrayOf<PassThruMsg?>(msg(1), null, msg(2)) as Array<PassThruMsg> // what a Java caller can pass
        val n = intArrayOf(3)
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruWriteMsgs(ch, batch, n, 100))
        assertEquals(1, n[0])
        assertEquals(1, backend.channels[0].tx.size)
    }

    @Test fun `a transmit policy that throws refuses the message and nothing is sent`() {
        backend.policy = TransmitPolicy { m -> if (m.data[5] == 0.toByte()) null else "unreachable" } // throws on short data
        val ch = connect(open())
        val n = intArrayOf(1)
        assertEquals(S.ERR_INVALID_MSG, dev.passThruWriteMsgs(ch, arrayOf(msg(1, 2)), n, 100))
        assertEquals(0, n[0])
        assertTrue(backend.channels[0].tx.isEmpty())
        assertTrue(dev.passThruGetLastError().contains("transmit policy"), dev.passThruGetLastError())
    }

    // ---- read counts / timeout ----------------------------------------------------------

    @Test fun `documented difference - timeout 0 with fewer messages than requested is ERR_TIMEOUT with the count`() {
        // Public drivers differ here (some return STATUS_NOERROR); a client must use numMsgs.
        val ch = connect(open())
        passAll(ch)
        backend.channels[0].queue(1)
        assertEquals(S.ERR_TIMEOUT to 1, read(ch, 2, 0))
        assertEquals(S.ERR_BUFFER_EMPTY to 0, read(ch, 2, 0))
    }

    @Test fun `receiving continues after an overflow report and CLEAR_RX_BUFFER forgets a pending one`() {
        val ch = connect(open())
        passAll(ch)
        val c = backend.channels[0]
        repeat(6) { c.queue(it) }
        // Capacity 4, but a reader that keeps pace loses nothing.
        assertEquals(S.STATUS_NOERROR to 1, read(ch, 1, 0))
        assertEquals(S.STATUS_NOERROR to 5, read(ch, 5, 0))
        assertEquals(0L, dev.droppedRxMessages) // reading keeps pace: nothing was lost
        // Now overflow through loopback echoes (written without reading).
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null))
        repeat(5) { assertEquals(S.STATUS_NOERROR, dev.passThruWriteMsgs(ch, arrayOf(msg(it)), intArrayOf(1), 10)) }
        assertEquals(1L, dev.droppedRxMessages)
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        c.queue(9)
        assertEquals(S.STATUS_NOERROR to 1, read(ch, 1, 0)) // overflow flag was cleared with the buffer
        // Overflow reported with the surviving messages, then normal operation resumes.
        repeat(5) { dev.passThruWriteMsgs(ch, arrayOf(msg(it)), intArrayOf(1), 10) }
        assertEquals(S.ERR_BUFFER_OVERFLOW to 4, read(ch, 4, 0))
        c.queue(7)
        assertEquals(S.STATUS_NOERROR to 1, read(ch, 1, 0))
    }

    // ---- filters ------------------------------------------------------------------------

    @Test fun `stopping the only pass filter blocks reception again but keeps what was buffered`() {
        val ch = connect(open())
        val f = passAll(ch)
        val c = backend.channels[0]
        dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null)
        dev.passThruWriteMsgs(ch, arrayOf(msg(1)), intArrayOf(1), 10) // echo is buffered while the filter exists
        assertEquals(S.STATUS_NOERROR, dev.passThruStopMsgFilter(ch, f))
        c.queue(2) // arrives with no filter: dropped
        assertEquals(S.ERR_TIMEOUT to 1, read(ch, 2, 0))
    }

    // ---- last error / ids ---------------------------------------------------------------

    @Test fun `last error text survives later successful calls`() {
        val d = open()
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruDisconnect(4242))
        val text = dev.passThruGetLastError()
        assertTrue(text.startsWith("ERR_INVALID_CHANNEL_ID"))
        val ch = connect(d)
        assertEquals(S.STATUS_NOERROR, dev.passThruDisconnect(ch))
        assertEquals(text, dev.passThruGetLastError())
    }

    @Test fun `ids die with close and are not reused by the next open`() {
        val d = open()
        val ch = connect(d)
        val f = passAll(ch)
        assertEquals(S.STATUS_NOERROR, dev.passThruClose(d))
        assertEquals(S.ERR_INVALID_CHANNEL_ID to 0, read(ch, 1, 0))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruWriteMsgs(ch, arrayOf(msg(1)), intArrayOf(1), 10))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruStopMsgFilter(ch, f))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruIoctl(ch, J2534Ioctl.GET_CONFIG, arrayOf(SConfig(J2534Config.DATA_RATE)), null))
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruConnect(d, K, 0, 4800, IntArray(1)))
        val d2 = open()
        val ch2 = connect(d2)
        assertTrue(d2 != d && d2 != ch && ch2 != d && ch2 != ch)
        // A filter id of another channel generation is not valid on the new channel.
        assertEquals(S.ERR_INVALID_FILTER_ID, dev.passThruStopMsgFilter(ch2, f))
        // A channel id is not a device id and vice versa.
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruClose(ch2))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruDisconnect(d2))
    }

    @Test fun `reserved and J2534-2 ioctl ids are ERR_INVALID_IOCTL_ID and touch nothing`() {
        val ch = connect(open())
        for (id in intArrayOf(0x00, 0x06, 0x0F, 0x8000, 0x8001, -1)) {
            assertEquals(S.ERR_INVALID_IOCTL_ID, dev.passThruIoctl(ch, id, null, null), "ioctl 0x%X".format(id))
        }
        val c = backend.channels[0]
        assertTrue(c.tx.isEmpty() && c.applied.isEmpty() && c.clearRxCalls == 0)
    }

    // ---- disconnect while reading -------------------------------------------------------

    @Test fun `documented difference - disconnect from another thread waits for the blocking read to finish`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = object : J2534Backend, TransmitPolicyProvider {
            override val name = "blocking-fake"
            var channelClosed = false
            override fun open() {}
            override fun firmwareVersion() = "blocking-fake"
            override fun readVbattMillivolts(): Int? = null
            override fun supportsProtocol(protocolId: Int) = protocolId == K
            override fun transmitPolicy(protocolId: Int) = TransmitPolicies.DENY_ALL
            override fun connect(protocolId: Int, flags: Int, baudRate: Int) = object : BackendChannel {
                override val protocolId = K
                override fun transmit(msg: PassThruMsg, timeoutMs: Int) { error("not used") }
                override fun receive(timeoutMs: Int): PassThruMsg? {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return null
                }
                override fun close() { channelClosed = true }
            }
            override fun close() {}
        }
        val vclock = VirtualClock()
        val device = PassThruDevice(BackendFactory { blocking }, vclock, PassThruDeviceOptions(receiveSliceMs = 1_000))
        val id = IntArray(1); device.passThruOpen(null, id)
        val chId = IntArray(1); device.passThruConnect(id[0], K, 0, 4800, chId)
        var readStatus = -1
        val reader = thread { readStatus = device.passThruReadMsgs(chId[0], arrayOfNulls(1), intArrayOf(1), 1_000) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        var disconnectStatus = -1
        val closer = thread { disconnectStatus = device.passThruDisconnect(chId[0]) }
        // The closer must be parked on the device monitor while the read is in the backend.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (closer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(Thread.State.BLOCKED, closer.state)
        assertTrue(!blocking.channelClosed, "channel still open while the read is in progress")
        vclock.advance(1_000) // the read's own timeout elapses
        release.countDown()
        reader.join(5_000); closer.join(5_000)
        assertEquals(S.ERR_TIMEOUT, readStatus) // the pending read ends by its timeout, not by an abort status
        assertEquals(S.STATUS_NOERROR, disconnectStatus)
        assertTrue(blocking.channelClosed)
        assertNotEquals(S.STATUS_NOERROR, device.passThruReadMsgs(chId[0], arrayOfNulls(1), intArrayOf(1), 0))
    }
}
