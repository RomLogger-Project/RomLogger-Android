package io.github.zawa356.romlogger.j2534.ssm

import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.kline.FakeOpenPortIo
import io.github.zawa356.romlogger.j2534.kline.OpenPortKLineBackend
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu.Fault
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val RPM = SsmParameterAddress.contiguous("rpm", 0x100, 2) { b -> (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0 }
private val COOLANT = SsmParameterAddress.contiguous("coolant", 0x102, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 }
private val THROTTLE = SsmParameterAddress.contiguous("throttle", 0x103, 1) { b -> (b[0].toInt() and 0xFF) / 2.55 }
private val UNSUPPORTED = SsmParameterAddress.contiguous("ghost", 0x7777, 1) { b -> b[0].toDouble() }
private val UNDECODABLE = SsmParameterAddress.contiguous("nan", 0x200, 1) { null }
private val FILLER = (0 until 4).map { i -> SsmParameterAddress.contiguous("f$i", 0x200 + i, 1) { b -> b[0].toDouble() } }

class SsmOverJ2534Test {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val backend = VirtualKLineBackend(ecu, clock, clock)
    private val device = PassThruDevice(BackendFactory { backend }, clock)
    private var lastChannel = -1
    private val api: PassThruApi = object : PassThruApi by device {
        override fun passThruConnect(deviceId: Int, protocolId: Int, flags: Int, baudRate: Int, channelId: IntArray): Int =
            device.passThruConnect(deviceId, protocolId, flags, baudRate, channelId).also { lastChannel = channelId[0] }
    }

    private fun client(opts: SsmOverJ2534.Options = SsmOverJ2534.Options()) =
        SsmOverJ2534(api, clock, opts).also { assertEquals(S.STATUS_NOERROR, it.open()) }

    @Test fun `init and read reproduce the product flow`() {
        val c = client()
        val init = assertIs<SsmJ2534Init.Ok>(c.init())
        assertEquals("005E5E5E5E", init.response.romIdHex())
        val poll = c.read(listOf(RPM, COOLANT, THROTTLE))
        assertEquals(2000.0, poll.of("rpm")!!.value)
        assertEquals(85.0, poll.of("coolant")!!.value)
        assertEquals(20.0, poll.of("throttle")!!.value!!, 0.01)
        assertTrue(poll.errors.isEmpty())
        assertTrue(c.echoesSkipped >= 2, "loopback echoes skipped")
        assertTrue(c.notes.isEmpty())
        c.close(); c.close()
        assertEquals(1, backend.closeCalls)
        assertFalse(device.isOpen)
    }

    private val failingClear = object : PassThruApi by api {
        override fun passThruIoctl(id: Int, ioctlId: Int, input: Any?, output: Any?): Int =
            if (ioctlId == J2534Ioctl.CLEAR_RX_BUFFER) S.ERR_FAILED else api.passThruIoctl(id, ioctlId, input, output)
    }

    @Test fun `failing CLEAR_RX_BUFFER forces a resync before every request`() {
        val c = SsmOverJ2534(failingClear, clock).also { assertEquals(S.STATUS_NOERROR, it.open()) }
        assertIs<SsmJ2534Init.Ok>(c.init())
        assertEquals(2000.0, c.read(listOf(RPM)).of("rpm")!!.value)
        assertEquals(1, c.notes.count { it.startsWith("CLEAR_RX_BUFFER returned ERR_FAILED") }, "${c.notes}")
        assertEquals(2, c.resyncSuccesses)
        // Every request (init, read) was preceded by an init marker after a quiet drain.
        assertEquals(listOf(0xBF, 0xBF, 0xBF, 0xA8), ecu.requests.map { it[4].toInt() and 0xFF })
        c.close()
    }

    @Test fun `failing CLEAR_RX_BUFFER with no way to resync fails closed and sends no read`() {
        val c = SsmOverJ2534(failingClear, clock).also { assertEquals(S.STATUS_NOERROR, it.open()) }
        ecu.inject(Fault.NO_REPLY) // the resync marker gets no answer
        val p = c.read(listOf(RPM, COOLANT))
        assertTrue(p.values.all { it.value == null && it.missingReason == SsmJ2534MissingReasons.SYNC_UNCERTAIN }, p.toString())
        assertTrue(ecu.requests.none { it[4] == 0xA8.toByte() }, "no read request may be sent while sync is uncertain")
        assertTrue(c.syncUncertain)
        // Next cycle: resync succeeds and values come back.
        val q = c.read(listOf(RPM, COOLANT))
        assertEquals(2000.0, q.of("rpm")!!.value)
        assertEquals(85.0, q.of("coolant")!!.value)
        c.close()
    }

    @Test fun `same values as product SsmReader on the same synthetic ECU`() {
        val params = listOf(RPM, COOLANT, THROTTLE) + FILLER
        val reader = SsmReader(ecu.vehicleTransport(), clock)
        assertIs<SsmOutcome.Ok<*>>(reader.init())
        val product = reader.poll(reader.plan(params))
        val c = client()
        val j = c.read(params)
        assertIs<SsmJ2534Init.Ok>(c.init())
        assertEquals(product.values.associate { it.parameterId to it.value }, j.values.associate { it.parameterId to it.value })
        assertTrue(product.missing.isEmpty())
        // The ECU saw byte-identical requests from both paths.
        val readReqs = ecu.requests.filter { it[4] == 0xA8.toByte() }
        assertContentEquals(readReqs[0], readReqs[1])
    }

    @Test fun `batched requests split like the product reader`() {
        val c = client(SsmOverJ2534.Options(maxAddressesPerRequest = 3))
        val poll = c.read(listOf(RPM, COOLANT, THROTTLE) + FILLER)
        assertTrue(poll.values.all { it.value != null })
        assertEquals(3, ecu.requests.count { it[4] == 0xA8.toByte() }) // [rpm,coolant] [throttle,f0,f1] [f2,f3]
    }

    @Test fun `persistent silence is communication failure, never zero`() {
        val c = client()
        ecu.inject(Fault.NO_REPLY, Fault.NO_REPLY, Fault.NO_REPLY, Fault.NO_REPLY)
        val poll = c.read(listOf(RPM, COOLANT))
        assertTrue(poll.values.all { it.value == null && it.missingReason == SsmMissingReasons.NO_RESPONSE }, poll.toString())
        assertEquals(2, ecu.requests.size) // batch + one probe, then stop probing
    }

    @Test fun `unsupported address distinguished from link failure`() {
        val c = client()
        val poll = c.read(listOf(RPM, UNSUPPORTED, COOLANT))
        assertEquals(2000.0, poll.of("rpm")!!.value)
        assertEquals(85.0, poll.of("coolant")!!.value)
        assertNull(poll.of("ghost")!!.value)
        assertEquals(SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS, poll.of("ghost")!!.missingReason)
    }

    @Test fun `without probing silence stays a communication failure`() {
        val c = client(SsmOverJ2534.Options(probeSilentParameters = false))
        val poll = c.read(listOf(RPM, UNSUPPORTED))
        assertTrue(poll.values.all { it.missingReason == SsmMissingReasons.NO_RESPONSE })
    }

    @Test fun `wrong length and unexpected code are sync uncertain and recovered by resync`() {
        val c = client()
        ecu.inject(Fault.WRONG_LENGTH)
        assertTrue(c.read(listOf(RPM, COOLANT)).values.all { it.missingReason == SsmJ2534MissingReasons.SYNC_UNCERTAIN })
        assertTrue(c.syncUncertain)
        assertEquals(2000.0, c.read(listOf(RPM)).of("rpm")!!.value) // resync, then read
        assertFalse(c.syncUncertain)
        ecu.inject(Fault.UNEXPECTED_CODE)
        val p = c.read(listOf(RPM))
        assertEquals(SsmJ2534MissingReasons.SYNC_UNCERTAIN, p.of("rpm")!!.missingReason)
        assertTrue(p.errors.single().contains("UNEXPECTED_RESPONSE"))
    }

    @Test fun `bad checksum short frame and corrupt header recover on probe or fail as no response`() {
        val c = client()
        for (f in listOf(Fault.BAD_CHECKSUM, Fault.SHORT_FRAME, Fault.CORRUPT_HEADER)) {
            assertEquals(2000.0, c.read(listOf(RPM)).of("rpm")!!.value) // re-sync after the previous round
            ecu.inject(f) // one-off: the probe re-read (after a resync) succeeds
            assertTrue(c.read(listOf(RPM, COOLANT)).values.all { it.value != null }, f.name)
            ecu.inject(f) // single parameter: nothing else answered, so no probe
            assertEquals(SsmMissingReasons.NO_RESPONSE, c.read(listOf(RPM)).of("rpm")!!.missingReason, f.name)
        }
    }

    @Test fun `garbage and split delivery are tolerated`() {
        val c = client()
        ecu.inject(Fault.GARBAGE_PREFIX)
        assertEquals(2000.0, c.read(listOf(RPM)).of("rpm")!!.value)
        ecu.inject(Fault.SPLIT_DELIVERY)
        assertEquals(2000.0, c.read(listOf(RPM)).of("rpm")!!.value)
    }

    @Test fun `decode failure is reported per parameter`() {
        val p = client().read(listOf(RPM, UNDECODABLE))
        assertEquals(2000.0, p.of("rpm")!!.value)
        assertEquals(SsmMissingReasons.DECODE_FAILED, p.of("nan")!!.missingReason)
    }

    @Test fun `disconnect mid cycle marks later chunks not read and close stays clean`() {
        val c = client(SsmOverJ2534.Options(maxAddressesPerRequest = 2))
        ecu.inject(Fault.DISCONNECT)
        val p = c.read(listOf(RPM, COOLANT, THROTTLE))
        assertEquals(SsmMissingReasons.NO_RESPONSE, p.of("rpm")!!.missingReason)
        assertEquals(SsmJ2534MissingReasons.NOT_READ, p.of("coolant")!!.missingReason)
        assertEquals(SsmJ2534MissingReasons.NOT_READ, p.of("throttle")!!.missingReason)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, c.lastStatus)
        assertEquals(1, ecu.requests.size)
        c.close()
        assertEquals(1, backend.closeCalls)
        assertEquals(1, backend.channelCloseCalls)
    }

    @Test fun `init failure is communication failure`() {
        val c = client()
        ecu.inject(Fault.NO_REPLY)
        val r = assertIs<SsmJ2534Init.Failed>(c.init())
        assertTrue(r.communication)
        assertTrue(c.syncUncertain)
        assertIs<SsmJ2534Init.Ok>(c.init()) // resync first, then init
        ecu.inject(Fault.UNEXPECTED_CODE)
        assertFalse(assertIs<SsmJ2534Init.Failed>(c.init()).communication)
        assertTrue(c.syncUncertain)
    }

    // ---- PR #52 review P1-2: never attribute an unverifiable frame ----------------------

    private val a1 = SsmParameterAddress.contiguous("a1", 0x300, 1) { b -> (b[0].toInt() and 0xFF).toDouble() }
    private val b1 = SsmParameterAddress.contiguous("b1", 0x301, 1) { b -> (b[0].toInt() and 0xFF).toDouble() }
    private fun twoAddressEcu() { ecu.poke(0x300, 0x11); ecu.poke(0x301, 0x22) }
    /** Puts an a1 request on the line outside the client, so its answer (0x11) is pending in the receive path. */
    private fun strayA1Answer() {
        val n = intArrayOf(1)
        val req = io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests.readAddresses(listOf(0x300)).toBytes()
        assertEquals(S.STATUS_NOERROR, api.passThruWriteMsgs(lastChannel, arrayOf(io.github.zawa356.romlogger.j2534.api.PassThruMsg(
            io.github.zawa356.romlogger.j2534.api.J2534Protocol.ISO9141, data = req)), n, 100))
    }
    private val oneAddressPerRequest = SsmOverJ2534.Options(maxAddressesPerRequest = 1, probeSilentParameters = false)

    @Test fun `late reply landing in the next read's wait is not attributed and sync recovers`() {
        twoAddressEcu()
        val c = client(oneAddressPerRequest)
        ecu.inject(Fault.LATE_REPLY_NEXT_READ) // the answer to a1 (0x11) arrives during b1's wait
        val p = c.read(listOf(a1, b1))
        assertEquals(SsmMissingReasons.NO_RESPONSE, p.of("a1")!!.missingReason)
        // b1 saw two same-width E8 frames (late 0x11, own 0x22): neither may become b1's value.
        assertNull(p.of("b1")!!.value, p.toString())
        assertEquals(SsmJ2534MissingReasons.SYNC_UNCERTAIN, p.of("b1")!!.missingReason)
        assertTrue(c.syncUncertain)
        val q = c.read(listOf(a1, b1))
        assertEquals(0x11.toDouble(), q.of("a1")!!.value)
        assertEquals(0x22.toDouble(), q.of("b1")!!.value)
        assertFalse(c.syncUncertain)
    }

    @Test fun `late reply arriving during the resync is dropped as stale and the next value is correct`() {
        twoAddressEcu()
        val c = client(oneAddressPerRequest)
        ecu.inject(Fault.LATE_REPLY_NEXT_REQUEST) // a1's answer arrives before the resync marker's
        val p = c.read(listOf(a1, b1))
        assertEquals(SsmMissingReasons.NO_RESPONSE, p.of("a1")!!.missingReason)
        assertEquals(0x22.toDouble(), p.of("b1")!!.value, p.toString()) // never 0x11
        assertTrue(c.staleFramesDropped >= 1)
        assertEquals(1, c.resyncSuccesses)
    }

    @Test fun `stale frame left in the buffer is cleared before the next exchange`() {
        twoAddressEcu()
        val c = client(oneAddressPerRequest)
        // A stray a1-shaped answer that has already arrived before b1 is requested.
        strayA1Answer()
        clock.advance(200) // answer (0x11) now sits in the receive path
        assertEquals(0x22.toDouble(), c.read(listOf(b1)).of("b1")!!.value)
        assertFalse(c.syncUncertain)
    }

    @Test fun `stale frame with CLEAR_RX failing is drained by the resync, never attributed`() {
        twoAddressEcu()
        val c = SsmOverJ2534(failingClear, clock, oneAddressPerRequest).also { assertEquals(S.STATUS_NOERROR, it.open()) }
        strayA1Answer()
        clock.advance(200)
        assertEquals(0x22.toDouble(), c.read(listOf(b1)).of("b1")!!.value)
        assertTrue(c.staleFramesDropped >= 1)
    }

    @Test fun `extra frame after a valid response is desync evidence`() {
        twoAddressEcu()
        val c = client(oneAddressPerRequest)
        assertEquals(0x11.toDouble(), c.read(listOf(a1)).of("a1")!!.value)
        assertFalse(c.syncUncertain)
        ecu.inject(Fault.DUPLICATE_REPLY) // steady state, no probation: the second copy is already there
        val p = c.read(listOf(a1))
        assertEquals(SsmJ2534MissingReasons.SYNC_UNCERTAIN, p.of("a1")!!.missingReason)
        assertTrue(p.errors.any { it.contains("extra frame") }, p.errors.toString())
        assertTrue(c.syncUncertain)
        assertEquals(0x22.toDouble(), c.read(listOf(b1)).of("b1")!!.value)
    }

    @Test fun `open failure releases everything`() {
        backend.failOpenWith = S.ERR_DEVICE_NOT_CONNECTED
        val c = SsmOverJ2534(api, clock)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, c.open())
        assertFalse(c.isOpen)
        assertFalse(device.isOpen)
        assertEquals(1, backend.closeCalls)
    }

    @Test fun `bandwidth guard and duplicates`() {
        val c = client()
        val many = (0 until 21).map { i -> SsmParameterAddress.contiguous("p$i", 0x200, 1) { 0.0 } }
        kotlin.test.assertFailsWith<IllegalArgumentException> { c.read(many) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { c.read(listOf(RPM, RPM)) }
    }
}

