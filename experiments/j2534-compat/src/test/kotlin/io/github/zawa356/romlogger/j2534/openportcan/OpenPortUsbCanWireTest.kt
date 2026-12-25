package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseAck
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol.CAN
import io.github.zawa356.romlogger.j2534.api.J2534Protocol.ISO15765
import io.github.zawa356.romlogger.j2534.api.J2534Protocol.ISO9141
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanUsb.Companion.record
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire.Mode
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)
private fun status(block: () -> Unit): Int = assertFailsWith<J2534Exception> { block() }.status

private val ID_MASK = bytes(0xFF, 0xFF, 0xFF, 0xFF)
private val ZERO = ByteArray(4)

/** The wire against the byte-stream fake (which has a bus and an ECU behind it). SYNTHETIC. */
class OpenPortUsbCanWireTest {
    private val bus = VirtualCanBus()
    private val ecu = VirtualObd2Ecu(bus)
    private var battery: Int? = 130
    private val wires = mutableListOf<OpenPortUsbCanWire>()

    @After
    fun tearDown() {
        wires.forEach { it.close() }
        ecu.close()
    }

    private fun usb(numbers: Boolean = true, packet: Int = 64, join: Boolean = false, partBytes: Int = 6) = FakeOpenPortCanUsb(
        FakeOpenPortCanAdapter(bus, options = FakeOpenPortCanAdapter.Options(partDataBytes = partBytes, nCrMicros = 150_000L, batteryMillivolts = battery)),
        numbers, packet, join,
    )

    private fun wire(usb: FakeOpenPortCanUsb, mode: Mode = Mode.READ_ONLY_REQUESTS) =
        OpenPortUsbCanWire(usb, SystemClock, mode, timeouts = OpenPortTimeouts(identifyMs = 200, commandMs = 200, transmitGraceMs = 200, readSliceMs = 5)).also { wires += it }

    private fun OpenPortUsbCanWire.iso(): OpenPortUsbCanWire = apply {
        open()
        openChannel(ISO15765, 0, 500_000)
        startFilter(ISO15765, J2534Filter.FLOW_CONTROL_FILTER, 0x40, ID_MASK, J2534CanData.build(0x7E8), J2534CanData.build(0x7E0))
    }

