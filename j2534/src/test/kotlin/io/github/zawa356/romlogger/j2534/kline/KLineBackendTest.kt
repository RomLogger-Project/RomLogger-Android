package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseAck
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val K = J2534Protocol.ISO9141
private const val NOCS = J2534ConnectFlags.ISO9141_NO_CHECKSUM

private fun ssmFrame(vararg data: Int): ByteArray {
    // tester -> ECU frame with correct checksum, any command (for refusal tests)
    val b = ByteArray(data.size + 5)
    b[0] = 0x80.toByte(); b[1] = 0x10; b[2] = 0xF0.toByte(); b[3] = data.size.toByte()
    data.forEachIndexed { i, v -> b[4 + i] = v.toByte() }
    b[b.size - 1] = (b.take(b.size - 1).sumOf { it.toInt() and 0xFF } and 0xFF).toByte()
    return b
}

/** Shared J2534 helper for both backends. */
private class Harness(val dev: PassThruDevice) {
    var d = 0
    var ch = 0
    fun openConnect(flags: Int = NOCS, baud: Int = 4800): Int {
        val id = IntArray(1)
        assertEquals(S.STATUS_NOERROR, dev.passThruOpen(null, id)); d = id[0]
        val c = IntArray(1)
        val st = dev.passThruConnect(d, K, flags, baud, c); ch = c[0]
        return st
    }
    fun passAll() = assertEquals(S.STATUS_NOERROR,
        dev.passThruStartMsgFilter(ch, J2534Filter.PASS_FILTER, PassThruMsg(K, data = byteArrayOf(0)), PassThruMsg(K, data = byteArrayOf(0)), null, IntArray(1)))
    fun write(bytes: ByteArray): Int { val n = intArrayOf(1); return dev.passThruWriteMsgs(ch, arrayOf(PassThruMsg(K, data = bytes)), n, 100) }
    fun read(timeout: Int): Pair<Int, PassThruMsg?> {
        val a = arrayOfNulls<PassThruMsg>(1); val n = intArrayOf(1)
        val st = dev.passThruReadMsgs(ch, a, n, timeout)
        return st to a[0].takeIf { n[0] == 1 }
    }
}