class SsmOverJ2534OpenPortTest {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val ios = mutableListOf<FakeOpenPortIo>()

    private fun run(omitSeq: Boolean) {
        val backend = OpenPortKLineBackend(UsbBulkIoFactory { FakeOpenPortIo(clock, ecu).also { it.omitSeq = omitSeq; ios += it } }, clock)
        val c = SsmOverJ2534(PassThruDevice(BackendFactory { backend }, clock), clock)
        assertEquals(S.STATUS_NOERROR, c.open())
        assertTrue(c.notes.isEmpty(), c.notes.toString()) // P1_MAX/P3_MIN/P4_MIN are what the product transport applied
        assertIs<SsmJ2534Init.Ok>(c.init())
        val p = c.read(listOf(RPM, COOLANT, THROTTLE))
        assertEquals(2000.0, p.of("rpm")!!.value)
        assertEquals(85.0, p.of("coolant")!!.value)
        c.close()
        assertTrue(backend.lastCloseReport!!.confirmed)
        assertTrue(ios.all { it.closed == 1 })
        assertTrue(ios.flatMap { it.lines }.none { it.startsWith("atv") || it.startsWith("atp") })
        assertEquals(5, ios.flatMap { it.lines }.count { it.startsWith("ats3 ") }) // the product's own K-line settings only
    }

