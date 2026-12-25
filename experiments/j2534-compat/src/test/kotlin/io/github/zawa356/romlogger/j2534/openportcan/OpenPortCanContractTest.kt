package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.PassThruObd2Transport
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanAdapter.VehicleFrameFaults
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/**
 * Contract of the fake-adapter path (SYNTHETIC only, no hardware):
 * PassThruDevice → OpenPortCanBackendCandidate → OpenPortCanWire → FakeOpenPortCanAdapter
 * → VirtualCanBus → VirtualObd2Ecu. The subclasses at the end of the file run every case over
 * the semantic fake and over the USB byte form ([OpenPortUsbCanWire] ⇄ [FakeOpenPortCanUsb]).
 *
 * The pre-existing virtual path (PassThruDevice → VirtualCanBackend) keeps its own tests
 * (`Iso15765ObdEndToEndTest`, `VirtualCanBackendTest`); nothing here replaces them.
 */
abstract class OpenPortCanContract(private val backendOver: (FakeOpenPortCanAdapter) -> OpenPortCanBackendCandidate) {
    private val bus = VirtualCanBus()
    private val ecu = VirtualObd2Ecu(bus)
    private val extraEcus = mutableListOf<VirtualObd2Ecu>()

    // Small parts force multi-part reassembly on the host; short N_Cr keeps fault tests fast.
    private val fake = FakeOpenPortCanAdapter(bus, options = FakeOpenPortCanAdapter.Options(partDataBytes = 6, nCrMicros = 150_000L, batteryMillivolts = 130))
    private val dev = PassThruDevice(BackendFactory { backendOver(fake) }, SystemClock)
    private var deviceId = 0

    @After
    fun tearDown() {
        if (dev.isOpen) dev.passThruClose(deviceId)
        ecu.close()
        extraEcus.forEach { it.close() }
    }

