package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.LinkFault
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)
private fun rec(ch: Int, status: Int, vararg body: Int) =
    byteArrayOf('a'.code.toByte(), 'r'.code.toByte(), ('0'.code + ch).toByte(), (1 + body.size).toByte(), status.toByte()) +
        ByteArray(body.size) { body[it].toByte() }

/** Commands the transport is allowed to put on the wire (by line prefix). */
private val ALLOWED_LINE = Regex("^(ati|atr 16 \\d+|ata \\d+|ato3 512 4800 0 \\d+|ats3 (7 1|10 1|12 0|32 0|22 0)|atf3 1 0 1 \\d+|att3 \\d+ 0 \\d+ \\d+|atc3 \\d+)$")

class OpenPortTransportTest {
    private val clock = ManualClock()
    private val ecu = FakeVehicleTransport().also { TestParams.fill(it) }
    private val dev = FakeOpenPortDevice(clock, ecu)

    private fun assertOnlyAllowedLines() {
        dev.lines.forEach { assertTrue(ALLOWED_LINE.matches(it), "unexpected adapter command: $it") }
    }

    // ---- encoding ----

    @Test
    fun commandEncoding() {
        assertContentEquals(ascii("ati\r\n"), OpenPortCommand.Identify.toBytes(0))
        assertContentEquals(ascii("ata 300\r\n"), OpenPortCommand.CloseAll.toBytes(300))
        assertContentEquals(ascii("ato3 512 4800 0 301\r\n"), OpenPortCommand.OpenSsmKLine.toBytes(301))
        assertContentEquals(ascii("atf3 1 0 1 302\r\n") + byteArrayOf(0, 0), OpenPortCommand.PassAllFilter.toBytes(302))
        assertContentEquals(ascii("atc3 303\r\n"), OpenPortCommand.CloseSsmKLine.toBytes(303))
        assertContentEquals(ascii("atr 16 304\r\n"), OpenPortCommand.ReadBatteryVoltage.toBytes(304))
        val init = SsmRequests.init().toBytes()
        assertContentEquals(ascii("att3 6 0 1000000 305\r\n") + init, OpenPortCommand.TransmitSsm(init).toBytes(305))
    }

