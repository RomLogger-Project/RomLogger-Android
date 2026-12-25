package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanCommandGuard.Verdict
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

private fun line(s: String, vararg payload: Int) = "$s\r\n".toByteArray(Charsets.US_ASCII) + ByteArray(payload.size) { payload[it].toByte() }

/** Byte-level allowlist: exact writes pass, everything else forwards zero bytes. */
class OpenPortCanCommandGuardTest {
    private class RecordingIo : UsbBulkIo {
        val writes = mutableListOf<ByteArray>()
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int { writes += bytes.copyOf(); return bytes.size }
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = 0
        override fun close() {}
    }

    private val permissive = TransmitPolicy { null }
    private val sending = OpenPortCanCommandGuard(allowTransmit = true)

    private fun assertAllowed(guard: OpenPortCanCommandGuard, write: ByteArray, verb: String) {
        val inner = RecordingIo()
        assertEquals(write.size, OpenPortCanGuardIo(inner, guard).bulkOut(write, 10), guard.check(write).toString())
        assertContentEquals(write, inner.writes.single())
        assertEquals(Verdict.Allowed(verb), guard.check(write))
    }

    private fun assertRefused(guard: OpenPortCanCommandGuard, write: ByteArray) {
        val inner = RecordingIo()
        val io = OpenPortCanGuardIo(inner, guard)
        assertEquals(-1, io.bulkOut(write, 10), "must refuse ${String(write, Charsets.ISO_8859_1)}")
        assertEquals(0, inner.writes.size)
        assertEquals(1, io.refusedWrites)
        assertEquals(emptyMap(), io.sentCounts)
    }

    private val mask = intArrayOf(0xFF, 0xFF, 0xFF, 0xFF)
    private fun fc(rx: Int, tx: Int, m: IntArray = mask) =
        m + intArrayOf(rx ushr 24 and 0xFF, rx ushr 16 and 0xFF, rx ushr 8 and 0xFF, rx and 0xFF, tx ushr 24 and 0xFF, tx ushr 16 and 0xFF, tx ushr 8 and 0xFF, tx and 0xFF)

    @Test fun `every permitted command form passes unchanged`() {
        val g = OpenPortCanCommandGuard()
        assertAllowed(g, "\r\n\r\n".toByteArray(), "resync")
        assertAllowed(g, line("ati"), "ati")
        assertAllowed(g, line("atr 16 256"), "atr")
        assertAllowed(g, line("ata 65535"), "ata")
        for (rate in listOf(500_000, 250_000)) for (flags in listOf(0, 256)) {
            assertAllowed(g, line("ato5 $flags $rate 0 300"), "ato5")
            assertAllowed(g, line("ato6 $flags $rate 0 300"), "ato6")
        }
        assertAllowed(g, line("atc6 300"), "atc6")
        assertAllowed(g, line("atf5 1 0 4 300", 0, 0, 0, 0, 0, 0, 0, 0), "atf5")
        assertAllowed(g, line("atf6 3 64 4 300", *fc(0x7E8, 0x7E0)), "atf6")
        assertAllowed(g, line("atf6 3 64 4 300", *fc(0x7EF, 0x7E7, intArrayOf(0, 0, 7, 0xFF))), "atf6")
        assertAllowed(g, line("atf6 3 320 4 300", *fc(0x18DAF110, 0x18DA10F1)), "atf6")
        assertAllowed(g, line("atk6 0 300"), "atk6")
        for (p in listOf(30, 31, 34, 35, 37)) {
            assertAllowed(g, line("ats6 $p 255"), "ats6")
            assertAllowed(g, line("atg6 $p 300"), "atg6")
        }
        assertAllowed(g, line("ats6 34 65535"), "ats6")
    }

    @Test fun `commands outside the list, wrong channels, rates and settings are refused`() {
        val refused = listOf(
            "atm6 100000 0 64 6 300", "atn6 0 300", "atl6 300", "atv 12 5000 300", "atv 12 -1 300", "atp 5 2 300", "atx 1", "atx 1 300",
            "atw3 51 300", "aty3 4 0 300", "atz 300", "atz", "tbi", "atr 12 300", "atr 17 300", "atr 16", "ata", "ata 255", "ata 65536", "ata 0300",
            "ato3 512 4800 0 300", "ato4 0 10400 0 300", "ato5 0 125000 0 300", "ato6 0 0 0 300", "ato6 0 500000 1 300",
            "ato6 2048 500000 0 300", "ato5 268435456 500000 0 300", "atk6 -1 300", "atg6 1 300", "atg5 30 300",
            "ats6 3 1", "ats6 1 250000", "ats5 30 0", "ats6 30 256", "ats6 30 65535", "ats6 37 -1", "ats6 30 0 300", "ats6 36 0", "ati 300", "ATI", " ati",
        )
        for (l in refused) for (g in listOf(OpenPortCanCommandGuard(), OpenPortCanCommandGuard(allowTransmit = true, policy = permissive))) assertRefused(g, line(l))
    }

