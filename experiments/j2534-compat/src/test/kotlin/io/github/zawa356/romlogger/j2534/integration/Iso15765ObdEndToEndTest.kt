package io.github.zawa356.romlogger.j2534.integration

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.PassThruObd2Transport
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import org.junit.After
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/**
 * End to end through the device layer (SYNTHETIC): PassThruDevice → VirtualCanBackend
 * (ISO15765, read-only OBD-II policy stated by the backend) → VirtualCanBus → VirtualObd2Ecu.
 */
class Iso15765ObdEndToEndTest {
    private val bus = VirtualCanBus()
    private var ecu: VirtualObd2Ecu? = VirtualObd2Ecu(bus)
    private var backendOptions = VirtualCanBackend.Options()
    private val dev = PassThruDevice(BackendFactory { VirtualCanBackend(bus, options = backendOptions) }, SystemClock)
    private var deviceId = 0

    @After
    fun tearDown() {
        if (dev.isOpen) dev.passThruClose(deviceId)
        ecu?.close()
    }

    private fun open(): Int {
        val id = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruOpen(null, id))
        deviceId = id[0]
        return id[0]
    }

    private fun connectIso(): Int {
        val ch = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruConnect(open(), J2534Protocol.ISO15765, 0, 500_000, ch), dev.passThruGetLastError())
        return ch[0]
    }

    private fun idMsg(id: Int, flags: Int = 0) = PassThruMsg(J2534Protocol.ISO15765, 0, flags, 0, J2534CanData.build(id))

    /** RomRaider-style FC filter: mask FF FF FF FF, pattern 7E8, flow control 7E0 (FRAME_PAD). */
    private fun fcFilter(ch: Int, rx: Int = 0x7E8, tx: Int = 0x7E0): Int {
        val fid = IntArray(1)
        val st = dev.passThruStartMsgFilter(
            ch, J2534Filter.FLOW_CONTROL_FILTER,
            PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, bytes(0xFF, 0xFF, 0xFF, 0xFF)),
            idMsg(rx), idMsg(tx, J2534TxFlags.ISO15765_FRAME_PAD), fid,
        )
        assertEquals(S.STATUS_NOERROR, st, dev.passThruGetLastError())
        return fid[0]
    }

    private fun request(vararg payload: Int, id: Int = 0x7E0) =
        PassThruMsg(J2534Protocol.ISO15765, 0, J2534TxFlags.ISO15765_FRAME_PAD, 0, J2534CanData.build(id, bytes(*payload)))

    private fun write(ch: Int, msg: PassThruMsg, timeoutMs: Int = 1_000): Int =
        dev.passThruWriteMsgs(ch, arrayOf(msg), intArrayOf(1), timeoutMs)

    /** Reads messages one at a time until [stopWhen] or [windowMs] elapses; returns all read. */
    private fun collect(ch: Int, windowMs: Long = 1_500, stopWhen: (PassThruMsg) -> Boolean = { false }): List<PassThruMsg> {
        val out = mutableListOf<PassThruMsg>()
        val deadline = System.currentTimeMillis() + windowMs
        while (System.currentTimeMillis() < deadline) {
            val slot = arrayOfNulls<PassThruMsg>(1)
            val n = intArrayOf(1)
            val st = dev.passThruReadMsgs(ch, slot, n, 50)
            assertTrue(st == S.STATUS_NOERROR || st == S.ERR_TIMEOUT, "read ${S.name(st)} ${dev.passThruGetLastError()}")
            if (n[0] == 1) {
                val m = slot[0]!!
                out += m
                if (stopWhen(m)) break
            }
        }
        return out
    }

    private fun isResponse(m: PassThruMsg) =
        m.rxStatus and (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.START_OF_MESSAGE) == 0 && m.data.size > 4

    private fun iso15765Threads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name.startsWith("virtual-iso15765-") }.toSet()

    @Test fun `mode 01 PID 0C single frame request and response, TX indication delivered`() {
        val ch = connectIso()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C)), dev.passThruGetLastError())
        val got = collect(ch) { isResponse(it) }
        val ind = got.filter { it.rxStatus == (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION) }
        assertEquals(1, ind.size, "one TX_INDICATION (0x09); got $got")
        assertContentEquals(J2534CanData.build(0x7E0), ind[0].data)
        val resp = got.last()
        assertTrue(isResponse(resp), "response; got $got")
        assertEquals(0, resp.rxStatus)
        assertEquals(J2534Protocol.ISO15765, resp.protocolId)
        assertContentEquals(J2534CanData.build(0x7E8, bytes(0x41, 0x0C, 0x1A, 0xF8)), resp.data)
        assertTrue(got.all { it.timestampUs != 0L }, "no zero timestamps: ${got.map { it.timestampUs }}")
    }

    @Test fun `mode 09 VIN multi frame with START_OF_MESSAGE indication`() {
        val ch = connectIso()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02)), dev.passThruGetLastError())
        val got = collect(ch) { isResponse(it) }
        val som = got.filter { it.rxStatus == J2534RxStatus.START_OF_MESSAGE }
        assertEquals(1, som.size, "one START_OF_MESSAGE; got $got")
        assertContentEquals(J2534CanData.build(0x7E8), som[0].data)
        val resp = got.last()
        assertTrue(isResponse(resp), "response; got $got")
        val payload = J2534CanData.payload(resp.data)
        assertEquals(0x49, payload[0].toInt() and 0xFF)
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, String(payload.copyOfRange(3, payload.size), Charsets.US_ASCII))
    }

    @Test fun `LOOPBACK on gives exactly one echo with rxStatus TX_MSG_TYPE`() {
        val ch = connectIso()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null))
        val req = request(0x01, 0x0D)
        assertEquals(S.STATUS_NOERROR, write(ch, req))
        // Collect for a fixed window (a second echo would arrive right after the first).
        val got = collect(ch, windowMs = 600)
        val echoes = got.filter { it.rxStatus and J2534RxStatus.TX_MSG_TYPE != 0 && it.rxStatus and J2534RxStatus.TX_INDICATION == 0 }
        assertEquals(1, echoes.size, "exactly one echo; got $got")
        assertEquals(J2534RxStatus.TX_MSG_TYPE, echoes[0].rxStatus)
        assertContentEquals(req.data, echoes[0].data)
        assertEquals(1, got.count { it.rxStatus == (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION) })
        assertEquals(1, got.count { isResponse(it) }, "one ECU response; got $got")
    }

    @Test fun `service 04 is refused with ERR_INVALID_MSG and nothing reaches the bus`() {
        val ch = connectIso()
        fcFilter(ch)
        val before = bus.traceFrames().size
        assertEquals(S.ERR_INVALID_MSG, write(ch, request(0x04)))
        assertTrue(dev.passThruGetLastError().contains("0x04"), dev.passThruGetLastError())
        assertEquals(S.ERR_INVALID_MSG, write(ch, request(0x04, id = 0x7DF)))
        Thread.sleep(100)
        assertEquals(before, bus.traceFrames().size, "no frame on the bus")
        assertTrue(ecu!!.requests.isEmpty())
    }

    @Test fun `unsupported PID gets no response - timeout, never a zero value`() {
        val ch = connectIso()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0B))) // 0x0B not in the synthetic profile
        val got = collect(ch, windowMs = 400)
        assertTrue(got.none { isResponse(it) }, "no response; got $got")
        val slot = arrayOfNulls<PassThruMsg>(1)
        val n = intArrayOf(1)
        assertEquals(S.ERR_TIMEOUT, dev.passThruReadMsgs(ch, slot, n, 200))
        assertEquals(0, n[0])
    }

    @Test fun `close releases the ISO15765 worker thread`() {
        val before = iso15765Threads()
        val ch = connectIso()
        fcFilter(ch)
        val mine = iso15765Threads() - before
        assertEquals(1, mine.size, "one worker for the channel")
        assertEquals(S.STATUS_NOERROR, dev.passThruClose(deviceId))
        mine.forEach { it.join(2_000) }
        assertTrue(mine.none { it.isAlive }, "worker stopped")
        assertEquals(S.ERR_INVALID_CHANNEL_ID, write(ch, request(0x01, 0x0C)))
    }

    @Test fun `RomRaider ISO15765 config sequence is accepted through the device`() {
        val ch = connectIso()
        val seq = arrayOf(
            SConfig(J2534Config.LOOPBACK, 0), SConfig(J2534Config.ISO15765_BS, 0), SConfig(J2534Config.ISO15765_STMIN, 0),
            SConfig(J2534Config.BS_TX, 0xFFFF), SConfig(J2534Config.STMIN_TX, 0xFFFF), SConfig(J2534Config.ISO15765_WFT_MAX, 0),
        )
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, seq, null), dev.passThruGetLastError())
        val read = seq.map { SConfig(it.parameter) }.toTypedArray()
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(ch, J2534Ioctl.GET_CONFIG, read, null))
        assertEquals(listOf(0, 0, 0, 0xFFFF, 0xFFFF, 0), read.map { it.value })
        fcFilter(ch)
        // RomRaider's 2000 ms write/read timeouts, multi-frame answer still assembled.
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02), timeoutMs = 2_000))
        assertTrue(collect(ch) { isResponse(it) }.any { isResponse(it) })
    }

    @Test fun `PassThruObd2Transport open and Obd2Client over the real device`() {
        open()
        val transport = PassThruObd2Transport.open(dev, deviceId)
        val client = Obd2Client(transport, responseTimeoutMs = 1_000)
        val supported = assertIs<Obd2Result.Ok<Set<Int>>>(client.supportedPids()).value
        assertTrue(0x0C in supported && 0x42 in supported, "$supported")
        assertEquals(1726.0, assertIs<Obd2Result.Ok<*>>(client.readPid(0x0C)).let { (it.value as io.github.zawa356.romlogger.j2534.obd.Obd2Value).value })
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(client.readVin()).value)
        assertEquals(S.STATUS_NOERROR, transport.close())
    }

    @Test fun `Obd2Client gets NoResponse for a PID the ECU does not support`() {
        ecu?.close()
        ecu = VirtualObd2Ecu(bus, Obd2VehicleProfile(mapOf(0x0C to bytes(0x1A, 0xF8)), Obd2VehicleProfile.SYNTHETIC_VIN))
        open()
        val client = Obd2Client(PassThruObd2Transport.open(dev, deviceId), responseTimeoutMs = 300)
        assertIs<Obd2Result.NoResponse>(client.readPid(0x0D))
        assertIs<Obd2Result.Ok<*>>(client.readPid(0x0C))
    }

    @Test fun `write with timeout 0 is bounded and close from another thread does not wait long`() {
        // Multi-frame needs a permissive policy (read-only OBD requests are single frames).
        ecu?.close()
        ecu = null // nobody answers the first frame with a flow control
        backendOptions = VirtualCanBackend.Options(permissiveTransmitTestOnly = true)
        val ch = connectIso()
        fcFilter(ch)
        val long = request(*IntArray(20) { 0x01 })
        var writeStatus = -1
        val t0 = System.nanoTime()
        val writer = thread(name = "e2e-writer") { writeStatus = write(ch, long, timeoutMs = 0) }
        Thread.sleep(100)
        var closeMs = -1L
        val closer = thread(name = "e2e-closer") {
            val c0 = System.nanoTime()
            dev.passThruClose(deviceId)
            closeMs = (System.nanoTime() - c0) / 1_000_000
        }
        writer.join(5_000)
        closer.join(5_000)
        assertFalse(writer.isAlive || closer.isAlive)
        val writeMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(S.ERR_TIMEOUT, writeStatus)
        assertTrue(writeMs < 3_000, "timeout-0 write returned after $writeMs ms")
        assertTrue(closeMs in 0..3_000, "close waited $closeMs ms")
        assertFalse(dev.isOpen)
    }

    @Test fun `default backend policy refuses non OBD destinations through the device`() {
        val ch = connectIso()
        fcFilter(ch, rx = 0x7E8, tx = 0x7E0)
        fcFilter(ch, rx = 0x7E9, tx = 0x123) // a non-OBD request id
        val before = bus.traceFrames().size
        assertEquals(S.ERR_INVALID_MSG, write(ch, request(0x01, 0x0C, id = 0x123)))
        assertEquals(before, bus.traceFrames().size)
    }
}