    @Test fun `ssm read over OpenPort fake fw 1_17`() = run(omitSeq = false)

    @Test fun `ssm read over OpenPort fake fw 1_15`() = run(omitSeq = true)

    private val a1 = SsmParameterAddress.contiguous("a1", 0x300, 1) { b -> (b[0].toInt() and 0xFF).toDouble() }
    private val b1 = SsmParameterAddress.contiguous("b1", 0x301, 1) { b -> (b[0].toInt() and 0xFF).toDouble() }

    private fun openPortClient(): Pair<OpenPortKLineBackend, SsmOverJ2534> {
        ecu.poke(0x300, 0x11); ecu.poke(0x301, 0x22)
        val backend = OpenPortKLineBackend(UsbBulkIoFactory { FakeOpenPortIo(clock, ecu).also { ios += it } }, clock)
        val c = SsmOverJ2534(PassThruDevice(BackendFactory { backend }, clock), clock,
            SsmOverJ2534.Options(maxAddressesPerRequest = 1, probeSilentParameters = false))
        assertEquals(S.STATUS_NOERROR, c.open())
        return backend to c
    }

    @Test fun `OpenPort late reply in the next read's wait is not attributed`() {
        val (_, c) = openPortClient()
        ecu.inject(Fault.LATE_REPLY_NEXT_READ)
        val p = c.read(listOf(a1, b1))
        assertEquals(SsmMissingReasons.NO_RESPONSE, p.of("a1")!!.missingReason)
        assertEquals(SsmJ2534MissingReasons.SYNC_UNCERTAIN, p.of("b1")!!.missingReason, p.toString())
        val q = c.read(listOf(a1, b1))
        assertEquals(0x11.toDouble(), q.of("a1")!!.value)
        assertEquals(0x22.toDouble(), q.of("b1")!!.value)
        c.close()
    }