    @Test fun `the whole write is judged, not its first line`() {
        val g = OpenPortCanCommandGuard(allowTransmit = true, policy = permissive)
        assertRefused(g, ByteArray(0))
        assertRefused(g, "ati".toByteArray())
        assertRefused(g, "ati\r".toByteArray())
        assertRefused(g, "\r\n".toByteArray())
        assertRefused(g, "\r\n\r\nati\r\n".toByteArray())
        assertRefused(g, line("ati") + line("atx 1"))
        assertRefused(g, line("ata 300", 0))
        assertRefused(g, "at\ni\r\n".toByteArray())
        assertRefused(g, line("ats6 30 0", 0))
        assertRefused(g, line("atf5 1 0 4 300", 0, 0, 0, 0, 0, 0, 0))
        assertRefused(g, line("atf5 1 0 4 300", 0, 0, 0, 0, 0, 0, 0, 0, 0))
        assertRefused(g, line("atf5 1 0 5 300", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        // announced 6 bytes, a second command smuggled behind them
        assertRefused(g, line("att6 6 64 1000000 300", 0, 0, 7, 0xE0, 1, 0x0C) + line("atx 1"))
        assertRefused(g, line("att6 5 64 1000000 300", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(g, line("att6 7 64 1000000 300", 0, 0, 7, 0xE0, 1, 0x0C))
    }

    @Test fun `flow control filters only for one exact OBD-II id pair`() {
        val g = sending
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x7E8, 0x7E1)))                          // pair does not match
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x7E7, 0x7DF)))                          // functional id
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x12B, 0x123)))                          // not a diagnostic id
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x7E8, 0x7E0, intArrayOf(0, 0, 0, 0))))  // matches every ECU
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x7E8, 0x7E0, intArrayOf(0, 0, 7, 0xF8))))
        assertRefused(g, line("atf6 3 320 4 300", *fc(0x18DAF110, 0x18DA11F1)))
        assertRefused(g, line("atf6 3 64 4 300", *fc(0x18DAF110, 0x18DA10F1)))                // 29-bit ids without the flag
        assertRefused(g, line("atf6 1 0 4 300", 0, 0, 0, 0, 0, 0, 0, 0))                      // pass filter on ISO15765
        assertRefused(g, line("atf5 3 0 4 300", *fc(0x7E8, 0x7E0)))
    }

    @Test fun `no-transmit guard refuses every att, read-only guard passes OBD reads`() {
        val read = line("att6 6 64 1000000 300", 0, 0, 7, 0xE0, 0x01, 0x0C)
        val rawRead = line("att5 7 0 1000000 300", 0, 0, 7, 0xDF, 0x02, 0x01, 0x0C)
        val none = OpenPortCanCommandGuard(allowTransmit = false, policy = permissive)
        assertRefused(none, read)
        assertRefused(none, rawRead)
        assertAllowed(sending, read, "att6")
        assertAllowed(sending, rawRead, "att5")
        assertRefused(sending, line("att6 6 64 5000001 300", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(sending, line("att6 6 64 0 300", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(sending, line("att6 6 128 1000000 300", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(sending, line("att6 6 64 300", 0, 0, 7, 0xE0, 1, 0x0C)) // number would be read as the budget
        assertRefused(sending, line("att6 6 64 1000000", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(sending, line("att6 4 64 1000000 300", 0, 0, 7, 0xE0))
        assertRefused(sending, line("att3 6 0 1000000 300", 0x80, 0x10, 0xF0, 0x01, 0xBF, 0x40))
    }

    @Test fun `writing services stay refused under any policy`() {
        val g = OpenPortCanCommandGuard(allowTransmit = true, policy = permissive)
        for (sid in listOf(0x04, 0x08, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x31, 0x34, 0x36, 0x3D, 0x85, 0xB0, 0xB8)) {
            assertRefused(g, line("att6 6 64 1000000 300", 0, 0, 7, 0xE0, sid, 0x01))
            assertRefused(g, line("att5 7 0 1000000 300", 0, 0, 7, 0xE0, 0x02, sid, 0x01))
        }
        assertRefused(g, line("att5 12 0 1000000 300", 0, 0, 7, 0xE0, 0x10, 0x0A, 0x01, 0, 0, 0, 0, 0)) // first frame
        assertRefused(g, line("att5 12 0 1000000 300", 0, 0, 7, 0xE0, 0x21, 0x2E, 0, 0, 0, 0, 0, 0))    // consecutive frame
        // A policy decides about what the floor leaves open …
        val identifier = line("att6 7 64 1000000 300", 0, 0, 7, 0xE0, 0x22, 0x10, 0x00)
        assertAllowed(g, identifier, "att6")
        assertRefused(sending, identifier)
        // … and one that fails refuses.
        assertRefused(OpenPortCanCommandGuard(allowTransmit = true, policy = { error("broken") }), identifier)
    }

    @Test fun `plain dialect accepts only lines without number and budget`() {
        val g = OpenPortCanCommandGuard(OpenPortCanDialect.PLAIN, allowTransmit = true)
        assertAllowed(g, line("ato6 0 500000 0"), "ato6")
        assertAllowed(g, line("att6 6 64", 0, 0, 7, 0xE0, 1, 0x0C), "att6")
        assertRefused(g, line("ato6 0 500000 0 300"))
        assertRefused(g, line("att6 6 64 1000000", 0, 0, 7, 0xE0, 1, 0x0C))
        assertRefused(g, line("att6 6 64", 0, 0, 7, 0xE0, 4, 0x0C))
        assertIs<Verdict.Refused>(g.check(line("atx 1")))
    }
}