class VirtualKLineBackendTest {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val backend = VirtualKLineBackend(ecu, clock, clock)
    private val h = Harness(PassThruDevice(BackendFactory { backend }, clock)).also {
        assertEquals(S.STATUS_NOERROR, it.openConnect()); it.passAll()
        // Like RomRaider and the product (rc.2): without P4_MIN=0 the 0xA8 reads get no answer.
        assertEquals(S.STATUS_NOERROR, it.dev.passThruIoctl(it.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.P4_MIN, 0)), null))
    }
    private val readReq = SsmRequests.readAddresses(listOf(0x100, 0x101, 0x102)).toBytes()

    @Test fun `init and read through J2534`() {
        assertEquals(S.STATUS_NOERROR, h.write(SsmRequests.init().toBytes()))
        val (st, m) = h.read(500)
        assertEquals(S.STATUS_NOERROR, st)
        assertEquals(0xFF.toByte(), m!!.data[4])
        assertEquals(0, m.rxStatus)
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        val r = h.read(500).second!!
        assertContentEquals(byteArrayOf(0xE8.toByte(), (8000 ushr 8).toByte(), (8000 and 0xFF).toByte(), 125), r.data.copyOfRange(4, 8))
    }

    @Test fun `loopback echo precedes the answer`() {
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, 1)), null))
        h.write(readReq)
        val echo = h.read(500).second!!
        assertTrue(echo.rxStatus and 1 == 1)
        assertContentEquals(readReq, echo.data)
        assertEquals(0xE8.toByte(), h.read(500).second!!.data[4])
    }

    @Test fun `allowlist refusals never reach the backend`() {
        val refused = listOf(
            ssmFrame(0xB0, 0x00, 0x01, 0x00, 0x00), // write memory
            ssmFrame(0xB8, 0x00, 0x01, 0x00, 0x00), // write single address
            ssmFrame(0xA0, 0x00, 0x00, 0x01, 0x00, 0x04), // block read
            ssmFrame(0xA8, 0x01, 0x00, 0x01, 0x00), // continuous-mode read
            ssmFrame(0xBF, 0x00), // init with extra data
            ssmFrame(0x10), // unknown command
            byteArrayOf(0x01, 0x02, 0x03), // not SSM at all
            readReq.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }, // bad checksum
        )
        for (b in refused) assertEquals(S.ERR_INVALID_MSG, h.write(b), b.joinToString { "%02X".format(it) })
        assertTrue(backend.transmitted.isEmpty())
        assertTrue(ecu.requests.isEmpty())
    }

    @Test fun `connect restrictions`() {
        val b2 = VirtualKLineBackend(VirtualSsmEcu(), clock, clock)
        val h2 = Harness(PassThruDevice(BackendFactory { b2 }, clock))
        assertEquals(S.ERR_INVALID_BAUDRATE, h2.openConnect(baud = 10400))
        val c = IntArray(1)
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, h2.dev.passThruConnect(h2.d, J2534Protocol.CAN, 0, 500000, c))
        assertEquals(S.ERR_INVALID_IOCTL_VALUE,
            h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.DATA_RATE, 10400)), null))
        assertEquals(S.ERR_INVALID_IOCTL_VALUE,
            h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.PARITY, J2534Config.EVEN_PARITY)), null))
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.P1_MAX, 2)), null))
        assertEquals(2, backend.unmodelledConfig[J2534Config.P1_MAX])
    }

    // ---- fault list ---------------------------------------------------------------------

    private fun faultRead(f: VirtualSsmEcu.Fault): Pair<Int, PassThruMsg?> {
        ecu.inject(f)
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        return h.read(300)
    }

    @Test fun `no reply times out`() {
        val t0 = clock.now
        val (st, m) = faultRead(VirtualSsmEcu.Fault.NO_REPLY)
        assertEquals(S.ERR_TIMEOUT, st); assertEquals(null, m)
        assertTrue(clock.now - t0 >= 300)
    }

    @Test fun `short frame never completes`() = assertEquals(S.ERR_TIMEOUT, faultRead(VirtualSsmEcu.Fault.SHORT_FRAME).first)

    @Test fun `bad checksum is dropped and counted`() {
        assertEquals(S.ERR_TIMEOUT, faultRead(VirtualSsmEcu.Fault.BAD_CHECKSUM).first)
        assertTrue(backend.lastRxDiagnostics!!.checksumErrors >= 1)
    }

    @Test fun `corrupt header is dropped`() {
        assertEquals(S.ERR_TIMEOUT, faultRead(VirtualSsmEcu.Fault.CORRUPT_HEADER).first)
        assertTrue(backend.lastRxDiagnostics!!.discardedBytes > 0)
    }

    @Test fun `garbage before answer is skipped`() {
        val (st, m) = faultRead(VirtualSsmEcu.Fault.GARBAGE_PREFIX)
        assertEquals(S.STATUS_NOERROR, st); assertEquals(0xE8.toByte(), m!!.data[4])
    }

    @Test fun `split delivery is reassembled into one message`() {
        val (st, m) = faultRead(VirtualSsmEcu.Fault.SPLIT_DELIVERY)
        assertEquals(S.STATUS_NOERROR, st); assertEquals(9, m!!.data.size)
    }

    @Test fun `wrong length and unexpected code arrive as valid frames`() {
        assertEquals(8, faultRead(VirtualSsmEcu.Fault.WRONG_LENGTH).second!!.data.size)
        assertEquals(0x7F.toByte(), faultRead(VirtualSsmEcu.Fault.UNEXPECTED_CODE).second!!.data[4])
    }

    @Test fun `unsupported address is silent`() {
        h.write(SsmRequests.readAddresses(listOf(0x100, 0x7777)).toBytes())
        assertEquals(S.ERR_TIMEOUT, h.read(300).first)
    }

    @Test fun `disconnect mid session reports device not connected and close still releases once`() {
        ecu.inject(VirtualSsmEcu.Fault.DISCONNECT)
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.read(300).first)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.write(readReq))
        assertEquals(S.STATUS_NOERROR, h.dev.passThruClose(h.d))
        assertEquals(S.ERR_INVALID_DEVICE_ID, h.dev.passThruClose(h.d))
        assertEquals(1, backend.closeCalls)
        assertEquals(1, backend.channelCloseCalls)
    }

    @Test fun `clear rx drops an answer that has already arrived`() {
        h.write(readReq)
        clock.advance(100) // the answer has arrived but was not read
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        assertEquals(S.ERR_TIMEOUT, h.read(100).first)
    }

    @Test fun `clear rx cannot drop bytes that have not arrived yet`() {
        h.write(readReq) // answer due ~20 ms later
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        val (st, m) = h.read(100)
        // loopback echo first, then the ECU answer still arrives
        assertEquals(S.STATUS_NOERROR, st)
        assertNotNull(m)
    }
}

