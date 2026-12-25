package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ProbeClock : Clock {
    var now = 1_000_000L
    override fun nowMs(): Long = now
}

/** What the fake adapter does wrong, if anything; shared by all sessions of one run. */
private class Behaviour(
    var numbered: Boolean = true,
    /** Pin 16 readings in order; the last one repeats. Null = `are 19`. */
    val pin16: ArrayDeque<Int> = ArrayDeque(listOf(130)),
    var acceptsSecondOpen: Boolean = false,
    var ignoresSettings: Boolean = false,
    /** Stops answering after a line with this prefix, until the pipe is opened again. */
    var muteAfter: String? = null,
    /** Vanishes for good on a line with this prefix. */
    var vanishOn: String? = null,
    /** Raw record delivered once a filter is set. */
    var recordAfterFilter: ByteArray? = null,
) {
    var vanished = false
    val lines = mutableListOf<String>()
    var opened = 0
    var closed = 0
}

/** SYNTHETIC adapter for channels 5 and 6 without any bus, from the public command description. */
private class FakeCanAdapterIo(private val clock: ProbeClock, private val b: Behaviour) : UsbBulkIo {
    private val out = ArrayDeque<Byte>()
    private val open = mutableSetOf<Char>()
    private val config = mutableMapOf<String, String>()
    private var filters = 0
    private var mute = false

    init { b.opened++ }

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (b.vanished) return -1
        val line = String(bytes, Charsets.ISO_8859_1).substringBefore("\r\n")
        if (line.isEmpty()) return bytes.size
        b.lines += line
        if (b.vanishOn?.let { line.startsWith(it) } == true) { b.vanished = true; return -1 }
        val t = line.split(' ')
        val seq = if (b.numbered) " ${t.last()}" else ""
        val ch = t[0].getOrNull(3) ?: '-'
        when (t[0].take(3)) {
            "ati" -> reply("ari main code version : 1.17.4877")
            "atr" -> { val mv = if (b.pin16.size > 1) b.pin16.poll() else b.pin16.peek(); reply(if (mv < 0) "are 19$seq" else "arr 16 $mv$seq") }
            "ata" -> { open.clear(); reply("aro$seq") }
            "ato" -> reply(if (open.add(ch) || b.acceptsSecondOpen) "aro$seq" else "are 20$seq")
            "atc" -> { open.remove(ch); reply("aro$seq") }
            "atf" -> {
                reply("arf$ch ${filters++}$seq")
                b.recordAfterFilter?.forEach { out.add(it) }
                b.recordAfterFilter = null
            }
            "atk" -> reply("aro$seq")
            "ats" -> { if (!b.ignoresSettings) config[t[1]] = t[2]; reply("aro") }
            "atg" -> reply("arg$ch ${t[1]} ${config[t[1]] ?: "0"}$seq")
        }
        if (b.muteAfter?.let { line.startsWith(it) } == true) mute = true
        return bytes.size
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (b.vanished) return -1
        if (out.isEmpty()) { clock.now += timeoutMs; return 0 }
        var n = 0
        while (n < buffer.size && n < 64 && out.isNotEmpty()) buffer[n++] = out.poll()
        return n
    }

    override fun close() { b.closed++ }

    private fun reply(s: String) { if (!mute) "$s\r\n".toByteArray(Charsets.US_ASCII).forEach { out.add(it) } }
}

class CanAdapterProbeTest {
    private val clock = ProbeClock()
    private val reported = mutableListOf<CanAdapterProbe.Step>()

    private fun run(b: Behaviour, permission: Boolean = true): CanAdapterProbe.Result {
        val r = CanAdapterProbe(permission, UsbBulkIoFactory { FakeCanAdapterIo(clock, b) }, clock).run { reported += it }
        assertEquals(b.opened, b.closed, "every pipe opened is closed")
        assertTrue(b.lines.none { it.startsWith("att") || it.startsWith("atm") || it.startsWith("atv") }, b.lines.toString())
        assertEquals(r.steps, reported, "each step was reported as it finished")
        assertTrue(r.summaryJson().length < 2_000, "fits one logcat line")
        assertTrue(r.summaryJson().contains("\"transmit_commands\":0"))
        return r
    }

    private fun CanAdapterProbe.Result.failed() = steps.filter { it.result == CanAdapterProbe.FAIL }.map { it.item }

    @Test
    fun healthyAdapterPassesAllItemsAndIsReopened() {
        for (numbered in listOf(true, false)) {
            reported.clear()
            val b = Behaviour(numbered)
            val r = run(b)
            assertEquals("PASS", r.result, r.steps.joinToString("\n"))
            assertEquals(setOf("a1", "a2", "a3", "a4", "a5", "a8"), r.steps.map { it.item }.toSet())
            assertEquals(numbered, r.adapterNumbersReplies)
            assertEquals(listOf("ata=ACKED", "ata=ACKED"), r.closeAcks)
            assertEquals(2, b.opened)
            assertEquals(0, r.refusedWrites)
            assertEquals(130, r.pin16Millivolts)
            // every channel open is preceded directly by a pin 16 reading
            b.lines.forEachIndexed { i, l -> if (l.startsWith("ato")) assertTrue(b.lines[i - 1].startsWith("atr 16"), l) }
        }
    }