    private fun OpenPortUsbCanWire.ask(vararg request: Int): OpenPortCanRecord? {
        transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(*request)), 500)
        repeat(20) { val r = poll(ISO15765, 200); if (r == null || r.kind == Kind.MESSAGE_END) return r }
        return null
    }

    @Test fun `exact host lines of a session`() {
        val usb = usb()
        val w = wire(usb)
        assertTrue(w.open().startsWith("fake-openport-can"))
        w.openChannel(CAN, 0, 250_000)
        val id = w.startFilter(CAN, J2534Filter.PASS_FILTER, 0, ZERO, ZERO, null)
        w.stopFilter(CAN, id)
        w.closeChannel(CAN)
        w.openChannel(ISO15765, 0, 500_000)
        w.setConfig(ISO15765, 31, 10)
        assertEquals(10, w.readConfig(ISO15765, 31))
        w.startFilter(ISO15765, J2534Filter.FLOW_CONTROL_FILTER, 0x40, ID_MASK, J2534CanData.build(0x7E8), J2534CanData.build(0x7E0))
        w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 250)
        w.close()
        assertEquals(
            listOf(
                "ati", "atr 16 256", "ata 257", "atr 16 258", "ato5 0 250000 0 259", "atf5 1 0 4 260", "atk5 $id 261", "atc5 262",
                "atr 16 263", "ato6 0 500000 0 264", "ats6 31 10", "atg6 31 265", "atf6 3 64 4 266", "atr 16 267", "att6 6 64 250000 268", "atc6 269", "ata 270",
            ),
            usb.lines,
        )
        assertEquals(mapOf("atc6" to OpenPortCloseAck.ACKED, "ata" to OpenPortCloseAck.ACKED), w.closeReport)
        assertTrue(w.diagnostics().adapterNumbersReplies)
    }

    @Test fun `any USB packet boundary gives the same multi-record message`() {
        for (numbers in listOf(true, false)) for (packet in listOf(1, 2, 3, 5, 7, 64)) for (join in listOf(false, true)) {
            val w = wire(usb(numbers, packet, join)).iso()
            val r = assertNotNull(w.ask(0x09, 0x02), "numbers=$numbers packet=$packet join=$join")
            assertEquals(0x7E8, J2534CanData.readId(r.data))
            assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, String(J2534CanData.payload(r.data).copyOfRange(3, 20), Charsets.US_ASCII))
            val d = w.diagnostics()
            assertEquals(0L, d.noiseBytes)
            assertEquals(0, d.incompleteMessages)
            assertEquals(numbers, d.adapterNumbersReplies)
            w.close()
        }
    }

    @Test fun `Obd2Client reads end to end and unsupported stays missing`() {
        val backend = OpenPortCanBackendCandidate.overUsb(wire(usb(packet = 7, join = true)))
        backend.open()
        val ch = backend.connect(ISO15765, 0, 500_000)
        assertEquals(S.STATUS_NOERROR, BackendChannelObd2Transport.installFilter(ch))
        val client = Obd2Client(BackendChannelObd2Transport(ch), responseTimeoutMs = 500)
        assertTrue(0x0C in assertIs<Obd2Result.Ok<Set<Int>>>(client.supportedPids()).value)
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(client.readVin()).value)
        assertFalse(client.readPid(0x0B) is Obd2Result.Ok<*>)
        backend.close()
    }

    @Test fun `no-transmit mode writes no byte for a transmit and the link stays usable`() {
        val usb = usb()
        val w = wire(usb, Mode.NO_TRANSMIT).iso()
        w.openChannel(CAN, 0, 500_000)
        val before = usb.bytesWritten
        assertEquals(S.ERR_INVALID_MSG, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 500) })
        assertEquals(S.ERR_INVALID_MSG, status { w.transmit(CAN, 0, J2534CanData.build(0x7DF, bytes(2, 1, 0x0C)), 500) })
        assertEquals(before, usb.bytesWritten)
        assertTrue(w.usable)
        assertEquals(130, w.readBatteryMillivolts())
        w.close()
        assertTrue(usb.lines.none { it.startsWith("att") })
        assertTrue(bus.traceFrames().isEmpty())
    }

    @Test fun `vehicle voltage or unreadable voltage opens no channel`() {
        for (mv in listOf(3_001, 12_400, null)) {
            battery = mv
            val usb = usb()
            val w = wire(usb)
            w.open()
            assertEquals(S.ERR_FAILED, status { w.openChannel(ISO15765, 0, 500_000) })
            assertEquals(mv != null, w.vehicleSuspected)
            assertTrue(usb.lines.none { it.startsWith("ato") })
        }
        battery = 3_000
        wire(usb()).iso()
    }

    @Test fun `vehicle plugged in after the channel was opened - nothing is sent and every channel is closed`() {
        for (mv in listOf(3_001, 12_400, null)) {
            battery = 130
            val usb = usb()
            val w = wire(usb).iso()
            w.openChannel(CAN, 0, 500_000)
            assertNotNull(w.ask(0x01, 0x0C))
            val sentBefore = usb.lines.count { it.startsWith("att") }
            usb.pin16 = { mv }
            assertEquals(S.ERR_FAILED, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 200) })
            assertEquals(sentBefore, usb.lines.count { it.startsWith("att") }, "mv=$mv")
            assertTrue(usb.adapter.openChannelProtocols.isEmpty(), "channels closed in the adapter")
            assertEquals(mv != null, w.vehicleSuspected)
            assertEquals(S.ERR_INVALID_CHANNEL_ID, status { w.poll(ISO15765, 0) })
            w.close()
            assertEquals(setOf("atc6", "atc5", "ata"), w.closeReport.keys)
        }
    }

    @Test fun `any reading above the limit closes open channels, also without a transmit`() {
        val usb = usb()
        val w = wire(usb, Mode.NO_TRANSMIT).iso()
        usb.pin16 = { 12_400 }
        assertEquals(12_400, w.readBatteryMillivolts())
        assertTrue(usb.adapter.openChannelProtocols.isEmpty())
        assertTrue(w.vehicleSuspected)
        usb.pin16 = { 130 }
        val second = wire(usb()).iso()
        assertFalse(second.vehicleSuspected)
    }

    @Test fun `unanswered voltage reading sends no message and still tries to close the channel`() {
        val usb = usb()
        val w = wire(usb).iso()
        usb.silentFor = "atr"
        assertEquals(S.ERR_TIMEOUT, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 200) })
        assertTrue(usb.lines.none { it.startsWith("att") })
        assertTrue(usb.adapter.openChannelProtocols.isEmpty())
        assertFalse(w.usable)
    }

    @Test fun `close and other callers get in between the slices of a long poll`() {
        val w = OpenPortUsbCanWire(usb(), SystemClock, Mode.READ_ONLY_REQUESTS).also { wires += it }.iso() // default 50 ms slices
        val started = java.util.concurrent.CountDownLatch(1)
        var pollStatus: Int? = null
        val poller = Thread {
            started.countDown()
            pollStatus = try { w.poll(ISO15765, 5_000); null } catch (e: J2534Exception) { e.status }
        }
        poller.start()
        started.await()
        fun elapsedMs(block: () -> Unit): Long { val t0 = System.nanoTime(); block(); return (System.nanoTime() - t0) / 1_000_000 }
        Thread.sleep(100)
        repeat(5) { val ms = elapsedMs { assertEquals(130, w.readBatteryMillivolts()) }; assertTrue(ms < 500, "other caller waited $ms ms") }
        val ms = elapsedMs { w.close() }
        assertTrue(ms < 500, "close waited $ms ms")
        poller.join(1_000)
        assertFalse(poller.isAlive)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, pollStatus)
    }

    @Test fun `unlisted bit rate, protocol and setting never reach the adapter`() {
        val usb = usb()
        val w = wire(usb).iso()
        val before = usb.bytesWritten
        assertEquals(S.ERR_INVALID_BAUDRATE, status { w.openChannel(CAN, 0, 125_000) })
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, status { w.openChannel(ISO9141, 0, 500_000) })
        assertEquals(S.ERR_NOT_SUPPORTED, status { w.setConfig(ISO15765, 3, 1) })
        assertEquals(S.ERR_INVALID_IOCTL_VALUE, status { w.setConfig(ISO15765, 30, 256) })
        assertEquals(S.ERR_INVALID_MSG, status { w.startFilter(ISO15765, J2534Filter.FLOW_CONTROL_FILTER, 0, ByteArray(5), ByteArray(5), ByteArray(5)) })
        assertEquals(before, usb.bytesWritten)
    }

    @Test fun `records between command and reply are kept, noise is skipped and counted`() {
        val usb = usb(join = true)
        val w = wire(usb)
        w.open()
        w.openChannel(CAN, 0, 500_000)
        // The data of the frame looks like a reply; before it line noise, after it a K-line leftover.
        val frame = J2534CanData.build(0x123, ascii("aro\r\n"))
        usb.beforeNextReply = bytes(0x00, 0x61, 0xFF) + record(CAN, 0x00, 77, frame) + bytes(0x61, 0x72, 0x33, 0x03, 0x00, 0x61, 0x72)
        assertEquals(130, w.readBatteryMillivolts())
        val r = assertNotNull(w.poll(CAN, 0))
        assertEquals(Kind.RAW_FRAME, r.kind)
        assertEquals(77L, r.timestampUs)
        assertContentEquals(frame, r.data)
        assertEquals(3L, w.diagnostics().noiseBytes)
        assertEquals(1, w.diagnostics().foreignRecords)
    }

    @Test fun `adapter errors keep the link, second open of a protocol is the adapter's error 20`() {
        val usb = usb()
        val w = wire(usb).iso()
        assertEquals(S.ERR_CHANNEL_IN_USE, status { w.openChannel(ISO15765, 0, 500_000) })
        assertEquals(2, usb.lines.count { it.startsWith("ato6") }, "the second ato really was sent")
        assertEquals(S.ERR_INVALID_FILTER_ID, status { w.stopFilter(ISO15765, 99) })
        usb.refuseNext = "att" to S.ERR_TIMEOUT
        assertEquals(S.ERR_TIMEOUT, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 100) })
        usb.refuseNext = "atr" to 119 // outside the J2534 range
        assertNull(w.readBatteryMillivolts())
        assertTrue(w.usable)
        assertNotNull(w.ask(0x01, 0x0C))
    }

    @Test fun `unanswered command stops everything but cleanup, reopening recovers`() {
        val usb = usb()
        val w = wire(usb).iso()
        usb.silentFor = "atr"
        assertEquals(S.ERR_TIMEOUT, status { w.readBatteryMillivolts() })
        usb.silentFor = null
        assertFalse(w.usable)
        val before = usb.bytesWritten
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 100) })
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.openChannel(CAN, 0, 500_000) })
        assertEquals(before, usb.bytesWritten)
        w.close()
        assertEquals(setOf(OpenPortCloseAck.UNCONFIRMED), w.closeReport.values.toSet())
        assertNotNull(w.iso().ask(0x01, 0x0C))
    }

    @Test fun `partial USB write ends the link without another byte`() {
        val usb = usb()
        val w = wire(usb).iso()
        usb.truncateNextWrite = 10
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 100) })
        val before = usb.bytesWritten
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.readBatteryMillivolts() })
        w.close()
        assertEquals(before, usb.bytesWritten)
        assertEquals(setOf(OpenPortCloseAck.NOT_SENT), w.closeReport.values.toSet())
        assertTrue(ecu.requests.isEmpty())
    }

    @Test fun `vanished adapter, then a new one on the same wire`() {
        val adapters = ArrayDeque(listOf(usb(), usb()))
        val first = adapters.first()
        val w = OpenPortUsbCanWire({ adapters.removeFirst().open() }, SystemClock, Mode.READ_ONLY_REQUESTS).also { wires += it }
        w.iso()
        first.adapter.unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.poll(ISO15765, 20) })
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.poll(ISO15765, 20) })
        assertFalse(w.usable)
        w.close()
        w.close()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { w.poll(ISO15765, 0) })
        assertNotNull(w.iso().ask(0x01, 0x0C))
    }

    @Test fun `raw CAN delivers frames of the bus, nothing without a filter`() {
        val w = wire(usb())
        w.open()
        w.openChannel(CAN, 0, 500_000)
        val node = bus.attach("node")
        node.send(CanFrame.std(0x321, 1, 2, 3))
        assertNull(w.poll(CAN, 30))
        w.startFilter(CAN, J2534Filter.PASS_FILTER, 0, ZERO, ZERO, null)
        node.send(CanFrame.std(0x321, 1, 2, 3))
        assertContentEquals(J2534CanData.build(0x321, bytes(1, 2, 3)), assertNotNull(w.poll(CAN, 300)).data)
        node.close()
    }
}