/**
 * Regression for the rc.1 vehicle check (X270 USBPcap 2026-12-22): with the adapter's default
 * P4_MIN the short init is answered and the 16-byte address read is not. The synthetic line
 * used to ignore transmit timing, so it could not show this. The ECU threshold in
 * [VirtualKLineBackend.LineModel] is an assumption; the transmit times are the measured ones.
 */
class VirtualKLineTimingTest {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val readReq = SsmRequests.readAddresses(listOf(0x100, 0x101, 0x102)).toBytes()

    private fun connected(backend: VirtualKLineBackend) =
        Harness(PassThruDevice(BackendFactory { backend }, clock)).also { assertEquals(S.STATUS_NOERROR, it.openConnect()); it.passAll() }

    private fun set(h: Harness, parameter: Int, value: Int) =
        h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(parameter, value)), null)

    @Test fun `without P4_MIN the init is answered and the address read is not`() {
        val backend = VirtualKLineBackend(ecu, clock, clock)
        val h = connected(backend)
        assertEquals(16, readReq.size)

        assertEquals(S.STATUS_NOERROR, h.write(SsmRequests.init().toBytes()))
        assertEquals(0xFF.toByte(), h.read(500).second!!.data[4])
        assertEquals(38, backend.lastTransmitMs) // 6 bytes at 4800 bps + 5 gaps of 5 ms

        assertEquals(S.STATUS_NOERROR, h.write(readReq)) // the adapter still reports "sent"
        assertEquals(109, backend.lastTransmitMs) // measured on the car: 109.5 ms
        val (st, m) = h.read(500)
        assertEquals(S.ERR_TIMEOUT, st)
        assertEquals(null, m)
        assertEquals(1, backend.requestsLostToSlowTransmit)
        assertEquals(1, ecu.requests.size) // only the init reached the ECU as a request
    }

    @Test fun `P4_MIN 0 makes the same address read work`() {
        val backend = VirtualKLineBackend(ecu, clock, clock)
        val h = connected(backend)
        assertEquals(S.STATUS_NOERROR, set(h, J2534Config.P4_MIN, 0))
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        assertEquals(34, backend.lastTransmitMs) // measured with P1_MAX=1, P3_MIN=1, P4_MIN=0: 34.1 ms
        val (st, m) = h.read(500)
        assertEquals(S.STATUS_NOERROR, st)
        assertEquals(0xE8.toByte(), m!!.data[4])
        assertEquals(0, backend.requestsLostToSlowTransmit)
        assertFalse(J2534Config.P4_MIN in backend.unmodelledConfig)
    }

    @Test fun `a long request is fine once the bytes are sent without gaps`() {
        // 20 items = 67 bytes: answered on the car (226 ms in all) although it takes far longer than 16 slow bytes.
        val backend = VirtualKLineBackend(ecu, clock, clock)
        val h = connected(backend)
        set(h, J2534Config.P4_MIN, 0)
        assertEquals(S.STATUS_NOERROR, h.write(SsmRequests.readAddresses(List(20) { 0x100 + it % 3 }).toBytes()))
        assertEquals(S.STATUS_NOERROR, h.read(1000).first)
    }

    @Test fun `the ECU timing model can be switched off and other timing parameters stay unmodelled`() {
        val backend = VirtualKLineBackend(ecu, clock, clock, lineModel = VirtualKLineBackend.LineModel(ecuMaxIdleInRequestMs = null))
        val h = connected(backend)
        assertEquals(S.STATUS_NOERROR, set(h, J2534Config.P3_MIN, 1))
        assertEquals(1, backend.unmodelledConfig[J2534Config.P3_MIN])
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        assertEquals(109, backend.lastTransmitMs)
        assertEquals(S.STATUS_NOERROR, h.read(500).first)
    }
}

