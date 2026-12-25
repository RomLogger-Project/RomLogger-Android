package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.j2534.stream.BleUartProfiles
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.GattCharacteristicInfo
import io.github.zawa356.romlogger.j2534.stream.GattServiceInfo
import io.github.zawa356.romlogger.j2534lab.bt.AdapterIdentify
import io.github.zawa356.romlogger.j2534lab.bt.BtDevice
import io.github.zawa356.romlogger.j2534lab.bt.BtLinkKind
import io.github.zawa356.romlogger.j2534lab.bt.BtReport
import io.github.zawa356.romlogger.j2534lab.bt.BtType
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** All addresses are made up (locally administered). */
class BtReportTest {
    private val salt = "00112233".toByteArray()
    private val fff0 = BleUartProfiles.uuid16(0xFFF0)
    private val adapter = BtDevice("02:00:00:00:00:01", "VEEPEAK", BtType.DUAL, bonded = true, services = setOf(BtReport.SPP_UUID))
    private val headset = BtDevice("02:00:00:00:00:02", "Someone's headset", BtType.CLASSIC, bonded = true)
    private val bleOnly = BtDevice("02:00:00:00:00:03", null, BtType.LE, bonded = false, scanned = true, services = setOf(fff0))
    private val stranger = BtDevice("02:00:00:00:00:04", "Neighbour's watch", BtType.LE, bonded = false, scanned = true)

    @Test
    fun reportHasNoNamesOrAddresses() {
        val list = BtReport.merge(listOf(headset, adapter), listOf(stranger, bleOnly), salt)
        val lines = BtReport.listLines(list, salt, scannedTotal = 2)
        assertEquals(4, lines.size, "a scanned device without an OBD hint is only counted")
        for (secret in listOf("02:00", "VEEPEAK", "headset", "Neighbour", "Someone")) {
            assertFalse(lines.any { it.contains(secret) }, secret)
        }
        assertTrue(lines[0].contains("\"vendor_hint\":\"veepeak\"") && lines[0].contains("\"radio\":\"dual\"") && lines[0].contains("\"spp\":true"), lines[0])
        assertTrue(lines[1].contains("\"ble_profile\":\"fff0\"") && lines[1].contains("\"default_link\":\"ble\""), lines[1])
        assertTrue(lines[2].contains("\"obd_like\":false"), lines[2])
        assertTrue(lines[3].contains("\"result\":\"FOUND\"") && lines[3].contains("\"scan_devices_total\":2"), lines[3])
        assertFalse(adapter.toString().contains("02:"))
    }

    @Test
    fun emptyListing() {
        val s = BtReport.listLines(emptyList(), salt, null).single()
        assertTrue(s.contains("\"result\":\"NO_OBD_LIKE\"") && s.contains("\"scan\":false"), s)
    }

    @Test
    fun idIsStableSaltedAndShort() {
        val id = BtReport.shortId(salt, adapter.address)
        assertEquals(6, id.length)
        assertEquals(id, BtReport.shortId(salt, adapter.address.lowercase()))
        assertNotEquals(id, BtReport.shortId("other".toByteArray(), adapter.address))
    }

    @Test
    fun mergeJoinsSightingsAndOrderDoesNotDependOnInput() {
        val seenInScan = BtDevice(adapter.address, "VEEPEAK", BtType.UNKNOWN, bonded = false, scanned = true, services = setOf(fff0))
        val a = BtReport.merge(listOf(headset, adapter), listOf(seenInScan, bleOnly), salt)
        val b = BtReport.merge(listOf(adapter, headset), listOf(bleOnly, seenInScan), salt)
        assertEquals(a.map { it.address }, b.map { it.address })
        val d = a.single { it.address == adapter.address }
        assertTrue(d.bonded && d.scanned && d.hasSpp && d.type == BtType.DUAL)
        assertEquals("fff0", d.profileId)
    }

