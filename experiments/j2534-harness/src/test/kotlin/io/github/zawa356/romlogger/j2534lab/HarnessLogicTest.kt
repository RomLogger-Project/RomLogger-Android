package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbDeviceDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbEndpointDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Same code the Activity runs on ART, executed on the JVM. */
class SyntheticSuiteTest {
    @Test
    fun everySyntheticCasePasses() {
        val lines = mutableListOf<String>()
        val r = SyntheticSuite("jvm-unit-test").run { lines += it.toJson() }
        val failed = r.cases.filter { !it.pass }
        assertTrue(failed.isEmpty(), failed.joinToString("\n"))
        assertEquals(20, r.cases.size, "harness.md states this number")
        assertTrue(r.allPass)
        assertTrue(r.summaryJson().contains("\"result\":\"PASS\""), r.summaryJson())
        assertTrue(lines.all { it.startsWith("{") && !it.contains('\n') })
        listOf("kline.ssm_init", "kline.ssm_read", "kline.allowlist_refuses_non_read_requests",
            "can.obd_mode01_iso15765", "can.obd_mode09_vin_multiframe", "can.allowlist_refuses_mode04_and_uds",
            "elm327.obd_read_can_and_kline", "elm327.lost_input_character_is_not_executed", "maker.reads_over_elm327", "maker.refused_without_opt_in")
            .forEach { n -> assertTrue(r.cases.any { it.name == n }, n) }
    }
}

class JsonTest {
    @Test
    fun escapesAndNests() {
        assertEquals("""{"a":"x\"y\\z\n","b":[1,true,null],"c":{"d":2.5}}""",
            Json.obj("a" to "x\"y\\z\n", "b" to listOf(1, true, null), "c" to mapOf("d" to 2.5)))
        assertEquals("""{"n":null}""", Json.obj("n" to Double.NaN))
    }
}

class EnumerateReportTest {
    private val openport = UsbDeviceDescriptor(0x0403, 0xCC4D, listOf(
        UsbInterfaceDescriptor(0, 0x02, 0x02, listOf(UsbEndpointDescriptor(0x81, 3, 16))),
        UsbInterfaceDescriptor(1, 0x0A, 0x00, listOf(UsbEndpointDescriptor(0x02, 2, 64), UsbEndpointDescriptor(0x82, 2, 64))),
    ))
    private val other = UsbDeviceDescriptor(0x1234, 0x5678, emptyList())

    @Test
    fun reportsOpenPortLayoutAndPermissionOnly() {
        val lines = EnumerateReport.lines(listOf(EnumeratedDevice(other, true), EnumeratedDevice(openport, false)))
        assertEquals(2, lines.size)
        val dev = lines[0]
        assertTrue(dev.contains("\"vid_pid\":\"0403:cc4d\""), dev)
        assertTrue(dev.contains("\"has_permission\":false"))
        assertTrue(dev.contains("\"serial\":\"not_read\""))
        assertTrue(dev.contains("\"bulk_pipe\":\"if1 out=02 in=82 mps=64\""), dev)
        assertTrue(lines[1].contains("\"result\":\"FOUND\"") && lines[1].contains("\"usb_devices_total\":2"), lines[1])
        assertFalse(lines.any { it.contains("1234") }, "non-OpenPort devices are only counted")
    }

    @Test
    fun noDevice() {
        val lines = EnumerateReport.lines(emptyList())
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("\"result\":\"NO_DEVICE\""))
    }
}

/** Test clock that time-travels when the fake pipe has nothing to deliver. */
private class StepClock : Clock {
    var now = 1_000_000L
    override fun nowMs(): Long = now
}

/**
 * SYNTHETIC OpenPort-like pipe (identify / pin 16 / channel open-close only), written from the
 * public command description. Any `att` reaching it would be recorded in [lines].
 */
private class FakeAdapterIo(private val clock: StepClock, private val mv: Int?, private val numbered: Boolean = false) : UsbBulkIo {
    val lines = mutableListOf<String>()
    var closed = 0
    private val out = ArrayDeque<Byte>()

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        val end = (0 until bytes.size - 1).first { bytes[it] == '\r'.code.toByte() && bytes[it + 1] == '\n'.code.toByte() }
        if (end == 0) { lines += "<resync>"; return bytes.size }
        val line = String(bytes, 0, end, Charsets.US_ASCII)
        lines += line
        val t = line.split(' ')
        val seq = if (numbered) " ${t.last()}" else ""
        when {
            t[0] == "ati" -> reply("ari main code version : 1.15.4340")
            t[0] == "atr" -> if (mv != null) reply("arr 16 $mv$seq") else reply("are 19$seq")
            t[0].startsWith("ats") -> reply("aro") // the product sends its K-line settings without a number
            t[0] == "ata" || t[0].startsWith("ato") || t[0].startsWith("atc") -> reply("aro$seq")
            t[0].startsWith("atf") -> reply("arf3 0$seq")
        }
        return bytes.size
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (out.isEmpty()) { clock.now += timeoutMs; return 0 }
        var n = 0
        while (n < buffer.size && n < 64 && out.isNotEmpty()) buffer[n++] = out.poll()
        return n
    }

    override fun close() { closed++ }

    private fun reply(s: String) = "$s\r\n".toByteArray(Charsets.US_ASCII).forEach { out.add(it) }
}