    @Test
    fun transmitRefusesAnythingButReadOnlySsm() {
        val write = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0, 0, 8, 1, 0)
        write[write.size - 1] = SsmProtocol.checksum(write, 0, write.size - 1).toByte()
        assertFailsWith<IllegalArgumentException> { OpenPortCommand.TransmitSsm(write) }
        assertFailsWith<IllegalArgumentException> { OpenPortCommand.TransmitSsm(ascii("atx 1\r\n")) }
        assertFailsWith<IllegalArgumentException> { OpenPortCommand.TransmitSsm(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { OpenPortCommand.TransmitSsm(SsmRequests.init().toBytes(), budgetUs = 0) }
    }

    /** The only encodable commands are the reviewed ones; adding one must update this test. */
    @Test
    fun commandSetIsClosed() {
        val subclasses = OpenPortCommand::class.java.permittedSubclasses.map { it.simpleName }.toSet()
        assertEquals(setOf("Identify", "ReadBatteryVoltage", "CloseAll", "OpenSsmKLine", "PassAllFilter",
            "CloseSsmKLine", "TransmitSsm", "SetKLineSetting", "ClearFaultMemory"), subclasses)
        assertEquals("att3 10 0 1000000 9\r\n".toByteArray().toList() + listOf(0x80, 0x10, 0xF0, 0x05, 0xB8, 0, 0, 0x60, 0x40, 0xDD).map { it.toByte() },
            OpenPortCommand.ClearFaultMemory.toBytes(9).toList())
        assertEquals(listOf("ats3 7 1\r\n", "ats3 10 1\r\n", "ats3 12 0\r\n",
            "ats3 32 0\r\n", "ats3 22 0\r\n"),
            KLineSetting.entries.map { String(OpenPortCommand.SetKLineSetting(it).toBytes(9), Charsets.US_ASCII) })
    }

    // ---- decoding ----

    @Test
    fun decoderSeparatesInterleavedRepliesAndRecordsAcrossPacketBoundaries() {
        val stream = ascii("ari main code version : 1.17.4877\r\n") + rec(3, 0x00, 0x80, 0xF0, 0x10, 0x01, 0xFF, 0x70) +
            ascii("aro 256\r\n") + rec(3, 0x80, 1, 2, 3, 4) + ascii("are 9 257\r\n")
        for (chunk in listOf(1, 3, 7, 64, stream.size)) {
            val d = OpenPortStreamDecoder()
            val events = mutableListOf<OpenPortEvent>()
            stream.toList().chunked(chunk).forEach { c ->
                d.feed(c.toByteArray())
                while (true) events += d.next() ?: break
            }
            assertEquals(5, events.size, "chunk=$chunk")
            assertEquals('i', (events[0] as OpenPortEvent.Reply).verb)
            val f = events[1] as OpenPortEvent.Frame
            assertEquals(3, f.channel); assertEquals(0x00, f.status); assertEquals(6, f.body.size)
            assertEquals(256, (events[2] as OpenPortEvent.Reply).trailingNumber)
            assertEquals(listOf("9", "257"), (events[4] as OpenPortEvent.Reply).tokens)
            assertEquals(0, d.discardedBytes)
        }
    }

    @Test
    fun decoderSkipsGarbageAndPayloadThatLooksLikeAr() {
        val d = OpenPortStreamDecoder()
        // Record body contains "ar" bytes; preceded by noise.
        d.feed(byteArrayOf(0x00, 0x13, 0x61) + rec(3, 0x00, 0x61, 0x72, 0x6F) + ascii("aro 9\r\n"))
        val f = assertIs<OpenPortEvent.Frame>(d.next())
        assertContentEquals(byteArrayOf(0x61, 0x72, 0x6F), f.body)
        assertEquals(9, (d.next() as OpenPortEvent.Reply).trailingNumber)
        assertNull(d.next())
        assertTrue(d.discardedBytes in 2..3)
    }

    @Test
    fun recordLookalikeNoiseDoesNotSwallowAReply() {
        val d = OpenPortStreamDecoder()
        d.feed(byteArrayOf(0x61, 0x72, 0x33, 0xFF.toByte()) + ascii("aro 300\r\n"))
        assertEquals(300, (d.next() as OpenPortEvent.Reply).trailingNumber)
        val d2 = OpenPortStreamDecoder()
        d2.feed(rec(5, 0x00, 1, 2, 3) + ascii("aro 301\r\n"))
        assertEquals(301, (d2.next() as OpenPortEvent.Reply).trailingNumber, "other channels are noise")
    }

    @Test
    fun decoderDropsOverlongOrNonPrintableLines() {
        val d = OpenPortStreamDecoder()
        d.feed(ascii("arx") + ByteArray(300) { 'z'.code.toByte() })
        assertNull(d.next())
        d.feed(ascii("aro\u0001 1\r\naro 2\r\n"))
        assertEquals(2, (d.next() as OpenPortEvent.Reply).trailingNumber)
    }

    @Test
    fun kLineRecordFilter() {
        fun f(status: Int, vararg body: Int) = OpenPortEvent.Frame(3, status, ByteArray(body.size) { body[it].toByte() })
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), OpenPortKLineRecords.dataOf(f(0x00, 1, 2, 3, 4, 5)))
        assertNull(OpenPortKLineRecords.dataOf(f(0x20, 1, 2, 3, 4, 5)), "loopback data")
        assertNull(OpenPortKLineRecords.dataOf(f(0xA0, 1, 2, 3, 4)), "loopback start")
        assertNull(OpenPortKLineRecords.dataOf(f(0x80, 1, 2, 3, 4)), "start timestamp")
        assertNull(OpenPortKLineRecords.dataOf(f(0x40, 1, 2, 3, 4)), "end timestamp")
        assertNull(OpenPortKLineRecords.dataOf(f(0x10, 1, 2, 3, 4)), "tx indication")
        assertNull(OpenPortKLineRecords.dataOf(f(0x40, 1, 2, 3, 4, 5, 6)), "END with body: layout unconfirmed, dropped")
        assertNull(OpenPortKLineRecords.dataOf(f(0x01, 1, 2, 3, 4, 5)), "unknown status bit")
        assertNull(OpenPortKLineRecords.dataOf(OpenPortEvent.Frame(5, 0, byteArrayOf(1, 2, 3, 4, 5))), "other channel")
        assertNull(OpenPortKLineRecords.dataOf(f(0x00)), "empty")
    }

    // ---- session ----

    @Test
    fun identifyReadsFirmwareAndBatteryAndOpensNothing() {
        val s = OpenPortSession(dev, clock)
        val id = s.identify()
        assertEquals("main code version : 1.17.4877", id.firmware)
        assertEquals(130, id.batteryMillivolts)
        assertEquals(listOf("ati", "atr", "ata"), dev.lines.map { it.split(' ').first() })
        s.close()
        assertTrue(dev.closed)
        assertOnlyAllowedLines()
        assertTrue(ecu.requests.isEmpty())
    }

    @Test
    fun fullSsmReadThroughOpenPortWithEchoInterleavingAndSplitRecords() {
        dev.loopback = true
        dev.dataBeforeAro = true
        dev.dataRecordChunk = 3
        dev.startEndMarkers = true
        dev.packetSize = 5
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        val reader = SsmReader(t, clock)
        assertIs<SsmOutcome.Ok<*>>(reader.init())
        val r = reader.poll(reader.plan(listOf(TestParams.rpm, TestParams.coolant)))
        assertEquals(mapOf("ecu.engine_speed" to 2000.0, "ecu.coolant_temp" to 82.0), r.values.associate { it.parameterId to it.value })
        s.close()
        val heads = dev.lines.map { it.split(' ').first() }
        assertEquals(listOf("ati", "atr", "ata", "atr", "ato3", "ats3", "ats3", "ats3", "ats3", "ats3", "atf3", "att3", "att3", "atc3", "ata"), heads)
        assertOnlyAllowedLines()
        assertEquals(2, ecu.requests.size)
        assertTrue(ecu.rejected.isEmpty())
    }

    @Test
    fun adapterOnlyPolicyRefusesWhenVehicleVoltageOrUnknown() {
        dev.batteryMillivolts = 12_400
        assertFailsWith<OpenPortException> { OpenPortSession(dev, clock).openSsmTransport() }
        assertTrue(dev.lines.none { it.startsWith("ato") }, "channel must not open with vehicle voltage")

        val dev2 = FakeOpenPortDevice(clock, ecu).also { it.batteryMillivolts = null }
        assertFailsWith<OpenPortException> { OpenPortSession(dev2, clock).openSsmTransport() }
        assertTrue(dev2.lines.none { it.startsWith("ato") }, "channel must not open when VBATT unreadable")
    }

    @Test
    fun noReplyToIdentifyFailsClosed() {
        dev.dropNextReplyFor.add("i")
        assertFailsWith<OpenPortException> { OpenPortSession(dev, clock).identify() }
        assertTrue(dev.lines.none { it.startsWith("ato") })
    }

    @Test
    fun adapterErrorOnOpenIsReportedAndNothingIsTransmitted() {
        dev.errorFor = "ato3" to 3
        val e = assertFailsWith<OpenPortException> { OpenPortSession(dev, clock).openSsmTransport() }
        assertEquals(3, e.j2534Error)
        assertTrue(dev.lines.none { it.startsWith("att") })
    }

    @Test
    fun filterFailureReleasesTheChannel() {
        dev.errorFor = "atf3" to 10
        val s = OpenPortSession(dev, clock)
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertTrue(dev.lines.any { it.startsWith("atc3") })
    }

    @Test
    fun staleAndUnnumberedRepliesAreIgnored() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        dev.garbageBeforeNextReply = ascii("aro 1\r\naro 65535\r\n")
        t.write(SsmRequests.init().toBytes(), 300)
        val buf = ByteArray(64)
        assertTrue(t.read(buf, 100) > 0)
    }

    @Test
    fun transmitTimeoutFromAdapterBecomesTransportError() {
        val s = OpenPortSession(dev, clock)
        val reader = SsmReader(s.openSsmTransport(), clock)
        dev.errorFor = "att3" to 9 // ERR_TIMEOUT: nothing on the bus
        val r = reader.init()
        val f = assertIs<SsmOutcome.Failed>(r)
        assertEquals(SsmErrorKind.TRANSPORT, f.error.kind)
    }

    @Test
    fun aFailedSendKeepsItsReason() {
        fun fault(breakIt: () -> Unit): Pair<LinkFault?, String> {
            val reader = SsmReader(OpenPortSession(dev, clock).openSsmTransport(), clock)
            breakIt()
            val e = assertIs<SsmOutcome.Failed>(reader.init()).error
            assertEquals(SsmErrorKind.TRANSPORT, e.kind)
            return e.fault to e.detail
        }
        fault { dev.dropNextReplyFor.add("o") }.let { (f, detail) ->
            assertEquals(LinkFault.NO_ADAPTER_REPLY, f)
            assertTrue("no reply to TransmitSsm" in detail, detail)
        }
        assertEquals(LinkFault.ADAPTER_REFUSED, fault { dev.errorFor = "att3" to 9 }.first)
        assertEquals(LinkFault.USB_WRITE, fault { dev.shortWriteNext = 3 }.first)
        assertEquals(LinkFault.DISCONNECTED, fault { dev.unplug() }.first)
    }

    @Test
    fun silentEcuIsATimeoutNotData() {
        ecu.silentResponses = 10
        val s = OpenPortSession(dev, clock)
        val reader = SsmReader(s.openSsmTransport(), clock)
        val f = assertIs<SsmOutcome.Failed>(reader.init())
        assertEquals(SsmErrorKind.TIMEOUT, f.error.kind)
    }

    @Test
    fun shortTruncatedEcuAnswerIsAnErrorNotAValue() {
        val s = OpenPortSession(dev, clock)
        val reader = SsmReader(s.openSsmTransport(), clock)
        reader.init()
        ecu.truncateNextResponseAt = 4
        val r = reader.poll(reader.plan(listOf(TestParams.rpm)))
        assertTrue(r.values.isEmpty())
        assertEquals(listOf("ecu.engine_speed"), r.missing.map { it.parameterId })
    }

    @Test
    fun unplugMakesReadReturnMinusOneAndWriteThrow() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        dev.unplug()
        assertEquals(-1, t.read(ByteArray(16), 50))
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        s.close() // no exception
        assertEquals(0, dev.writesAfterUnplug, "nothing may be written once the link is gone")
    }

    @Test
    fun shortWriteKillsTheLinkSoNoLineBecomesPayload() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        val linesBefore = dev.lines.size
        dev.shortWriteNext = 10 // header of att3 accepted, payload cut
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        assertEquals(-1, t.read(ByteArray(8), 10))
        s.close()
        assertEquals(linesBefore, dev.lines.size, "no atc3/ata after a short write")
    }

    @Test
    fun batteryIsReadAgainRightBeforeOpening() {
        val s = OpenPortSession(dev, clock)
        assertEquals(130, s.identify().batteryMillivolts)
        dev.batteryMillivolts = 12_600 // plugged into a car after identify
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertTrue(dev.lines.none { it.startsWith("ato") })
    }

    @Test
    fun batteryThresholdAndReplyShape() {
        fun opens(mv: Int?, reply: ((Int?) -> String)? = null): Boolean {
            val d = FakeOpenPortDevice(clock, ecu).also { it.batteryMillivolts = mv; it.arrReply = reply }
            return try { OpenPortSession(d, clock).openSsmTransport(); true } catch (e: OpenPortException) { false }
        }
        assertTrue(opens(3_000))
        assertTrue(!opens(3_001))
        assertTrue(!opens(null, { seq -> "arr 130 $seq" }), "no pin echo: seq must not be read as mV")
        assertTrue(!opens(null, { seq -> "arr 12 100 $seq" }), "other pin")
        assertTrue(!opens(null, { seq -> "arr 16 -5 $seq" }), "implausible")
        assertTrue(!opens(null, { seq -> "arr 16 abc $seq" }), "not a number")
    }

    @Test
    fun lateNumberedErrorDoesNotAbortIdentify() {
        dev.garbageBeforeNextReply = ascii("are 9 300\r\n")
        assertEquals("main code version : 1.17.4877", OpenPortSession(dev, clock).identify().firmware)
    }

    @Test
    fun writeAfterCloseIsAnIOException() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        s.close()
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        assertEquals(-1, t.read(ByteArray(4), 10))
    }

    @Test
    fun zeroTimeoutReadStillPollsOnce() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        dev.dataBeforeAro = false
        t.write(SsmRequests.init().toBytes(), 300)
        assertTrue(t.read(ByteArray(64), 0) > 0)
    }

    @Test
    fun reconnectWithAFreshSessionWorks() {
        val s1 = OpenPortSession(dev, clock)
        s1.openSsmTransport()
        dev.unplug()
        s1.close()
        val dev2 = FakeOpenPortDevice(clock, ecu)
        val s2 = OpenPortSession(dev2, clock)
        val reader = SsmReader(s2.openSsmTransport(), clock)
        assertIs<SsmOutcome.Ok<*>>(reader.init())
        s2.close()
    }

    @Test
    fun transportWriteRefusesNonAllowlistedBytesBeforeTheWire() {
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        val before = dev.lines.size
        assertFailsWith<IOException> { t.write(ascii("atx 1\r\n"), 300) }
        assertFailsWith<IOException> { t.write(byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x01, 0xBF.toByte(), 0x41), 300) }
        assertEquals(before, dev.lines.size)
    }

    @Test
    fun sequenceNumbersWrapAbove255() {
        val link = OpenPortLink(dev, clock)
        repeat(70_000) { link.execute(OpenPortCommand.CloseAll) }
        val numbers = dev.lines.map { it.split(' ').last().toInt() }
        assertTrue(numbers.all { it in 256..0xFFFF })
        assertEquals(256, numbers[0xFFFF - 256 + 1])
    }

    // ---- bench diagnostics ----

    // ---- reply numbering (fw 1.17 echoes the number, fw 1.15.4340 does not) ----

    @Test
    fun unnumberedAdapterIdentifiesLikeTheLabAdapter() {
        dev.omitSeq = true
        dev.firmware = "main code version : 1.15.4340"
        dev.batteryMillivolts = 283
        val s = OpenPortSession(dev, clock)
        val id = s.identify()
        assertEquals("main code version : 1.15.4340", id.firmware)
        assertEquals(283, id.batteryMillivolts)
        assertNull(s.failedStep)
        val d = s.diagnostics()
        assertEquals(false, d.adapterNumbersReplies)
        assertTrue(d.recentUnmatched.isEmpty(), "every reply matched: ${d.recentUnmatched}")
        s.close()
        assertEquals(listOf("ati", "atr", "ata", "ata"), dev.lines.map { it.split(' ').first() })
        assertOnlyAllowedLines()
    }

    @Test
    fun unnumberedAdapterRunsTheFullSsmRead() {
        dev.omitSeq = true
        dev.loopback = true
        dev.dataRecordChunk = 3
        val s = OpenPortSession(dev, clock)
        val reader = SsmReader(s.openSsmTransport(), clock)
        assertIs<SsmOutcome.Ok<*>>(reader.init())
        val r = reader.poll(reader.plan(listOf(TestParams.rpm, TestParams.coolant)))
        assertEquals(mapOf("ecu.engine_speed" to 2000.0, "ecu.coolant_temp" to 82.0), r.values.associate { it.parameterId to it.value })
        s.close()
        assertEquals(
            listOf("ati", "atr", "ata", "atr", "ato3", "ats3", "ats3", "ats3", "ats3", "ats3", "atf3", "att3", "att3", "atc3", "ata"),
            dev.lines.map { it.split(' ').first() },
        )
        assertOnlyAllowedLines()
        assertEquals(0, s.diagnostics().strayReplies)
    }

    @Test
    fun numberedAdapterStillRequiresTheNumber() {
        val link = OpenPortLink(dev, clock)
        link.execute(OpenPortCommand.ReadBatteryVoltage)
        assertTrue(link.adapterNumbersReplies)
        // After a numbered reply, a bare `aro` arriving before the real one is not ours.
        dev.garbageBeforeNextReply = ascii("aro\r\naro 7\r\n")
        val r = link.execute(OpenPortCommand.CloseAll)
        assertEquals(listOf("257"), r.tokens)
        assertEquals(2, link.strayReplies)
        assertEquals(listOf("aro", "aro 7"), link.recentUnmatched())
    }

    @Test
    fun numberedReplyWithWrongNumberOrShapeIsStray() {
        val link = OpenPortLink(dev, clock)
        dev.garbageBeforeNextReply = ascii("arr 16 130 1\r\narr 16\r\narr 16 130 256 9\r\n")
        val r = link.execute(OpenPortCommand.ReadBatteryVoltage)
        assertEquals(listOf("16", "130", "256"), r.tokens)
        assertEquals(3, link.strayReplies)
    }

    @Test
    fun unnumberedAdapterErrorIsReportedWithItsCode() {
        dev.omitSeq = true
        dev.errorFor = "ato3" to 20
        val s = OpenPortSession(dev, clock)
        val e = assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertEquals(20, e.j2534Error)
        assertEquals("open:ato3", s.failedStep)
        assertTrue(dev.lines.none { it.startsWith("att") })
    }

    @Test
    fun lateUnnumberedVoltageIsNotTakenForTheFreshReading() {
        dev.omitSeq = true
        val s = OpenPortSession(dev, clock)
        s.identify()
        // A vehicle is connected now; a late "no vehicle" reading of an earlier atr is waiting.
        dev.batteryMillivolts = 12_400
        dev.inject("arr 16 130\r\n")
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertEquals("open:vbatt_too_high", s.failedStep)
        assertTrue(dev.lines.none { it.startsWith("ato") }, "channel must not open with vehicle voltage")
        val d = s.diagnostics()
        assertEquals(1, d.staleRepliesDropped)
        assertEquals("arr 16 130", d.recentUnmatched.last())
    }

    // ---- timeout leaves the link out of sync (review P1) ----

    @Test
    fun lateVoltageArrivingAfterTheNextSendIsNeverMatched() {
        dev.omitSeq = true
        dev.lateNextReplyFor.add("r") // "arr 16 130" arrives only after the next command is sent
        val s = OpenPortSession(dev, clock)
        assertFailsWith<OpenPortException> { s.identify() }
        assertEquals("identify:atr16", s.failedStep, "a voltage timeout is a failure, not an unreadable value")
        assertTrue(s.diagnostics().outOfSync)
        // A vehicle is connected now; the old low reading must never be used to open K-line.
        dev.batteryMillivolts = 12_400
        val e = assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertTrue("reconnect required" in e.message!!, e.message)
        assertEquals(listOf("ati", "atr", "ata"), dev.lines.map { it.split(' ').first() }, "nothing but the cleanup sent after the timeout")
        s.close()
        assertTrue(dev.lines.none { it.startsWith("ato") || it.startsWith("att") })
        val report = s.closeReport!!
        assertNull(report.channel)
        assertEquals(OpenPortCloseAck.UNCONFIRMED, report.all, "a reply after a timeout may be the late arr's neighbour")
        assertEquals(false, report.confirmed)
        assertOnlyAllowedLines()
    }

    @Test
    fun transmitTimeoutStopsTheSessionUntilReconnect() {
        dev.omitSeq = true
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        dev.lateNextReplyFor.add("o") // this transmit's aro arrives after the next send
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        val before = dev.lines.size
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 300) }
        assertEquals(before, dev.lines.size, "no further transmit after a timeout")
        assertEquals(-1, t.read(ByteArray(64), 10), "reported as gone so the owner reconnects")
        s.close()
        val report = s.closeReport!!
        assertEquals(OpenPortCloseAck.UNCONFIRMED, report.channel)
        assertEquals(OpenPortCloseAck.UNCONFIRMED, report.all)
        assertEquals("atc3=UNCONFIRMED ata=UNCONFIRMED", report.summary())
        assertEquals(listOf("atc3", "ata"), dev.lines.drop(before).map { it.split(' ').first() }, "cleanup is still attempted")
        // A new session (reconnect) works again.
        val t2 = OpenPortSession(dev, clock).openSsmTransport()
        t2.write(SsmRequests.init().toBytes(), 300)
        assertOnlyAllowedLines()
    }

    @Test
    fun closeReportIsConfirmedOnlyWithAcks() {
        val s = OpenPortSession(dev, clock)
        s.openSsmTransport()
        s.close()
        assertEquals(OpenPortCloseReport(OpenPortCloseAck.ACKED, OpenPortCloseAck.ACKED), s.closeReport)
        assertTrue(s.closeReport!!.confirmed)

        val s2 = OpenPortSession(FakeOpenPortDevice(clock, ecu), clock)
        s2.identify()
        s2.close()
        assertEquals("ata=ACKED", s2.closeReport!!.summary())
        assertTrue(s2.closeReport!!.confirmed)
    }

    @Test
    fun closeReportShowsRefusalTimeoutAndUnplug() {
        val s = OpenPortSession(dev, clock)
        s.openSsmTransport()
        dev.errorFor = "atc3" to 2
        s.close()
        assertEquals(OpenPortCloseReport(OpenPortCloseAck.REFUSED, OpenPortCloseAck.ACKED), s.closeReport)
        assertEquals(false, s.closeReport!!.confirmed)

        val dev2 = FakeOpenPortDevice(clock, ecu)
        val s2 = OpenPortSession(dev2, clock)
        s2.identify()
        dev2.dropNextReplyFor.add("o")
        s2.close()
        assertEquals(OpenPortCloseReport(null, OpenPortCloseAck.FAILED), s2.closeReport)

        val dev3 = FakeOpenPortDevice(clock, ecu)
        val s3 = OpenPortSession(dev3, clock)
        s3.openSsmTransport()
        dev3.unplug()
        s3.close()
        // atc3 fails in the pre-send drain (unplug noticed there); nothing is written.
        assertEquals(OpenPortCloseReport(OpenPortCloseAck.FAILED, OpenPortCloseAck.NOT_SENT), s3.closeReport)
        assertEquals(0, dev3.writesAfterUnplug)
    }

    @Test
    fun diagnosticsReportTheFailedStepAndPartialIdentity() {
        dev.arrReply = { seq -> "arr 16 abc $seq" }
        val s = OpenPortSession(dev, clock)
        s.identify()
        assertNull(s.partialBatteryMillivolts, "malformed mV is not trusted")
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertEquals("open:vbatt_unreadable", s.failedStep)
        assertEquals("main code version : 1.17.4877", s.partialFirmware)
        assertTrue(dev.lines.none { it.startsWith("ato") || it.startsWith("att") })
    }

    @Test
    fun unmatchedListIsBoundedAndSanitised() {
        val link = OpenPortLink(dev, clock)
        val junk = StringBuilder()
        repeat(20) { i -> junk.append("aro ${i + 1}\r\n") }
        junk.append("ari " + "x".repeat(100) + "\r\n")
        dev.garbageBeforeNextReply = ascii(junk.toString())
        link.execute(OpenPortCommand.CloseAll)
        val u = link.recentUnmatched()
        assertEquals(OpenPortLink.MAX_UNMATCHED, u.size)
        assertTrue(u.all { it.length <= OpenPortLink.MAX_UNMATCHED_CHARS && it.all { c -> c.code in 0x20..0x7E } })
        assertTrue(u.last().startsWith("ari xxx"))
    }

    @Test
    fun successfulIdentifyLeavesNoFailedStep() {
        val s = OpenPortSession(dev, clock)
        s.openSsmTransport()
        assertNull(s.failedStep)
        assertTrue(s.diagnostics().recentUnmatched.isEmpty())
    }

    @Test
    fun vehicleVoltageIsReportedAsTheFailedStep() {
        dev.batteryMillivolts = 12_000
        val s = OpenPortSession(dev, clock)
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertEquals("open:vbatt_too_high", s.failedStep)
    }

    // ---- K-line timing (rc.1 vehicle check: init answered, address reads not) ----

    private fun ackedSettings(t: io.github.zawa356.romlogger.core.vehicle.VehicleTransport) = t.linkFacts()!!.settings.map { it.name.name to it.result.name }

    @Test
    fun longReadsAreAnsweredOnceTheAdapterSendsWithoutGaps() {
        dev.ecuGivesUpAfterMs = 80.0 // init: 6 bytes, about 42 ms with the default gap; the read below: 16 bytes, about 113 ms
        val plan = listOf(TestParams.rpm, TestParams.coolant)
        dev.appliesSettings = false
        val slow = OpenPortSession(dev, clock)
        SsmReader(slow.openSsmTransport(), clock).let { r ->
            assertIs<SsmOutcome.Ok<*>>(r.init())
            assertTrue(r.poll(r.plan(plan)).allFailed, "the symptom of rc.1")
        }
        slow.close()
        dev.appliesSettings = true
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        val r = SsmReader(t, clock)
        assertIs<SsmOutcome.Ok<*>>(r.init())
        assertEquals(2, r.poll(r.plan(plan)).values.size)
        assertEquals(listOf("P1_MAX" to "ACCEPTED", "P3_MIN" to "ACCEPTED", "P4_MIN" to "ACCEPTED",
            "DATA_BITS" to "ACCEPTED", "PARITY" to "ACCEPTED"), ackedSettings(t))
        s.close()
        assertOnlyAllowedLines()
    }

    @Test
    fun aRefusedTimingSettingIsNotedAndReadingGoesOn() {
        dev.errorFor = "ats3 10" to 15
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        assertIs<SsmOutcome.Ok<*>>(SsmReader(t, clock).init())
        assertTrue(t.linkFacts()!!.summary().startsWith("P1_MAX=ok P3_MIN=err15 P4_MIN=ok DATA_BITS=ok PARITY=ok tx=1 send=1ms rx="), t.linkFacts()!!.summary())
        s.close()
        assertTrue(s.closeReport!!.confirmed)
    }

    @Test
    fun aRefusedP4MinIsAFailureBecauseTheEcuCannotBeReadWithoutIt() {
        dev.errorFor = "ats3 12" to 15
        val s = OpenPortSession(dev, clock)
        val e = assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertTrue("P4_MIN" in e.message!! && "15" in e.message!!, e.message)
        assertTrue(s.requiredSettingRefused)
        s.close()
        assertTrue(s.closeReport!!.confirmed)
        assertTrue(ecu.requests.isEmpty())
    }

    @Test
    fun aLateNumberedReplyIsNotTakenForASetting() {
        dev.atsReply = { "aro 300" }
        OpenPortSession(dev, clock).use { s ->
            val e = assertFailsWith<OpenPortException> { s.openSsmTransport() }
            assertTrue("P1_MAX" in e.message!! && e.message!!.endsWith("other reply: aro/1"), e.message)
        }
    }

    @Test
    fun anUnansweredTimingSettingClosesTheLinkAndSendsNothingElse() {
        dev.atsReply = null
        val s = OpenPortSession(dev, clock)
        assertFailsWith<OpenPortException> { s.openSsmTransport() }
        assertEquals("open:ats3", s.failedStep)
        assertFalse(s.requiredSettingRefused, "may be tried again")
        s.close()
        assertEquals(listOf("ati", "atr", "ata", "atr", "ato3", "ats3", "atc3", "ata"), dev.lines.map { it.split(' ').first() })
        assertTrue(ecu.requests.isEmpty())
    }

    @Test
    fun linkFactsCountDroppedRecordsByStatusAndLengthWithoutContent() {
        dev.loopback = true
        dev.startEndMarkers = true
        val s = OpenPortSession(dev, clock)
        val t = s.openSsmTransport()
        SsmReader(t, clock).init()
        val f = t.linkFacts()!!
        assertEquals(1, f.requestsSent)
        assertEquals(17L, f.receivedBytes)
        assertEquals(mapOf(0xA0 to 4, 0x20 to 6, 0x60 to 4, 0x80 to 4), f.dropped.associate { it.status to it.maxLength })
        assertTrue(Regex("P1_MAX=ok P3_MIN=ok P4_MIN=ok DATA_BITS=ok PARITY=ok tx=1 send=1ms rx=17 drop=[0-9A-F]{2}x1\\([46]\\)(,[0-9A-F]{2}x1\\([46]\\))+").matches(f.summary()), f.summary())
        s.close()
    }

    /**
     * Record layout seen on the vehicle with firmware 1.17.4877 (X270 USBPcap 2026-12-22, content here is
     * synthetic): START, echo with the `aro` in the middle, END, START, data records of at most 32 bytes, END.
     */
    @Test
    fun readsTheRecordLayoutOfTheVehicleCapture() {
        dev.loopback = true
        dev.aroInsideEcho = true
        dev.startEndMarkers = true
        dev.dataRecordChunk = 32
        ecu.capabilities = ByteArray(48) { it.toByte() } // init answer of 62 bytes: 32 + 30
        val ten = (0 until 10).map { i ->
            ecu.putMemory(0x300 + i, i + 1)
            io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress.contiguous("t$i", 0x300 + i, 1) { it[0].toDouble() }
        }
        for (numbered in listOf(true, false)) for (packet in listOf(64, 7)) {
            dev.omitSeq = !numbered
            dev.packetSize = packet
            val s = OpenPortSession(dev, clock)
            val t = s.openSsmTransport()
            val reader = SsmReader(t, clock)
            val init = assertIs<SsmOutcome.Ok<io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse>>(reader.init())
            assertEquals(48, init.value.capabilities.size)
            repeat(3) {
                val r = reader.poll(reader.plan(ten))
                assertEquals((1..10).map { it.toDouble() }, r.values.map { it.value }, "numbered=$numbered packet=$packet")
            }
            s.close()
            assertTrue(s.closeReport!!.confirmed)
        }
    }
}