    @Test
    fun connectionChoice() {
        val list = BtReport.merge(listOf(adapter, headset), listOf(bleOnly), salt)
        fun refused(c: BtReport.Choice) = (c as BtReport.Choice.Refused).result
        fun kind(c: BtReport.Choice) = (c as BtReport.Choice.Connect).link
        assertEquals("LIST_FIRST", refused(BtReport.choose(null, 0, null, false)))
        assertEquals("BAD_INDEX", refused(BtReport.choose(list, -1, null, false)))
        assertEquals("BAD_INDEX", refused(BtReport.choose(list, 3, null, false)))
        assertEquals(BtLinkKind.SPP, kind(BtReport.choose(list, 0, null, false)))
        assertEquals(BtLinkKind.BLE, kind(BtReport.choose(list, 0, "ble", false)))
        assertEquals(BtLinkKind.BLE, kind(BtReport.choose(list, 1, "auto", false)))
        assertEquals("NOT_BONDED", refused(BtReport.choose(list, 1, "spp", false)))
        assertEquals("NOT_OBD_LIKE", refused(BtReport.choose(list, 2, null, false)))
        assertEquals(BtLinkKind.SPP, kind(BtReport.choose(list, 2, null, true)))
        assertEquals("BAD_LINK", refused(BtReport.choose(list, 0, "tcp", false)))
    }

    @Test
    fun gattLayoutIsCompact() {
        val s = GattServiceInfo(fff0, listOf(GattCharacteristicInfo(0, BleUartProfiles.uuid16(0xFFF1), canNotify = true),
            GattCharacteristicInfo(1, BleUartProfiles.uuid16(0xFFF2), canWrite = true, canWriteNoResponse = true)))
        assertEquals(listOf("fff0:fff1/n,fff2/wW"), BtReport.gattLayout(listOf(s)))
    }
}

class AdapterIdentifyTest {
    /** Answers each command with the next scripted reply, one piece per read; null = silence. */
    private class Scripted(private vararg val replies: String?) : ByteStreamLink {
        override val kind = "fake"
        val sent = mutableListOf<String>()
        private val pending = ArrayDeque<Char>()
        override fun write(bytes: ByteArray) {
            sent += String(bytes, Charsets.US_ASCII)
            replies.getOrNull(sent.size - 1)?.let { pending.addAll(it.toList()) }
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (pending.isEmpty()) { Thread.sleep(minOf(timeoutMs, 5).toLong()); return 0 }
            val n = minOf(5, pending.size, buffer.size)
            repeat(n) { buffer[it] = pending.removeFirst().code.toByte() }
            return n
        }

        override fun close() {}
    }

    @Test
    fun sendsOnlyTheTwoIdentificationCommands() {
        val link = Scripted("ATI\r\rELM327 v1.5\r\r>", "AT@1\rOBDII to RS232 Interpreter\r\r>")
        val r = AdapterIdentify.run(link)
        assertEquals(listOf("ATI\r", "AT@1\r"), link.sent)
        assertEquals("1.5", r.elmVersion)
        assertEquals(listOf("ELM327 v1.5", "OBDII to RS232 Interpreter"), r.replies.map { it.text })
        assertTrue(r.identified && r.replies.all { it.complete })
    }

    @Test
    fun silenceOrAMissingPromptStopsAfterTheFirstCommand() {
        for (reply in listOf(null, "ELM3")) {
            val link = Scripted(reply)
            val r = AdapterIdentify.run(link, replyTimeoutMs = 40)
            assertEquals(1, link.sent.size)
            assertFalse(r.identified)
            assertNull(r.elmVersion)
        }
    }

    @Test
    fun endlessGarbageIsBoundedAndUnknownCommandIsNoIdentity() {
        assertEquals(1, AdapterIdentify.run(Scripted("x".repeat(5_000))).replies.size)
        assertFalse(AdapterIdentify.run(Scripted("?\r\r>", "?\r\r>")).identified)
    }

    @Test
    fun aLostConnectionIsNotSwallowed() {
        val broken = object : ByteStreamLink {
            override val kind = "fake"
            override fun write(bytes: ByteArray) {}
            override fun read(buffer: ByteArray, timeoutMs: Int): Int = throw IOException("gone")
            override fun close() {}
        }
        assertFailsWith<IOException> { AdapterIdentify.run(broken) }
    }

    @Test
    fun repliesAreMasked() {
        assertEquals("dev # sn # id #", AdapterIdentify.clean("dev 02:00:00:00:00:01 sn 12345678 id 0A1B2C3D4E\r", "ATI"))
        assertEquals("ELM327 v2.1", AdapterIdentify.clean("ATI\r\u0000ELM327 v2.1\r\r", "ATI"))
    }
}