class AdapterProbeTest {
    private val clock = StepClock()
    private val ios = mutableListOf<FakeAdapterIo>()

    private fun probe(mv: Int?, permission: Boolean = true) =
        AdapterProbe(permission, UsbBulkIoFactory { FakeAdapterIo(clock, mv).also { ios += it } }, clock).run()

    @Test
    fun noPermissionIsBlockedAndTouchesNothing() {
        val r = probe(130, permission = false)
        assertEquals(AdapterProbe.BLOCKED_NO_PERMISSION, r.result)
        assertTrue(ios.isEmpty(), "USB must not be opened without permission")
        assertTrue(r.toJson().contains("\"result\":\"BLOCKED_NO_PERMISSION\""))
    }

    @Test
    fun adapterOnlyRunOpensAndReleasesChannelWithoutFrames() {
        val r = probe(130)
        assertEquals("PASS", r.result, r.toJson())
        assertEquals(130, r.pin16Millivolts)
        assertTrue(r.firmware!!.contains("1.15"))
        assertTrue(r.channelOpened)
        assertTrue(r.closeConfirmed, r.closeAcks)
        assertEquals("atc3=ACKED ata=ACKED", r.closeAcks)
        val all = ios.flatMap { it.lines }
        assertTrue(all.none { it.startsWith("att") }, all.toString())
        assertEquals(listOf("ats3 7 1", "ats3 10 1", "ats3 12 0", "ats3 32 0", "ats3 22 0"), all.filter { it.startsWith("ats") })
        assertTrue(all.all { it == "<resync>" || S3CommandGuardIo.ALLOWED.matches(it) }, all.toString())
        assertEquals(listOf("resync", "ati", "atr 16", "ata", "atr 16", "ato3", "ats3", "ats3", "ats3", "ats3", "ats3", "atf3", "atc3", "ata"), r.sentCommands)
        assertTrue(ios.all { it.closed == 1 })
        assertTrue(r.toJson().contains("\"write_msgs_called\":false"))
    }

    @Test
    fun openFailureReasonIsKeptInTheReport() {
        val r = AdapterProbe(true, UsbBulkIoFactory { throw java.io.IOException("claimInterface failed (forced)") }, clock).run()
        assertEquals("STOPPED", r.result)
        assertFalse(r.channelOpened)
        assertEquals("IOException: claimInterface failed (forced)", r.openFailure)
        assertTrue(r.toJson().contains("\"open_failure\":\"IOException: claimInterface failed (forced)\""), r.toJson())
        assertTrue(r.sentCommands.isEmpty())
    }

    @Test
    fun successfulRunHasNoOpenFailure() {
        val r = probe(130)
        assertEquals(null, r.openFailure)
        assertTrue(r.toJson().contains("\"open_failure\":null"), r.toJson())
    }

    @Test
    fun pin16AboveGuardRefusesChannelButClosesCleanly() {
        val r = probe(12_400)
        assertEquals("STOPPED", r.result)
        assertFalse(r.channelOpened)
        assertTrue(r.lastError!!.contains("12400 mV"), r.lastError)
        assertTrue(ios.flatMap { it.lines }.none { it.startsWith("ato") || it.startsWith("atf") })
        assertTrue(ios.all { it.closed == 1 })
        assertEquals("ata=ACKED", r.closeAcks)
    }

    @Test
    fun guardRefusesAnythingOutsideTheS3Set() {
        val inner = FakeAdapterIo(clock, 130)
        val g = S3CommandGuardIo(inner)
        assertEquals(-1, g.bulkOut("att3 7 0 20000 5\r\n".toByteArray() + ByteArray(7), 100))
        assertEquals(-1, g.bulkOut("ats3 1 2 3\r\n".toByteArray(), 100))
        assertEquals(-1, g.bulkOut(byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte()), 100))
        assertTrue(inner.lines.isEmpty())
        assertEquals(3, g.refused.size)
        assertTrue(g.bulkOut("ati\r\n".toByteArray(), 100) > 0)
        assertEquals(listOf("ati"), g.sent)
    }
}

/** Records every byte the guard forwards (PR #52 review P1-1). */
private class RecordingIo : UsbBulkIo {
    val writes = mutableListOf<ByteArray>()
    val forwardedBytes: Int get() = writes.sumOf { it.size }
    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int { writes += bytes.copyOf(); return bytes.size }
    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = 0
    override fun close() {}
}