    private fun open(): Int {
        val id = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruOpen(null, id), dev.passThruGetLastError())
        deviceId = id[0]
        return id[0]
    }

    private fun connect(protocol: Int = J2534Protocol.ISO15765, device: Int = open()): Int {
        val ch = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruConnect(device, protocol, 0, 500_000, ch), dev.passThruGetLastError())
        return ch[0]
    }

    private fun idMsg(id: Int, flags: Int = 0, protocol: Int = J2534Protocol.ISO15765) = PassThruMsg(protocol, 0, flags, 0, J2534CanData.build(id))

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

    private fun readOne(ch: Int, timeoutMs: Int): Pair<Int, PassThruMsg?> {
        val slot = arrayOfNulls<PassThruMsg>(1)
        val n = intArrayOf(1)
        val st = dev.passThruReadMsgs(ch, slot, n, timeoutMs)
        return st to slot[0].takeIf { n[0] == 1 }
    }

    private fun collect(ch: Int, windowMs: Long = 1_500, stopWhen: (PassThruMsg) -> Boolean = { false }): List<PassThruMsg> {
        val out = mutableListOf<PassThruMsg>()
        val deadline = System.currentTimeMillis() + windowMs
        while (System.currentTimeMillis() < deadline) {
            val (st, m) = readOne(ch, 50)
            assertTrue(st == S.STATUS_NOERROR || st == S.ERR_TIMEOUT, "read ${S.name(st)} ${dev.passThruGetLastError()}")
            if (m != null) {
                out += m
                if (stopWhen(m)) break
            }
        }
        return out
    }

    private fun isResponse(m: PassThruMsg) =
        m.rxStatus and (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.START_OF_MESSAGE) == 0 && m.data.size > 4

    private fun firmwareThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name.startsWith("virtual-iso15765-") }.toSet()

    // ---- normal reads --------------------------------------------------------------------

    @Test fun `single frame - open, connect, filter, mode 01 PID 0C with one TX indication`() {
        val ch = connect()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C)), dev.passThruGetLastError())
        val got = collect(ch) { isResponse(it) }
        val ind = got.filter { it.rxStatus == (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION) }
        assertEquals(1, ind.size, "one TX indication; got $got")
        assertContentEquals(J2534CanData.build(0x7E0), ind[0].data)
        val resp = got.last()
        assertEquals(0, resp.rxStatus)
        assertContentEquals(J2534CanData.build(0x7E8, bytes(0x41, 0x0C, 0x1A, 0xF8)), resp.data)
        assertTrue(got.all { it.timestampUs != 0L })
        assertEquals(1, fake.transmitCount)
    }

    @Test fun `multi frame - mode 09 synthetic id arrives in parts and is delivered as one message after START_OF_MESSAGE`() {
        val ch = connect()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02)), dev.passThruGetLastError())
        val got = collect(ch) { isResponse(it) }
        val som = got.filter { it.rxStatus == J2534RxStatus.START_OF_MESSAGE }
        assertEquals(1, som.size, "one START_OF_MESSAGE; got $got")
        assertContentEquals(J2534CanData.build(0x7E8), som[0].data)
        assertEquals(1, got.count { isResponse(it) }, "parts joined into exactly one message; got $got")
        val payload = J2534CanData.payload(got.last().data)
        assertEquals(20, payload.size) // 49 02 01 + 17 characters, split into 4 parts of ≤ 6 by the fake
        assertEquals(0x49, payload[0].toInt() and 0xFF)
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, String(payload.copyOfRange(3, payload.size), Charsets.US_ASCII))
    }

    @Test fun `Obd2Client reads through the same PassThru boundary`() {
        open()
        val transport = PassThruObd2Transport.open(dev, deviceId)
        val client = Obd2Client(transport, responseTimeoutMs = 1_000)
        assertTrue(0x0C in assertIs<Obd2Result.Ok<Set<Int>>>(client.supportedPids()).value)
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(client.readVin()).value)
        assertTrue(client.readPid(0x0B) !is Obd2Result.Ok<*>) // not in the synthetic profile: missing, never 0
        assertEquals(S.STATUS_NOERROR, transport.close())
    }

    // ---- faults --------------------------------------------------------------------------

    @Test fun `dropped consecutive frame - no value, read times out`() {
        val ch = connect()
        fcFilter(ch)
        fake.injectVehicleFrameFault(VehicleFrameFaults.dropConsecutiveFrame(2))
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02)))
        val got = collect(ch, windowMs = 600)
        assertEquals(1, got.count { it.rxStatus == J2534RxStatus.START_OF_MESSAGE }, "the message did start; got $got")
        assertTrue(got.none { isResponse(it) }, "no partial or guessed value; got $got")
        val (st, m) = readOne(ch, 100)
        assertEquals(S.ERR_TIMEOUT, st)
        assertEquals(null, m)
    }

    @Test fun `consecutive frames in the wrong order - message discarded`() {
        val ch = connect()
        fcFilter(ch)
        fake.injectVehicleFrameFault(VehicleFrameFaults.swapFirstTwoConsecutiveFrames())
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02)))
        val got = collect(ch, windowMs = 600)
        assertTrue(got.none { isResponse(it) }, "discarded; got $got")
        // The link recovers. The broken answer had started, so the first short answer after it may
        // be taken for its tail and dropped (missing, not wrong); the second request must succeed.
        fake.injectVehicleFrameFault(null)
        val answers = (1..2).flatMap {
            assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C)))
            collect(ch, windowMs = 300) { isResponse(it) }.filter { isResponse(it) }
        }
        assertTrue(answers.isNotEmpty(), "at most one answer is lost")
        answers.forEach { assertContentEquals(J2534CanData.build(0x7E8, bytes(0x41, 0x0C, 0x1A, 0xF8)), it.data) }
    }

    @Test fun `silent ECU - response timeout, zero messages`() {
        ecu.silent = true
        val ch = connect()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C)))
        assertTrue(collect(ch, windowMs = 300).none { isResponse(it) })
        val (st, m) = readOne(ch, 150)
        assertEquals(S.ERR_TIMEOUT, st)
        assertEquals(null, m)
    }

    @Test fun `adapter that stops answering - write fails with ERR_TIMEOUT`() {
        val ch = connect()
        fcFilter(ch)
        fake.commandsSilent = true
        assertEquals(S.ERR_TIMEOUT, write(ch, request(0x01, 0x0C)))
        assertEquals(S.ERR_TIMEOUT, readOne(ch, 100).first)
        fake.commandsSilent = false
    }

    @Test fun `unplug in the middle of an exchange - ERR_DEVICE_NOT_CONNECTED, close still works`() {
        val ch = connect()
        fcFilter(ch)
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x09, 0x02)))
        fake.unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, readOne(ch, 200).first, dev.passThruGetLastError())
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, write(ch, request(0x01, 0x0C)))
        assertEquals(S.STATUS_NOERROR, dev.passThruClose(deviceId))
    }

    // ---- filters -------------------------------------------------------------------------

    @Test fun `ISO15765 flow control filter excludes another ECU answering the functional request`() {
        extraEcus += VirtualObd2Ecu(bus, physicalRequestId = 0x7E1, responseId = 0x7E9)
        val ch = connect()
        fcFilter(ch) // 0x7E8 only
        assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C, id = 0x7DF)))
        val got = collect(ch, windowMs = 400).filter { isResponse(it) }
        assertEquals(listOf(0x7E8), got.map { J2534CanData.readId(it.data) })
        assertTrue(bus.traceFrames().any { it.id == 0x7E9 }, "the other ECU did answer on the bus")
    }

    @Test fun `raw CAN pass filter excludes other ids, both channels open together`() {
        extraEcus += VirtualObd2Ecu(bus, physicalRequestId = 0x7E1, responseId = 0x7E9)
        val d = open()
        val iso = connect(J2534Protocol.ISO15765, d)
        val can = connect(J2534Protocol.CAN, d)
        assertEquals(setOf(J2534Protocol.CAN, J2534Protocol.ISO15765), fake.openChannelProtocols)
        val again = IntArray(1)
        assertEquals(S.ERR_CHANNEL_IN_USE, dev.passThruConnect(d, J2534Protocol.CAN, 0, 500_000, again))

        fun canMsg(vararg b: Int) = PassThruMsg(J2534Protocol.CAN, 0, 0, 0, bytes(*b))
        val fid = IntArray(1)
        assertEquals(
            S.STATUS_NOERROR,
            dev.passThruStartMsgFilter(can, J2534Filter.PASS_FILTER, canMsg(0xFF, 0xFF, 0xFF, 0xFF), canMsg(0, 0, 0x07, 0xE8), null, fid),
            dev.passThruGetLastError(),
        )
        // Functional single frame "02 01 0C" as a raw frame (allowed by the read-only policy).
        val sf = PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x7DF, bytes(0x02, 0x01, 0x0C, 0, 0, 0, 0, 0)))
        assertEquals(S.STATUS_NOERROR, write(can, sf), dev.passThruGetLastError())
        val got = collect(can, windowMs = 400)
        assertTrue(got.isNotEmpty(), "0x7E8 answered")
        assertTrue(got.all { J2534CanData.readId(it.data) == 0x7E8 }, "only 0x7E8; got ${got.map { J2534CanData.readId(it.data) }}")
        assertContentEquals(bytes(0x04, 0x41, 0x0C, 0x1A, 0xF8), J2534CanData.payload(got[0].data).copyOfRange(0, 5))
        assertEquals(S.STATUS_NOERROR, dev.passThruDisconnect(iso))
        assertEquals(setOf(J2534Protocol.CAN), fake.openChannelProtocols)
    }

    // ---- lifecycle -----------------------------------------------------------------------

    @Test fun `open and close are repeatable and release the adapter`() {
        val before = firmwareThreads()
        repeat(2) {
            val ch = connect()
            fcFilter(ch)
            assertEquals(S.STATUS_NOERROR, write(ch, request(0x01, 0x0C)))
            assertTrue(collect(ch) { isResponse(it) }.any { isResponse(it) })
            assertEquals(S.STATUS_NOERROR, dev.passThruClose(deviceId))
            assertEquals(FakeOpenPortCanAdapter.State.CLOSED, fake.state)
            assertTrue(fake.openChannelProtocols.isEmpty())
            assertEquals(S.ERR_INVALID_DEVICE_ID, dev.passThruClose(deviceId), "second close is refused, not a crash")
            assertEquals(S.ERR_INVALID_CHANNEL_ID, write(ch, request(0x01, 0x0C)))
        }
        val mine = firmwareThreads() - before
        mine.forEach { it.join(2_000) }
        assertTrue(mine.none { it.isAlive }, "fake firmware workers stopped")
    }

    // ---- safety --------------------------------------------------------------------------

    @Test fun `forbidden requests are refused and nothing reaches the wire`() {
        val d = open()
        val iso = connect(J2534Protocol.ISO15765, d)
        val can = connect(J2534Protocol.CAN, d)
        fcFilter(iso)
        val traceBefore = bus.traceFrames().size
        val forbidden = listOf(
            iso to request(0x04), // clear DTCs
            iso to request(0x04, id = 0x7DF),
            iso to request(0x10, 0x03), // UDS session control
            iso to request(0x11, 0x01), // ECU reset
            iso to request(0x27, 0x01), // security access
            iso to request(0x2E, 0xF1, 0x90, 0x00), // write data by identifier
            iso to request(0x01, 0x0C, id = 0x123), // arbitrary CAN id
            can to PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x123, bytes(0x02, 0x01, 0x0C))),
            can to PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x7DF, bytes(0x01, 0x04))),
        )
        for ((ch, msg) in forbidden) assertEquals(S.ERR_INVALID_MSG, write(ch, msg), "must refuse $msg")
        Thread.sleep(100)
        assertEquals(0, fake.transmitCount, "no transmit reached the fake wire")
        assertTrue(fake.commandLog.none { it.startsWith("transmit") }, fake.commandLog.toString())
        assertEquals(traceBefore, bus.traceFrames().size, "no frame on the bus")
        assertTrue(ecu.requests.isEmpty())
    }

    @Test fun `unconfirmed adapter features are refused explicitly, not faked`() {
        val d = open()
        val ch = IntArray(1)
        assertEquals(S.ERR_INVALID_FLAGS, dev.passThruConnect(d, J2534Protocol.ISO15765, J2534ConnectFlags.CAN_ID_BOTH, 500_000, ch))
        assertEquals(S.ERR_INVALID_BAUDRATE, dev.passThruConnect(d, J2534Protocol.ISO15765, 0, 123_456, ch))
        assertTrue(fake.commandLog.none { it.startsWith("openChannel") }, "refused on the host, before the wire")
        val iso = connect(J2534Protocol.ISO15765, d)
        assertEquals(S.ERR_NOT_SUPPORTED, dev.passThruIoctl(iso, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null))
        assertEquals(S.STATUS_NOERROR, dev.passThruIoctl(iso, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 0), SConfig(J2534Config.ISO15765_BS, 0)), null))
        val unsupportedProtocol = IntArray(1)
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, dev.passThruConnect(d, J2534Protocol.ISO9141, 0, 10_400, unsupportedProtocol))
    }
}

/** Semantic boundary only (no bytes). */
class OpenPortCanContractTest : OpenPortCanContract({ OpenPortCanBackendCandidate.overFake(it) })

private fun usb(fake: FakeOpenPortCanUsb, dialect: OpenPortCanDialect = OpenPortCanDialect.NUMBERED) =
    OpenPortCanBackendCandidate.overUsb(OpenPortUsbCanWire(fake, SystemClock, OpenPortUsbCanWire.Mode.READ_ONLY_REQUESTS, dialect = dialect))

/** Bytes, firmware 1.17 style: the command number comes back. */
class OpenPortCanUsbNumberedContractTest : OpenPortCanContract({ usb(FakeOpenPortCanUsb(it)) })

/** Bytes, firmware 1.15 style: numbered commands, replies without a number; 3-byte packets. */
class OpenPortCanUsbUnnumberedReplyContractTest : OpenPortCanContract({ usb(FakeOpenPortCanUsb(it, numbersReplies = false, packetSize = 3)) })

/** Bytes, the form without numbers and budget. */
class OpenPortCanUsbPlainDialectContractTest : OpenPortCanContract({ usb(FakeOpenPortCanUsb(it), OpenPortCanDialect.PLAIN) })