/** Reply matching and record handling on scripted streams with a virtual clock. SYNTHETIC. */
class OpenPortUsbCanWireStreamTest {
    private val clock = VirtualClock()

    /** Answers each command line plausibly, or with [override] (null = silence); [rx] is what the host reads next. */
    private inner class Scripted(var numbered: Boolean = true) : UsbBulkIo {
        val lines = mutableListOf<String>()
        val rx = ArrayDeque<ByteArray>()
        var override: ((String) -> String?)? = null
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
            val line = String(bytes, Charsets.ISO_8859_1).substringBefore("\r\n")
            if (line.isEmpty()) return bytes.size
            lines += line
            val n = if (numbered && !line.startsWith("ats") && line != "ati") " " + line.substringAfterLast(' ') else ""
            val o = override
            val text = if (o != null) o(line) else when {
                line == "ati" -> "ari main code version : 1.17.4877"
                line.startsWith("atr") -> "arr 16 130$n"
                line.startsWith("atf") -> "arf${line[3]} 0$n"
                else -> "aro$n"
            }
            if (text != null) rx.addLast(ascii("$text\r\n"))
            return bytes.size
        }
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
            val b = rx.removeFirstOrNull() ?: run { clock.sleep(timeoutMs.toLong()); return 0 }
            b.copyInto(buffer)
            return b.size
        }
        override fun close() {}
    }

    private val io = Scripted()
    private val wire = OpenPortUsbCanWire({ io }, clock, Mode.READ_ONLY_REQUESTS)
    private fun openIso() { wire.open(); wire.openChannel(ISO15765, 0, 500_000) }
    private fun iso(status: Int, us: Long, vararg data: Int, id: Int = 0x7E8) = record(ISO15765, status, us, J2534CanData.build(id, bytes(*data)))

    /** Everything the wire delivers for [records], as "KIND:payload hex". */
    private fun deliver(vararg records: ByteArray): List<String> {
        records.forEach { io.rx.addLast(it) }
        return generateSequence { wire.poll(ISO15765, 200) }
            .map { r -> "${r.kind}:" + J2534CanData.payload(r.data).joinToString("") { "%02X".format(it) } }.toList()
    }

    @Test fun `late reply of another number is not taken`() {
        wire.open()
        io.override = { line ->
            io.rx.addLast(ascii("arr 16 12400 ${line.substringAfterLast(' ').toInt() - 1}\r\n"))
            io.rx.addLast(ascii("arr 16 12400\r\n")) // the adapter numbers its replies: this is nobody's
            "arr 16 140 ${line.substringAfterLast(' ')}"
        }
        assertEquals(140, wire.readBatteryMillivolts())
        assertEquals(2, wire.diagnostics().strayReplies)
    }

    @Test fun `replies waiting before a command are dropped on an adapter without numbers`() {
        io.numbered = false
        wire.open()
        io.rx.addLast(ascii("arr 16 130\r\n")) // late answer of something earlier
        io.override = { "arr 16 12400" }
        assertEquals(12_400, wire.readBatteryMillivolts())
        assertEquals(1, wire.diagnostics().staleRepliesDropped)
        assertFalse(wire.diagnostics().adapterNumbersReplies)
    }

    @Test fun `replies of the wrong shape are not guessed at`() {
        openIso()
        for (bad in listOf("arr 12 130 %s", "arr 16 %s", "arr 16 1 2 %s", "arg6 31 5 %s", "arx %s")) {
            io.override = { bad.format(it.substringAfterLast(' ')) }
            assertEquals(S.ERR_TIMEOUT, status { wire.readBatteryMillivolts() }, bad)
            wire.close()
            io.override = null
            openIso()
        }
        io.override = { "arg6 30 5 ${it.substringAfterLast(' ')}" } // another parameter
        assertEquals(S.ERR_TIMEOUT, status { wire.readConfig(ISO15765, 31) })
    }

    @Test fun `an unanswered transmit waits for its budget and grace`() {
        openIso()
        io.override = { if (it.startsWith("atr")) "arr 16 130 ${it.substringAfterLast(' ')}" else null }
        val t0 = clock.nowMs()
        assertEquals(S.ERR_TIMEOUT, status { wire.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 700) })
        assertTrue(clock.nowMs() - t0 in 1_200..1_300, "${clock.nowMs() - t0}")
    }

    @Test fun `segmented message, single frame and transmit notice`() {
        openIso()
        val part1 = IntArray(69) { it + 1 }
        val hex = part1.joinToString("") { "%02X".format(it) }
        assertEquals(listOf("TX_DONE:", "MESSAGE_START:", "MESSAGE_END:${hex}AABB", "MESSAGE_END:410C1AF8"), deliver(
            iso(0x10, 1, id = 0x7E0), iso(0x80, 10), iso(0x00, 20, *part1), iso(0x40, 30, 0xAA, 0xBB), iso(0x40, 40, 0x41, 0x0C, 0x1A, 0xF8),
        ))
    }

    @Test fun `two ECUs answering at once are not mixed`() {
        openIso()
        val a = IntArray(8) { 0xA0 + it }
        assertEquals(listOf("MESSAGE_START:", "MESSAGE_END:410C1AF8", "MESSAGE_END:A0A1A2A3A4A5A6A7A8"), deliver(
            iso(0x80, 1), iso(0x00, 2, *a), iso(0x40, 3, 0x41, 0x0C, 0x1A, 0xF8, id = 0x7E9), iso(0x40, 4, 0xA8),
        ))
    }

    @Test fun `pieces that may not belong together give no value`() {
        openIso()
        val eight = IntArray(8) { it }
        // beginning missing: a data piece or a long end without a start notice
        assertEquals(emptyList(), deliver(iso(0x00, 1, *eight), iso(0x40, 2, *eight)))
        // a piece with an unknown status leaves a hole; the tail must not pass for a message
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 10), iso(0x00, 11, *eight), iso(0x08, 12, 1), iso(0x40, 13, 0x41, 0x0C)))
        // the message stalled for more than two seconds of adapter time; a later single frame is itself
        assertEquals(listOf("MESSAGE_START:", "MESSAGE_END:410D00"), deliver(iso(0x80, 20), iso(0x00, 21, *eight), iso(0x40, 3_000_000, 0x41, 0x0D, 0x00)))
        // started, then an end too short for a segmented message: a data record is missing
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 6_000_000), iso(0x40, 6_000_100, 0x41, 0x0D, 0x01)))
        assertEquals(3, wire.diagnostics().incompleteMessages)
    }

    @Test fun `a new request gives up the unfinished answer of the previous one`() {
        openIso()
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 1), iso(0x00, 2, *IntArray(20))))
        wire.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 100)
        assertEquals(listOf("MESSAGE_END:410C1AF8"), deliver(iso(0x40, 3, 0x41, 0x0C), iso(0x40, 4, 0x41, 0x0C, 0x1A, 0xF8)))
    }

    /** Tail of a synthetic service 09 answer whose last bytes look like rpm (41 0C …). */
    private val tail = intArrayOf(0x41, 0x0C, 0x30, 0x31)
    private fun ask() = wire.transmit(ISO15765, 0x40, J2534CanData.build(0x7E0, bytes(1, 0x0C)), 100)

    @Test fun `tail of an answer given up before its data came is not a single frame`() {
        openIso()
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 1)))
        ask()
        assertEquals(emptyList(), deliver(iso(0x00, 2, *IntArray(69)), iso(0x40, 3, *tail)))
        assertEquals(listOf("MESSAGE_END:410C1AF8"), deliver(iso(0x40, 4, 0x41, 0x0C, 0x1A, 0xF8)), "the real answer follows")
    }

    @Test fun `tail is not a single frame when the start record or the data record is lost`() {
        openIso()
        assertEquals(emptyList(), deliver(iso(0x00, 1, *IntArray(69)), iso(0x40, 2, *tail)))
        assertEquals(emptyList(), deliver(iso(0x04, 3, 1, 2, 3), iso(0x40, 4, *tail)), "orphan with an unknown status")
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 5), iso(0x40, 6, *tail)))
        assertEquals(listOf("MESSAGE_START:"), deliver(iso(0x80, 7)))
        ask()
        assertEquals(emptyList(), deliver(iso(0x40, 8, *tail)))
    }

    @Test fun `a given up answer costs at most one later answer and only for two seconds`() {
        openIso()
        val single = intArrayOf(0x41, 0x0C, 0x1A, 0xF8)
        deliver(iso(0x80, 1_000))
        ask()
        assertEquals(listOf("MESSAGE_END:410C1AF8"), deliver(iso(0x40, 2_000, *single), iso(0x40, 3_000, *single)))
        deliver(iso(0x80, 10_000))
        ask()
        assertEquals(listOf("MESSAGE_END:410C1AF8"), deliver(iso(0x40, 2_010_001, *single)))
        // the bound also holds across the wrap of the 32-bit adapter time
        deliver(iso(0x00, 0xFFFF_FFF0L, 1))
        assertEquals(emptyList(), deliver(iso(0x40, 5, *single)))
        // other ECUs are not affected
        deliver(iso(0x00, 100, 1))
        assertEquals(listOf("MESSAGE_END:410C1AF8"), deliver(iso(0x40, 101, *single, id = 0x7E9)))
    }

    @Test fun `29-bit flag, echoes and records of closed channels`() {
        openIso()
        io.rx.addLast(iso(0x42, 0xFFFF_FFFFL, 0x41, 0x0D, 0x05, id = 0x18DAF110))
        val r = assertNotNull(wire.poll(ISO15765, 10))
        assertTrue(r.extendedId)
        assertEquals(0xFFFF_FFFFL, r.timestampUs)
        assertEquals(emptyList(), deliver(iso(0x20, 1, 1, 2), record(CAN, 0, 1, J2534CanData.build(0x7E8, bytes(1)))))
        val d = wire.diagnostics()
        assertEquals(mapOf("6/20" to 1), d.droppedRecords)
        assertEquals(1, d.foreignRecords)
    }

    @Test fun `impossible record lengths are noise, the next reply is still found`() {
        wire.open()
        wire.openChannel(CAN, 0, 500_000)
        // a raw CAN record can hold 8 data bytes at most; 0x40 would swallow the reply
        io.rx.addLast(bytes(0x61, 0x72, 0x35, 0x40, 0x00))
        assertEquals(130, wire.readBatteryMillivolts())
        assertEquals(5L, wire.diagnostics().noiseBytes)
    }

    @Test fun `USB open failure and silent adapter leave the wire closed`() {
        val broken = OpenPortUsbCanWire({ throw java.io.IOException("claimInterface failed") }, clock)
        val e = assertFailsWith<J2534Exception> { broken.open() }
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, e.status)
        assertTrue(e.message!!.contains("claimInterface failed"))
        io.override = { null }
        assertEquals(S.ERR_TIMEOUT, status { wire.open() })
        assertFalse(wire.usable)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { wire.readBatteryMillivolts() })
        io.override = null
        openIso()
        assertTrue(wire.usable)
    }
}