class OpenPortKLineBackendTest {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val ios = mutableListOf<FakeOpenPortIo>()
    private var configure: (FakeOpenPortIo) -> Unit = {}
    private val backend = OpenPortKLineBackend(UsbBulkIoFactory { FakeOpenPortIo(clock, ecu).also { configure(it); ios += it } }, clock)
    private val h = Harness(PassThruDevice(BackendFactory { backend }, clock))
    private val readReq = SsmRequests.readAddresses(listOf(0x100, 0x101, 0x102)).toBytes()

    private val allowedLine = Regex("^(ati|atr 16 \\d+|ata \\d+|ato3 512 4800 0 \\d+|ats3 (7 1|10 1|12 0|32 0|22 0)|atf3 1 0 1 \\d+|att3 \\d+ 0 \\d+ \\d+|atc3 \\d+)$")

    private fun roundTrip() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        assertEquals(S.STATUS_NOERROR, h.write(SsmRequests.init().toBytes()))
        assertEquals(0xFF.toByte(), h.read(1000).second!!.data[4])
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        val r = h.read(1000)
        assertEquals(S.STATUS_NOERROR, r.first)
        assertEquals(125.toByte(), r.second!!.data[7])
        val mv = IntArray(1)
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.d, J2534Ioctl.READ_VBATT, null, mv)); assertEquals(130, mv[0])
        val v = PassThruVersion()
        h.dev.passThruReadVersion(h.d, v)
        assertTrue(v.firmwareVersion.contains("1."))
        assertEquals(S.STATUS_NOERROR, h.dev.passThruClose(h.d))
        val report = assertNotNull(backend.closeReport)
        assertTrue(report.confirmed, report.summary())
        assertTrue(ios.all { it.closed == 1 })
        assertTrue(ios.flatMap { it.lines }.all { allowedLine.matches(it) }, ios.flatMap { it.lines }.toString())
    }

    @Test fun `fw 1_17 numbered replies round trip`() = roundTrip()

    @Test fun `fw 1_15 unnumbered replies round trip`() {
        configure = { it.omitSeq = true; it.firmware = "main code version : 1.15.4340" }
        roundTrip()
        assertFalse(backend.diagnostics().adapterNumbersReplies)
    }

    @Test fun `answer split over several records`() {
        configure = { it.recordChunk = 2 }
        roundTrip()
    }

    // ---- layout and events of the vehicle capture (X270 USBPcap 2026-12-22), synthetic bytes ----

    @Test fun `vehicle capture layout - echo, time records and aro in the middle of the echo`() {
        configure = { it.vehicleCaptureLayout = true }
        roundTrip()
    }

    @Test fun `vehicle capture layout - a 62 byte answer split 32 + 30 is one message`() {
        configure = { it.vehicleCaptureLayout = true }
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        // 19 addresses: a 64-byte request (echo 32 + 32, aro in between) and a 25-byte answer;
        // 56 addresses: a 62-byte answer (32 + 30 on the car).
        for ((count, answerSize) in listOf(19 to 25, 56 to 62)) {
            assertEquals(S.STATUS_NOERROR, h.write(SsmRequests.readAddresses(List(count) { 0x100 + it % 3 }).toBytes()))
            val (st, m) = h.read(1000)
            assertEquals(S.STATUS_NOERROR, st)
            assertEquals(answerSize, m!!.data.size)
            assertEquals(0xE8.toByte(), m.data[4])
            assertEquals(0, m.rxStatus) // the adapter's echo records are not delivered as ECU data
            assertEquals(S.ERR_TIMEOUT, h.read(50).first) // and nothing else follows
        }
    }

    @Test fun `adapter that drops off USB does not come back on the old connection, a new open works`() {
        // Seen near engine start: the adapter disappears for ~0.3 s and returns as a new USB device.
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        assertEquals(S.STATUS_NOERROR, h.write(readReq))
        assertEquals(S.STATUS_NOERROR, h.read(1000).first)

        ios.last().unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.write(readReq))
        clock.advance(300) // the adapter is back on USB, but as a new device
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.write(readReq)) // the old connection stays dead
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.read(100).first)
        val requestsBefore = ecu.requests.size

        assertEquals(S.STATUS_NOERROR, h.dev.passThruClose(h.d))
        assertEquals(1, ios.size)
        assertEquals(1, ios[0].closed)

        // Opening again takes a new USB connection (a new backend, as a real re-open would).
        val backend2 = OpenPortKLineBackend(UsbBulkIoFactory { FakeOpenPortIo(clock, ecu).also { ios += it } }, clock)
        val h2 = Harness(PassThruDevice(BackendFactory { backend2 }, clock))
        assertEquals(S.STATUS_NOERROR, h2.openConnect())
        h2.passAll()
        assertEquals(S.STATUS_NOERROR, h2.write(readReq))
        val (st, m) = h2.read(1000)
        assertEquals(S.STATUS_NOERROR, st)
        assertEquals(0xE8.toByte(), m!!.data[4])
        assertEquals(2, ios.size)
        assertEquals(requestsBefore + 1, ecu.requests.size) // nothing was sent while the link was gone
        assertEquals(S.STATUS_NOERROR, h2.dev.passThruClose(h2.d))
    }

    @Test fun `pin 16 above 3000 mV refuses the channel and surfaces the reason`() {
        configure = { it.batteryMillivolts = 12_400 }
        assertEquals(S.ERR_FAILED, h.openConnect())
        val err = h.dev.passThruGetLastError()
        assertTrue(err.contains("12400 mV") && err.contains("open:vbatt_too_high"), err)
        assertTrue(ios.flatMap { it.lines }.none { it.startsWith("ato") })
        h.dev.passThruClose(h.d)
        assertEquals(OpenPortCloseAck.ACKED, backend.closeReport!!.all)
        assertTrue(ios.all { it.closed == 1 })
    }

    @Test fun `unreadable pin 16 refuses the channel`() {
        configure = { it.batteryMillivolts = null }
        assertEquals(S.ERR_FAILED, h.openConnect())
        assertTrue(h.dev.passThruGetLastError().contains("unreadable"))
    }

    @Test fun `only ISO9141 4800 with NO_CHECKSUM`() {
        assertEquals(S.ERR_INVALID_FLAGS, h.openConnect(flags = 0))
        val c = IntArray(1)
        assertEquals(S.ERR_INVALID_BAUDRATE, h.dev.passThruConnect(h.d, K, NOCS, 10400, c))
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, h.dev.passThruConnect(h.d, J2534Protocol.ISO15765, 0, 500000, c))
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, h.dev.passThruConnect(h.d, J2534Protocol.ISO14230, NOCS, 10400, c))
        assertTrue(ios.flatMap { it.lines }.none { it.startsWith("ato") })
    }

    private fun setConfig(parameter: Int, value: Int) =
        h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(parameter, value)), null)

    @Test fun `each setting is sent once and only with its one value`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        val settings = { ios.flatMap { it.lines }.filter { it.startsWith("ats") } }
        assertTrue(settings().isEmpty(), "connect alone sets nothing")
        // RomRaider's whole list in one call (LOOPBACK is emulated by the device layer).
        val romRaider = arrayOf(
            SConfig(J2534Config.P1_MAX, 1), SConfig(J2534Config.P3_MIN, 1), SConfig(J2534Config.P4_MIN, 0),
            SConfig(J2534Config.LOOPBACK, 1), SConfig(J2534Config.DATA_BITS, 0), SConfig(J2534Config.PARITY, 0),
        )
        repeat(2) { assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.SET_CONFIG, romRaider, null)) }
        assertEquals(listOf("ats3 7 1", "ats3 10 1", "ats3 12 0", "ats3 32 0", "ats3 22 0"), settings())

        // Any other value is refused without a word to the adapter, and not stored as if it were set.
        assertEquals(S.ERR_INVALID_IOCTL_VALUE, setConfig(J2534Config.P1_MAX, 2))
        assertEquals(S.ERR_INVALID_IOCTL_VALUE, setConfig(J2534Config.P4_MIN, 10))
        val got = arrayOf(SConfig(J2534Config.P4_MIN))
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.GET_CONFIG, got, null))
        assertEquals(0, got[0].value)
        assertEquals(S.ERR_NOT_SUPPORTED, setConfig(J2534Config.P3_MAX, 1))
        assertEquals(5, settings().size)
    }

    @Test fun `a setting the adapter refused or did not answer is not reported as set`() {
        configure = { it.refuseSetting[J2534Config.P1_MAX] = S.ERR_NOT_SUPPORTED; it.silentSetting += J2534Config.P4_MIN }
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        assertEquals(S.ERR_NOT_SUPPORTED, setConfig(J2534Config.P1_MAX, 1))
        assertTrue(backend.usable)
        assertEquals(S.ERR_TIMEOUT, setConfig(J2534Config.P4_MIN, 0))
        assertFalse(backend.usable)
        assertEquals(S.ERR_TIMEOUT, h.write(readReq))
        assertTrue(ios.flatMap { it.lines }.none { it.startsWith("att") }, "nothing after an unanswered command")
        assertEquals("P1_MAX=err1 P4_MIN=noreply", backend.linkFacts().summary().substringBefore(" tx="))
    }

    @Test fun `WAIT_P3_MIN_ONLY is refused and nothing is transmitted`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        val before = ios.flatMap { it.lines }.size
        val n = intArrayOf(1)
        val st = h.dev.passThruWriteMsgs(h.ch, arrayOf(PassThruMsg(K, txFlags = J2534TxFlags.WAIT_P3_MIN_ONLY, data = readReq)), n, 100)
        assertEquals(S.ERR_NOT_SUPPORTED, st)
        assertEquals(0, n[0])
        assertTrue(h.dev.passThruGetLastError().contains("WAIT_P3_MIN_ONLY"))
        assertEquals(before, ios.flatMap { it.lines }.size)
        assertTrue(ecu.requests.isEmpty())
        assertEquals(S.STATUS_NOERROR, h.write(readReq)) // without the flag the same request goes out
    }

    @Test fun `CLEAR_RX drains the product link and reports quiet`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        ios.last().injectKLine(SsmKLine.ecuFrame(byteArrayOf(0xE8.toByte(), 0x11)))
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        assertTrue(backend.clearDrainedBytes > 0)
        assertEquals(S.ERR_TIMEOUT, h.read(100).first)
    }

    @Test fun `CLEAR_RX under continuous traffic reports ERR_FAILED, not success`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        ios.last().chatter = SsmKLine.ecuFrame(byteArrayOf(0xE8.toByte(), 0x11))
        assertEquals(S.ERR_FAILED, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
        assertTrue(h.dev.passThruGetLastError().contains("not quiet"), h.dev.passThruGetLastError())
        ios.last().chatter = null
        assertEquals(S.STATUS_NOERROR, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
    }

    @Test fun `CLEAR_RX after unplug reports device not connected`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        ios.last().unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.dev.passThruIoctl(h.ch, J2534Ioctl.CLEAR_RX_BUFFER, null, null))
    }

    @Test fun `allowlist refusals send nothing to the adapter`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        val before = ios.flatMap { it.lines }.size
        assertEquals(S.ERR_INVALID_MSG, h.write(ssmFrame(0xB0, 0x00, 0x01, 0x00, 0x00)))
        assertEquals(S.ERR_INVALID_MSG, h.write(ssmFrame(0xA0, 0x00, 0x00, 0x01, 0x00, 0x04)))
        assertEquals(S.ERR_INVALID_MSG, h.write(byteArrayOf(0x41, 0x54, 0x5A)))
        assertEquals(before, ios.flatMap { it.lines }.size)
        assertTrue(ecu.requests.isEmpty())
    }

    @Test fun `identify failure at open is surfaced and USB closed`() {
        configure = { it.unplug() }
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.dev.passThruOpen(null, IntArray(1)))
        assertTrue(h.dev.passThruGetLastError().contains("identify:"))
        assertTrue(ios.all { it.closed == 1 })
        assertFalse(h.dev.isOpen)
    }

    @Test fun `unplug mid session gives device not connected and close stays safe`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        h.passAll()
        ios.last().unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.write(readReq))
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, h.read(100).first)
        assertEquals(S.STATUS_NOERROR, h.dev.passThruClose(h.d))
        assertEquals(OpenPortCloseAck.NOT_SENT, backend.closeReport!!.all)
        assertTrue(ios.all { it.closed == 1 })
    }

    @Test fun `adapter refusal of transmit maps to failure`() {
        configure = { it.errorFor = "att3" to 7 }
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        assertEquals(S.ERR_FAILED, h.write(readReq))
        assertTrue(h.dev.passThruGetLastError().contains("refused by adapter"))
    }

    @Test fun `disconnect then reconnect opens the channel again`() {
        assertEquals(S.STATUS_NOERROR, h.openConnect())
        assertEquals(S.STATUS_NOERROR, h.dev.passThruDisconnect(h.ch))
        assertEquals("atc3", ios.single().lines.last().substringBefore(' '))
        val c = IntArray(1)
        assertEquals(S.STATUS_NOERROR, h.dev.passThruConnect(h.d, K, NOCS, 4800, c))
        assertEquals(2, ios.single().lines.count { it.startsWith("ato3") })
        assertEquals(3, ios.single().lines.count { it.startsWith("atr 16") }, "the voltage is read before every channel open")
        h.dev.passThruClose(h.d)
        assertTrue(backend.closeReport!!.confirmed)
        assertTrue(ios.all { it.closed == 1 })
    }

    // ---- byte stream mode, the app's ------------------------------------------------------

    private class Permission(override var isRevoked: Boolean = false) : VehicleOpenAuthorization

    @Test fun `on a vehicle every product read passes, a write never, and after a revocation only stop reads`() {
        val ios = mutableListOf<FakeOpenPortIo>()
        val b = OpenPortKLineBackend({ FakeOpenPortIo(clock, ecu).also { it.batteryMillivolts = 12_400; ios += it } }, clock,
            mode = OpenPortKLineBackend.Mode.BYTE_STREAM)
        val permission = Permission()
        b.vehicle = permission
        val v = Harness(PassThruDevice(BackendFactory { b }, clock))
        assertEquals(S.STATUS_NOERROR, v.openConnect())
        v.passAll()
        assertEquals(S.STATUS_NOERROR, v.write(ssmFrame(0xA0, 0x00, 0x00, 0x01, 0x00, 0x04)))
        val continuous = SsmRequests.readAddresses(listOf(0x100, 0x101), continuous = true).toBytes()
        assertEquals(S.STATUS_NOERROR, v.write(continuous))
        assertEquals(S.ERR_INVALID_MSG, v.write(ssmFrame(0xB8, 0x00, 0x00, 0x60, 0x40)), "clearing is not part of the API")
        permission.isRevoked = true
        assertEquals(S.ERR_FAILED, v.write(continuous))
        val stop = SsmRequests.readAddresses(listOf(0x100)).toBytes()
        assertEquals(listOf(S.STATUS_NOERROR, S.STATUS_NOERROR, S.STATUS_NOERROR, S.ERR_FAILED), List(4) { v.write(stop) })
        assertEquals(S.STATUS_NOERROR, v.dev.passThruDisconnect(v.ch))
        assertEquals(S.ERR_FAILED, v.dev.passThruConnect(v.d, K, NOCS, 4800, IntArray(1)), "revoked: not opened again")
        assertEquals(1, ios.single().lines.count { it.startsWith("ato3") })
        v.dev.passThruClose(v.d)
    }
}
