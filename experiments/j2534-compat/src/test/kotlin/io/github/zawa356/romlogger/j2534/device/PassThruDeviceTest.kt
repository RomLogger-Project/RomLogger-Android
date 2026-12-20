package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val K = J2534Protocol.ISO9141

private fun msg(proto: Int, vararg b: Int) = PassThruMsg(proto, data = ByteArray(b.size) { b[it].toByte() })

class PassThruDeviceTest {
    private val clock = VirtualClock()
    private val backend = FakeBackend(clock)
    private var factoryCalls = 0
    private val dev = PassThruDevice(BackendFactory { name ->
        factoryCalls++
        if (name != null && name != "fake") throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "unknown $name")
        backend
    }, clock, PassThruDeviceOptions(rxBufferCapacity = 4))

    private fun open(): Int { val id = IntArray(1); assertEquals(S.STATUS_NOERROR, dev.passThruOpen(null, id)); return id[0] }
    private fun connect(d: Int, proto: Int = K, flags: Int = 0, baud: Int = 4800): Int {
        val ch = IntArray(1); assertEquals(S.STATUS_NOERROR, dev.passThruConnect(d, proto, flags, baud, ch)); return ch[0]
    }
    private fun passAll(ch: Int, proto: Int = K): Int {
        val f = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.PASS_FILTER, msg(proto, 0), msg(proto, 0), null, f))
        return f[0]
    }
    private fun read(ch: Int, n: Int, timeout: Int): Triple<Int, Int, Array<PassThruMsg?>> {
        val arr = arrayOfNulls<PassThruMsg>(n); val cnt = intArrayOf(n)
        val st = dev.passThruReadMsgs(ch, arr, cnt, timeout)
        return Triple(st, cnt[0], arr)
    }
    private fun write(ch: Int, vararg m: PassThruMsg): Pair<Int, Int> {
        val cnt = intArrayOf(m.size); return dev.passThruWriteMsgs(ch, arrayOf(*m), cnt, 100) to cnt[0]
    }

    // ---- lifecycle -----------------------------------------------------------------------

    @Test fun `open connect disconnect close lifecycle releases backend once`() {
        val d = open()
        val ch = connect(d)
        assertNotEquals(d, ch)
        assertEquals(S.STATUS_NOERROR, dev.passThruDisconnect(ch))
        assertEquals(1, backend.channels[0].closeCalls)
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruDisconnect(ch))
        assertEquals(S.STATUS_NOERROR, dev.passThruClose(d))
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruClose(d))
        assertEquals(1, backend.closeCalls)
        assertFalse(dev.isOpen)
    }

    @Test fun `double open is device in use and leaves first device usable`() {
        val d = open()
        assertEquals(S.ERR_DEVICE_IN_USE, dev.passThruOpen(null, IntArray(1)))
        assertEquals(1, factoryCalls)
        connect(d)
    }

    @Test fun `open with unknown name fails without device`() {
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, dev.passThruOpen("nope", IntArray(1)))
        assertTrue(dev.passThruGetLastError().contains("unknown nope"))
        assertFalse(dev.isOpen)
    }

    @Test fun `open failure closes backend exactly once`() {
        backend.openFails = J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "no usb")
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, dev.passThruOpen(null, IntArray(1)))
        assertEquals(1, backend.closeCalls)
        assertFalse(dev.isOpen)
    }

    @Test fun `null out parameters`() {
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruOpen(null, IntArray(0)))
        val d = open()
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruConnect(d, K, 0, 4800, IntArray(0)))
    }

    @Test fun `close disconnects all channels even when backend throws`() {
        val d = open()
        connect(d, K); connect(d, J2534Protocol.CAN, baud = 500000)
        backend.channels.forEach { it.closeThrows = true }
        backend.closeThrows = true
        assertEquals(S.STATUS_NOERROR, dev.passThruClose(d))
        assertTrue(backend.channels.all { it.closeCalls == 1 })
        assertEquals(1, backend.closeCalls)
        assertTrue(dev.passThruGetLastError().contains("released with problems"))
        // Device can be opened again afterwards.
        open()
    }

    @Test fun `connect errors`() {
        val d = open()
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruConnect(d + 100, K, 0, 4800, IntArray(1)))
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, dev.passThruConnect(d, 0x99, 0, 4800, IntArray(1)))
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, dev.passThruConnect(d, J2534Protocol.J1850PWM, 0, 41600, IntArray(1)))
        assertEquals(S.ERR_INVALID_FLAGS, dev.passThruConnect(d, K, J2534ConnectFlags.CAN_29BIT_ID, 4800, IntArray(1)))
        assertEquals(S.ERR_INVALID_BAUDRATE, dev.passThruConnect(d, K, 0, 1234, IntArray(1)))
        assertEquals(S.ERR_INVALID_BAUDRATE, dev.passThruConnect(d, K, 0, 0, IntArray(1)))
        connect(d, K, J2534ConnectFlags.ISO9141_NO_CHECKSUM)
        assertEquals(S.ERR_CHANNEL_IN_USE, dev.passThruConnect(d, K, 0, 4800, IntArray(1)))
    }

    @Test fun `calls on invalid channel ids`() {
        val bad = 4242
        assertEquals(S.ERR_INVALID_CHANNEL_ID, read(bad, 1, 0).first)
        assertEquals(S.ERR_INVALID_CHANNEL_ID, write(bad, msg(K, 1)).first)
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruStartMsgFilter(bad, 1, msg(K, 0), msg(K, 0), null, IntArray(1)))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruStopMsgFilter(bad, 1))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruIoctl(bad, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        assertEquals(S.ERR_INVALID_CHANNEL_ID, dev.passThruStartPeriodicMsg(bad, msg(K, 1), IntArray(1), 100))
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruReadVersion(bad, PassThruVersion()))
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruSetProgrammingVoltage(bad, 12, 5000))
        assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruIoctl(bad, J2534Ioctl.READ_VBATT, null, IntArray(1)))
    }

    // ---- read / filters / buffer --------------------------------------------------------

    @Test fun `no pass filter means nothing is received`() {
        val ch = connect(open())
        backend.channels[0].queue(1, 2, 3)
        val (st, n) = read(ch, 1, 0)
        assertEquals(S.ERR_BUFFER_EMPTY, st); assertEquals(0, n)
    }

    @Test fun `pass filter mask pattern and block wins`() {
        val ch = connect(open())
        val f = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.PASS_FILTER, msg(K, 0xFF), msg(K, 0x80), null, f))
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.BLOCK_FILTER, msg(K, 0xFF, 0xFF), msg(K, 0x80, 0x10), null, IntArray(1)))
        val c = backend.channels[0]
        c.queue(0x80, 0xF0, 1); c.queue(0x81, 0xF0); c.queue(0x80, 0x10, 2); c.queue(0x80) // last: shorter than block mask, passes
        val (st, n, arr) = read(c.let { ch }, 4, 0)
        assertEquals(S.ERR_TIMEOUT, st) // timeout 0 but some read: fewer than requested
        assertEquals(2, n)
        assertEquals(0xF0.toByte(), arr[0]!!.data[1])
        assertEquals(1, arr[1]!!.data.size)
        assertEquals(S.STATUS_NOERROR, dev.passThruStopMsgFilter(ch, f[0]))
        assertEquals(S.ERR_INVALID_FILTER_ID, dev.passThruStopMsgFilter(ch, f[0]))
    }

    @Test fun `filter argument errors and limit`() {
        val ch = connect(open())
        assertEquals(S.ERR_FAILED, dev.passThruStartMsgFilter(ch, 9, msg(K, 0), msg(K, 0), null, IntArray(1)))
        assertEquals(S.ERR_MSG_PROTOCOL_ID, dev.passThruStartMsgFilter(ch, 1, msg(J2534Protocol.CAN, 0), msg(K, 0), null, IntArray(1)))
        assertEquals(S.ERR_INVALID_MSG, dev.passThruStartMsgFilter(ch, 1, msg(K, 0, 0), msg(K, 0), null, IntArray(1)))
        assertEquals(S.ERR_INVALID_MSG, dev.passThruStartMsgFilter(ch, 1, msg(K), msg(K), null, IntArray(1)))
        val thirteen = IntArray(13)
        assertEquals(S.ERR_INVALID_MSG, dev.passThruStartMsgFilter(ch, 1, msg(K, *thirteen), msg(K, *thirteen), null, IntArray(1)))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER, msg(K, 0), msg(K, 0), msg(K, 0), IntArray(1)))
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruStartMsgFilter(ch, 1, msg(K, 0), msg(K, 0), null, IntArray(0)))
        repeat(10) { passAll(ch) }
        assertEquals(S.ERR_EXCEEDED_LIMIT, dev.passThruStartMsgFilter(ch, 2, msg(K, 0), msg(K, 0), null, IntArray(1)))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.CLEAR_MSG_FILTERS, null, null))
        passAll(ch)
    }

    @Test fun `flow control filter is delegated on ISO15765 and acts as receive filter`() {
        val d = open()
        val ch = connect(d, J2534Protocol.ISO15765, baud = 500000)
        val c = backend.channels[0]
        val p = J2534Protocol.ISO15765
        val f = IntArray(1)
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER, msg(p, 0xFF, 0xFF, 0xFF, 0xFF), msg(p, 0, 0, 7, 0xE8), null, f))
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER,
            msg(p, 0xFF, 0xFF, 0xFF, 0xFF), msg(p, 0, 0, 7, 0xE8), msg(p, 0, 0, 7, 0xE0), f))
        assertEquals(listOf(f[0]), c.fcStarted)
        c.queue(0, 0, 7, 0xE8, 0x41, 0x0C); c.queue(0, 0, 7, 0xE9, 0x41)
        val (_, n, arr) = read(ch, 2, 0)
        assertEquals(1, n)
        assertEquals(0xE8.toByte(), arr[0]!!.data[3])
        assertEquals(S.STATUS_NOERROR, dev.passThruStopMsgFilter(ch, f[0]))
        assertEquals(listOf(f[0]), c.fcStopped)
        c.fcResult = S.ERR_NOT_UNIQUE
        assertEquals(S.ERR_NOT_UNIQUE, dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER,
            msg(p, 0xFF, 0xFF, 0xFF, 0xFF), msg(p, 0, 0, 7, 0xE8), msg(p, 0, 0, 7, 0xE0), f))
        // FC filters are stopped when the channel goes away.
        c.fcResult = S.STATUS_NOERROR
        dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER, msg(p, 0xFF, 0xFF, 0xFF, 0xFF), msg(p, 0, 0, 7, 0xE8), msg(p, 0, 0, 7, 0xE0), f)
        dev.passThruClose(d)
        assertTrue(f[0] in c.fcStopped)
    }

    @Test fun `read timeout semantics with virtual clock`() {
        val ch = connect(open())
        passAll(ch)
        val c = backend.channels[0]
        // Nothing within 100 ms: ERR_TIMEOUT, 0 msgs, clock moved by ~100 ms.
        val t0 = clock.now
        var r = read(ch, 1, 100)
        assertEquals(S.ERR_TIMEOUT, r.first); assertEquals(0, r.second)
        assertTrue(clock.now - t0 in 100..150)
        // One arrives at +30 ms: returned before the timeout.
        c.queue(1, at = clock.now + 30)
        r = read(ch, 1, 100)
        assertEquals(S.STATUS_NOERROR, r.first); assertEquals(1, r.second)
        // Partial: 1 of 2 → ERR_TIMEOUT with count 1.
        c.queue(2, at = clock.now + 10)
        r = read(ch, 2, 100)
        assertEquals(S.ERR_TIMEOUT, r.first); assertEquals(1, r.second)
        // Timeout 0 with message ready → NOERROR.
        c.queue(3)
        r = read(ch, 1, 0)
        assertEquals(S.STATUS_NOERROR, r.first)
        // Future message is not visible to timeout 0.
        c.queue(4, at = clock.now + 10)
        assertEquals(S.ERR_BUFFER_EMPTY, read(ch, 1, 0).first)
        assertEquals(S.STATUS_NOERROR, read(ch, 0, 0).first)
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruReadMsgs(ch, arrayOfNulls(1), intArrayOf(2), 0))
    }

    @Test fun `timestamps come from the injected clock in microseconds`() {
        val ch = connect(open())
        passAll(ch)
        clock.advance(7)
        backend.channels[0].queue(1)
        val (_, _, arr) = read(ch, 1, 0)
        assertEquals(7_000L, arr[0]!!.timestampUs)
        assertEquals(K, arr[0]!!.protocolId)
    }

    @Test fun `rx buffer overflow is reported once and buffer stays bounded`() {
        val ch = connect(open())
        passAll(ch)
        val c = backend.channels[0]
        // Loopback fills the device buffer (capacity 4) without reading.
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null))
        repeat(6) { assertEquals(S.STATUS_NOERROR, write(ch, msg(K, it)).first) }
        assertEquals(6, c.tx.size)
        val (st, n) = read(ch, 10, 0)
        assertEquals(S.ERR_BUFFER_OVERFLOW, st); assertEquals(4, n)
        assertEquals(2L, dev.droppedRxMessages)
        assertEquals(S.ERR_BUFFER_EMPTY, read(ch, 1, 0).first)
    }

    @Test fun `receive failure returns status and count`() {
        val ch = connect(open())
        passAll(ch)
        val c = backend.channels[0]
        c.receiveFails = J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "gone")
        val (st, n) = read(ch, 1, 100)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, st); assertEquals(0, n)
        assertTrue(dev.passThruGetLastError().contains("gone"))
    }

    @Test fun `clear rx buffer clears device and backend`() {
        val ch = connect(open())
        passAll(ch)
        dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null)
        write(ch, msg(K, 1))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        assertEquals(1, backend.channels[0].clearRxCalls)
        assertEquals(S.ERR_BUFFER_EMPTY, read(ch, 1, 0).first)
    }

    @Test fun `timestamp is never 0 even right after open`() {
        val ch = connect(open())
        passAll(ch)
        backend.channels[0].queue(1) // clock not advanced: (now - openedAt) = 0
        val (_, _, arr) = read(ch, 1, 0)
        assertEquals(1L, arr[0]!!.timestampUs)
    }

    @Test fun `non-zero backend timestamp is kept`() {
        val ch = connect(open())
        passAll(ch)
        clock.advance(5)
        backend.channels[0].rx.addLast(clock.now to PassThruMsg(K, timestampUs = 123_456L, data = byteArrayOf(1)))
        val (_, _, arr) = read(ch, 1, 0)
        assertEquals(123_456L, arr[0]!!.timestampUs)
    }

    @Test fun `ISO15765 delivers TX_MSG_TYPE messages without filter match and received ones via FC filter`() {
        val ch = connect(open(), J2534Protocol.ISO15765, baud = 500_000)
        val c = backend.channels[0]
        val f = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruStartMsgFilter(ch, J2534Filter.FLOW_CONTROL_FILTER,
            msg(J2534Protocol.ISO15765, 0xFF, 0xFF, 0xFF, 0xFF), msg(J2534Protocol.ISO15765, 0, 0, 7, 0xE8),
            msg(J2534Protocol.ISO15765, 0, 0, 7, 0xE0), f))
        fun q(rx: Int, vararg d: Int) = c.rx.addLast(clock.now to PassThruMsg(J2534Protocol.ISO15765, rxStatus = rx, data = ByteArray(d.size) { d[it].toByte() }))
        q(J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION, 0, 0, 7, 0xE0)      // TX done
        q(J2534RxStatus.TX_MSG_TYPE, 0, 0, 7, 0xE0, 1, 0x0C)                            // echo
        q(J2534RxStatus.START_OF_MESSAGE, 0, 0, 7, 0xE8)                                 // FF indication
        q(0, 0, 0, 7, 0xE8, 0x41, 0x0C, 0, 0)                                            // response
        q(0, 0, 0, 7, 0xE9, 0x41, 0x0C, 0, 0)                                            // other ECU: no filter
        val (_, n, arr) = read(ch, 8, 0)
        assertEquals(4, n)
        assertEquals(listOf(0x09, 0x01, 0x02, 0x00), arr.take(4).map { it!!.rxStatus })
    }

    @Test fun `ISO9141 echoes still go through pass filters`() {
        val ch = connect(open())
        backend.channels[0].rx.addLast(clock.now to PassThruMsg(K, rxStatus = J2534RxStatus.TX_MSG_TYPE, data = byteArrayOf(1)))
        assertEquals(S.ERR_BUFFER_EMPTY, read(ch, 1, 0).first)
    }

    @Test fun `TxFlags not meaningful for the protocol are refused with ERR_INVALID_FLAGS`() {
        val d = open()
        val ch = connect(d)
        val c = backend.channels[0]
        assertEquals(S.ERR_INVALID_FLAGS to 0, write(ch, PassThruMsg(K, txFlags = J2534TxFlags.ISO15765_FRAME_PAD, data = byteArrayOf(1))))
        assertTrue(c.tx.isEmpty())
        assertEquals(S.STATUS_NOERROR to 1, write(ch, PassThruMsg(K, txFlags = J2534TxFlags.WAIT_P3_MIN_ONLY, data = byteArrayOf(1))))
        assertEquals(S.STATUS_NOERROR to 1, write(ch, msg(K, 2))) // RomRaider: TxFlags 0
        val iso = connect(d, J2534Protocol.ISO15765, baud = 500_000)
        val isoFlags = J2534TxFlags.ISO15765_FRAME_PAD or J2534TxFlags.CAN_29BIT_ID or J2534TxFlags.ISO15765_ADDR_TYPE
        assertEquals(S.STATUS_NOERROR to 1, write(iso, PassThruMsg(J2534Protocol.ISO15765, txFlags = isoFlags, data = byteArrayOf(0, 0, 7, 0xE0.toByte(), 1))))
        assertEquals(S.ERR_INVALID_FLAGS to 0, write(iso, PassThruMsg(J2534Protocol.ISO15765, txFlags = J2534TxFlags.WAIT_P3_MIN_ONLY, data = byteArrayOf(0, 0, 7, 0xE0.toByte(), 1))))
    }

    // ---- write ---------------------------------------------------------------------------

    @Test fun `write goes through policy and loopback echo carries TX_MSG_TYPE`() {
        val ch = connect(open())
        passAll(ch)
        dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null)
        assertEquals(S.STATUS_NOERROR to 1, write(ch, msg(K, 0x80, 0x10)))
        val (_, n, arr) = read(ch, 1, 0)
        assertEquals(1, n)
        assertEquals(J2534RxStatus.TX_MSG_TYPE, arr[0]!!.rxStatus and J2534RxStatus.TX_MSG_TYPE)
    }

    @Test fun `refused message stops the batch and reports count sent`() {
        backend.policy = TransmitPolicy { m -> if (m.data[0] == 0x66.toByte()) "nope" else null }
        val ch = connect(open())
        val c = backend.channels[0]
        assertEquals(S.ERR_INVALID_MSG to 1, write(ch, msg(K, 1), msg(K, 0x66), msg(K, 2)))
        assertEquals(1, c.tx.size)
        assertTrue(dev.passThruGetLastError().contains("nope"))
    }

    @Test fun `backend without policy refuses every transmit`() {
        backend.policy = null
        val ch = connect(open())
        assertEquals(S.ERR_INVALID_MSG to 0, write(ch, msg(K, 1)))
        assertTrue(backend.channels[0].tx.isEmpty())
    }

    @Test fun `write argument errors`() {
        val ch = connect(open())
        assertEquals(S.ERR_MSG_PROTOCOL_ID to 0, write(ch, msg(J2534Protocol.CAN, 1)))
        assertEquals(S.ERR_INVALID_MSG to 0, write(ch, msg(K)))
        assertEquals(S.ERR_INVALID_MSG to 0, write(ch, PassThruMsg(K, data = ByteArray(4129))))
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruWriteMsgs(ch, arrayOf(msg(K, 1)), intArrayOf(2), 10))
        backend.channels[0].transmitFails = J2534Exception(S.ERR_TIMEOUT, "slow")
        assertEquals(S.ERR_TIMEOUT to 0, write(ch, msg(K, 1)))
    }

    // ---- ioctl / config ------------------------------------------------------------------

    @Test fun `get and set config with defaults unknown params and backend refusal`() {
        val ch = connect(open())
        val cfg = arrayOf(SConfig(J2534Config.DATA_RATE), SConfig(J2534Config.LOOPBACK), SConfig(J2534Config.P1_MAX))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.GET_CONFIG, cfg, null))
        assertEquals(listOf(4800, 0, 40), cfg.map { it.value })
        // CAN-only parameter on a K-line channel.
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.GET_CONFIG, arrayOf(SConfig(J2534Config.BIT_SAMPLE_POINT)), null))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(0x7777, 1)), null))
        assertEquals(S.ERR_INVALID_IOCTL_VALUE, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 2)), null))
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, null, null))
        // Applied in order; stops at the refused entry, earlier entries stay.
        val c = backend.channels[0]
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, listOf(SConfig(J2534Config.P3_MIN, 0)), null))
        assertEquals(0, dev.configValue(ch, J2534Config.P3_MIN))
        c.applyResult = S.ERR_NOT_SUPPORTED
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.P1_MAX, 2)), null))
        assertEquals(40, dev.configValue(ch, J2534Config.P1_MAX))
    }

    @Test fun `vbatt version and unsupported device functions`() {
        val d = open()
        val ch = connect(d)
        val mv = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(d, J2534Ioctl.READ_VBATT, null, mv)); assertEquals(12_345, mv[0])
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.READ_VBATT, null, mv))
        assertEquals(S.ERR_NULL_PARAMETER, dev.passThruIoctl(d, J2534Ioctl.READ_VBATT, null, null))
        backend.vbatt = null
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(d, J2534Ioctl.READ_VBATT, null, mv))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(d, J2534Ioctl.READ_PROG_VOLTAGE, null, mv))
        val v = PassThruVersion()
        assertEquals(S.STATUS_NOERROR, dev.passThruReadVersion(d, v))
        assertEquals("fake-fw 1.0", v.firmwareVersion); assertEquals("04.04", v.apiVersion)
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruSetProgrammingVoltage(d, 12, 18000))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruStartPeriodicMsg(ch, msg(K, 1), IntArray(1), 100))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruStopPeriodicMsg(ch, 1))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.FIVE_BAUD_INIT, byteArrayOf(0x33), ByteArray(2)))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.FAST_INIT, msg(K, 1), PassThruMsg()))
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(ch, J2534Ioctl.ADD_TO_FUNCT_MSG_LOOKUP_TABLE, null, null))
        assertEquals(S.ERR_INVALID_IOCTL_ID, dev.passThruIoctl(ch, 0x55, null, null))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.CLEAR_TX_BUFFER, null, null))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.CLEAR_PERIODIC_MSGS, null, null))
        assertTrue(backend.channels[0].tx.isEmpty(), "nothing transmitted by refused calls")
    }

    @Test fun `last error keeps text of last failure`() {
        assertEquals("", dev.passThruGetLastError())
        dev.passThruClose(99)
        assertTrue(dev.passThruGetLastError().startsWith("ERR_INVALID_DEVICE_ID"))
    }
}