    @Test fun `OpenPort CLEAR_RX drains a stale frame from the product link`() {
        val (backend, c) = openPortClient()
        assertEquals(0x22.toDouble(), c.read(listOf(b1)).of("b1")!!.value)
        // A stray a1-shaped answer (E8 11) already queued on USB before the next request.
        ios.last().injectKLine(io.github.zawa356.romlogger.j2534.kline.SsmKLine.ecuFrame(byteArrayOf(0xE8.toByte(), 0x11)))
        assertEquals(0x22.toDouble(), c.read(listOf(b1)).of("b1")!!.value)
        assertTrue(backend.clearDrainedBytes > 0)
        assertFalse(c.syncUncertain)
        c.close()
    }

    @Test fun `OpenPort continuous traffic fails CLEAR_RX and the client fails closed`() {
        val (_, c) = openPortClient()
        val fake = ios.last()
        fake.chatter = io.github.zawa356.romlogger.j2534.kline.SsmKLine.ecuFrame(byteArrayOf(0xE8.toByte(), 0x11))
        val readsBefore = ecu.requests.count { it[4] == 0xA8.toByte() }
        val p = c.read(listOf(a1, b1))
        assertTrue(p.values.all { it.missingReason == SsmJ2534MissingReasons.SYNC_UNCERTAIN }, p.toString())
        assertEquals(readsBefore, ecu.requests.count { it[4] == 0xA8.toByte() }, "no read sent while the line is not quiet")
        assertTrue(c.notes.any { it.startsWith("CLEAR_RX_BUFFER returned ERR_FAILED") }, c.notes.toString())
        fake.chatter = null
        val q = c.read(listOf(a1, b1))
        assertEquals(0x11.toDouble(), q.of("a1")!!.value)
        assertEquals(0x22.toDouble(), q.of("b1")!!.value)
        c.close()
    }

    @Test fun `vehicle-level pin 16 refuses before any SSM byte`() {
        val backend = OpenPortKLineBackend(UsbBulkIoFactory { FakeOpenPortIo(clock, ecu).also { it.batteryMillivolts = 13_800; ios += it } }, clock)
        val c = SsmOverJ2534(PassThruDevice(BackendFactory { backend }, clock), clock)
        assertEquals(S.ERR_FAILED, c.open())
        assertTrue(c.lastErrorText.contains("vbatt_too_high"), c.lastErrorText)
        assertTrue(ecu.requests.isEmpty())
        assertTrue(ios.all { it.closed == 1 })
    }
}