    @Test
    fun vehicleVoltageStopsBeforeAnyChannel() {
        val b = Behaviour(pin16 = ArrayDeque(listOf(12_400)))
        val r = run(b)
        assertEquals("STOPPED_VEHICLE_VOLTAGE", r.result)
        assertEquals(12_400, r.pin16Millivolts)
        assertTrue(b.lines.none { it.startsWith("ato") })
        assertEquals(1, b.opened, "no second session")
        assertEquals(listOf("ata=ACKED"), r.closeAcks)
    }

    @Test
    fun vehiclePluggedInDuringTheRunStopsIt() {
        // open, item a1, first CAN open, answering, then the vehicle appears
        val b = Behaviour(pin16 = ArrayDeque(listOf(130, 130, 130, 130, 12_400)))
        val r = run(b)
        assertEquals("STOPPED_VEHICLE_VOLTAGE", r.result)
        assertEquals(listOf("ato5 0 500000 0"), b.lines.filter { it.startsWith("ato") }.map { it.substringBeforeLast(' ') })
        assertEquals(1, b.opened)
    }

    @Test
    fun vehicleSeenByAnIntermediateReadingStopsIt() {
        // open, item a1, first CAN open, then the reading after its close
        val b = Behaviour(pin16 = ArrayDeque(listOf(130, 130, 130, 12_400)))
        val r = run(b)
        assertEquals("STOPPED_VEHICLE_VOLTAGE", r.result)
        assertEquals(listOf("a2"), r.failed())
        assertEquals(1, b.lines.count { it.startsWith("ato") })
    }

    @Test
    fun unreadableVoltageStops() {
        val b = Behaviour(pin16 = ArrayDeque(listOf(-1)))
        val r = run(b)
        assertEquals("STOPPED", r.result)
        assertNull(r.pin16Millivolts)
        assertTrue(b.lines.none { it.startsWith("ato") })
    }

    @Test
    fun deviationsAreNamedAndTheRunGoesOn() {
        val r = run(Behaviour(acceptsSecondOpen = true, ignoresSettings = true))
        assertEquals("FAIL", r.result)
        assertEquals(listOf("a3", "a3", "a5", "a5", "a5", "a5", "a5"), r.failed())
        assertTrue(r.steps.last { it.item == "a5" }.detail.contains("wrote 2, read 0"))
    }

    @Test
    fun aReceivedRecordFailsTheSilenceItem() {
        val record = byteArrayOf(0x61, 0x72, 0x35, 10, 0, 0, 0, 0, 1, 0, 0, 1, 0x23, 0x55)
        val r = run(Behaviour(recordAfterFilter = record))
        assertEquals(listOf("a4"), r.failed())
        assertEquals(1, r.receivedRecords)
        assertFalse(r.steps.any { it.detail.contains("55") }, "no message content in the report")
    }

    @Test
    fun adapterThatFallsSilentAtACloseIsReopened() {
        val b = Behaviour(muteAfter = "atc5") // D7
        val r = run(b)
        assertEquals("FAIL", r.result)
        assertEquals("a2", r.failed().single())
        assertTrue(r.steps.any { it.result == CanAdapterProbe.NOT_RUN })
        assertTrue(r.steps.filter { it.item == "a8" }.all { it.result == CanAdapterProbe.PASS }, "a fresh session answers")
        assertFalse(r.closeConfirmed)
        assertEquals(2, b.opened)
    }

    @Test
    fun vanishedAdapterStopsWithoutCrash() {
        val r = run(Behaviour(vanishOn = "atf5"))
        assertEquals("STOPPED", r.result)
        assertFalse(r.closeConfirmed)
        assertTrue(r.lastError!!.startsWith("a8 open"), r.lastError)
    }

    @Test
    fun noPermissionOpensNothing() {
        val b = Behaviour()
        val r = run(b, permission = false)
        assertEquals("BLOCKED_NO_PERMISSION", r.result)
        assertEquals(0, b.opened)
        assertTrue(r.steps.isEmpty())
    }

    @Test
    fun openFailureKeepsItsReason() {
        val r = CanAdapterProbe(true, UsbBulkIoFactory { throw java.io.IOException("claimInterface failed (forced)") }, clock).run()
        assertEquals("STOPPED", r.result)
        assertTrue(r.summaryJson().contains("claimInterface failed (forced)"), r.summaryJson())
        assertTrue(r.closeAcks.isEmpty())
        assertFalse(r.closeConfirmed)
    }

    @Test
    fun failedReopenIsNotReportedAsClosed() {
        val b = Behaviour()
        var opens = 0
        val r = CanAdapterProbe(true, UsbBulkIoFactory {
            if (opens++ > 0) throw java.io.IOException("openDevice failed")
            FakeCanAdapterIo(clock, b)
        }, clock).run()
        assertEquals("STOPPED", r.result)
        assertEquals(listOf("ata=ACKED"), r.closeAcks, "only the first session was closed")
        assertTrue(r.lastError!!.contains("openDevice failed"))
    }
}