class S3CommandGuardWholeWriteTest {
    private fun a(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun assertRefused(bytes: ByteArray) {
        val inner = RecordingIo()
        val g = S3CommandGuardIo(inner)
        assertEquals(-1, g.bulkOut(bytes, 100))
        assertEquals(0, inner.forwardedBytes, "nothing may reach the adapter")
        assertEquals(1, g.refused.size)
        assertTrue(g.sent.isEmpty())
    }

    private fun assertAllowed(bytes: ByteArray, verb: String) {
        val inner = RecordingIo()
        val g = S3CommandGuardIo(inner)
        assertEquals(bytes.size, g.bulkOut(bytes, 100))
        assertEquals(listOf(verb), g.sent)
        assertTrue(inner.writes.single().contentEquals(bytes))
    }

    @Test
    fun exactProductWritesPass() {
        assertAllowed(a("\r\n\r\n"), "resync")
        assertAllowed(a("ati\r\n"), "ati")
        assertAllowed(a("atr 16 256\r\n"), "atr 16")
        assertAllowed(a("ata 65535\r\n"), "ata")
        assertAllowed(a("ato3 512 4800 0 258\r\n"), "ato3")
        for (s in listOf("7 1", "10 1", "12 0", "32 0", "22 0")) assertAllowed(a("ats3 $s\r\n"), "ats3")
        assertAllowed(a("atf3 1 0 1 259\r\n") + byteArrayOf(0, 0), "atf3")
        assertAllowed(a("atc3 260\r\n"), "atc3")
    }

    @Test
    fun allowedCommandWithTrailingJunkIsRefused() {
        assertRefused(a("ati\r\nX"))
        assertRefused(a("ata 300\r\n") + byteArrayOf(0))
        assertRefused(a("atc3 300\r\n\r\n"))
    }

    @Test
    fun secondCommandAppendedIsRefused() {
        assertRefused(a("ati\r\natt3 7 0 20000 301\r\n") + ByteArray(7))
        assertRefused(a("ata 300\r\nats3 1 2 301\r\n"))
        assertRefused(a("\r\n\r\nati\r\n"))
    }

    @Test
    fun wrongFilterSuffixIsRefused() {
        assertRefused(a("atf3 1 0 1 300\r\n"))                              // payload missing
        assertRefused(a("atf3 1 0 1 300\r\n") + byteArrayOf(0))             // too short
        assertRefused(a("atf3 1 0 1 300\r\n") + byteArrayOf(0, 0, 0))       // too long
        assertRefused(a("atf3 1 0 1 300\r\n") + byteArrayOf(0xFF.toByte(), 0)) // mask not pass-all
        assertRefused(a("atf3 1 0 1 300\r\n") + byteArrayOf(0, 0x80.toByte())) // pattern differs
        assertRefused(a("atf3 1 0 2 300\r\n") + byteArrayOf(0, 0, 0, 0))    // other filter shape
    }

    @Test
    fun embeddedCrLfAndMalformedLinesAreRefused() {
        assertRefused(a("at\ni\r\n"))
        assertRefused(a("ati\r\r\n"))
        assertRefused(a("ata\r300\r\n"))
        assertRefused(a("ati\n"))
        assertRefused(a("ati\r"))
        assertRefused(a("ati"))
        assertRefused(a("\r\n"))
        assertRefused(a("\r\n\r\n\r\n"))
        assertRefused(a("ata 255\r\n"))            // below product FIRST_SEQ
        assertRefused(a("ata 0300\r\n"))           // product never zero-pads
        assertRefused(a("ato3 4608 4800 0 300\r\n")) // flags differ from product
        assertRefused(a("ato3 512 10400 0 300\r\n"))
        assertRefused(a("ats3 12 10\r\n"))          // a K-line setting with another value
        assertRefused(a("ats3 7 2\r\n"))
        assertRefused(a("ats3 3 1\r\n"))            // LOOPBACK: the product does not send it
        assertRefused(a("ats3 12 0 300\r\n"))       // the product sends settings without a number
        assertRefused(a("ats3 12 0\r\n") + byteArrayOf(0))
        assertRefused(a("att3 7 0 20000 300\r\n") + ByteArray(7))
        assertRefused(ByteArray(0))
    }

    @Test
    fun oversizedWriteIsRefused() {
        assertRefused(a("ati\r\n") + ByteArray(S3CommandGuardIo.MAX_WRITE))
        assertRefused(ByteArray(4096) { 'a'.code.toByte() })
    }

    @Test
    fun productSessionSequencePassesThroughGuardUnchanged() {
        val clock = StepClock()
        val fake = FakeAdapterIo(clock, 130, numbered = true)
        val guard = S3CommandGuardIo(fake)
        val session = io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession(guard, clock)
        session.identify()
        session.openSsmTransport()
        session.close()
        assertTrue(guard.refused.isEmpty(), guard.refused.toString())
        assertEquals(listOf("resync", "ati", "atr 16", "ata", "atr 16", "ato3", "ats3", "ats3", "ats3", "ats3", "ats3", "atf3", "atc3", "ata"), guard.sent)
        assertEquals(true, session.closeReport?.confirmed)
    }
}
