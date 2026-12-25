package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534lab.bt.ElmRead
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The `elm-read` logic against the virtual ELM327; the Activity only adds the Bluetooth link. */
class ElmReadTest {
    private val config = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 400, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15)

    private class CountingClose(val elm: VirtualElm327) : ByteStreamLink by elm {
        val closes = AtomicInteger()
        override fun close() { closes.incrementAndGet(); elm.close() }
    }

    private fun run(elm: VirtualElm327, cycles: Int = 3, maxReadMs: Long = 10_000, hardLimitMs: Long = 20_000): List<String> {
        val link = CountingClose(elm)
        val lines = mutableListOf<String>()
        ElmRead(cycles, config, maxReadMs, hardLimitMs, synthetic = true).run(link, listOf("link" to "spp")) { lines += it }
        assertTrue(link.closes.get() >= 1, "always closed")
        assertEquals(1, lines.count { it.contains("\"type\":\"summary\"") })
        assertTrue(lines.last().contains("\"type\":\"summary\""))
        // Mode 01 only, whatever happens, and only the bitmaps and the fixed PIDs.
        val allowed = ElmRead.PIDS + listOf(0x00, 0x20, 0x40, 0x60)
        assertTrue(elm.busRequests.all { it.size == 2 && it[0].toInt() == 1 && it[1].toInt() in allowed })
        return lines
    }

    @Test
    fun reportsValuesReasonsAndTiming() {
        val lines = run(VirtualElm327())
        val s = lines.last()
        for (part in listOf("\"result\":\"READ_OK\"", "\"init\":\"OK\"", "\"protocol\":\"CAN_11BIT_500K\"", "\"bitmap\":\"OK\"", "\"link\":\"spp\"", "\"cycles\":3", "\"values\":21", "\"missing\":3",
            "\"services\":\"01\"", "\"synthetic\":true", "\"closed\":true", "\"echo_check\":true")) assertTrue(s.contains(part), "$part in $s")
        assertTrue(Regex("\"samples_per_s\":[0-9.]+").containsMatchIn(s) && Regex("\"cycle_ms_median\":[0-9.]+").containsMatchIn(s), s)
        assertEquals(9, lines.size)
        assertTrue(lines[0].contains("\"pid\":\"0C\"") && lines[0].contains("\"last\":1726") && lines[0].contains("\"values\":3"), lines[0])
        // Calculated load is not in the synthetic bitmap: a reason, not a zero.
        val load = lines.single { it.contains("\"pid\":\"04\"") }
        assertTrue(load.contains("\"values\":0") && load.contains("\"last\":null") && load.contains("\"NOT_SUPPORTED_BY_ECU\":3"), load)
        // No ECU id and nothing that could be a VIN.
        assertFalse(lines.any { it.contains("7E8") || it.contains("SYNTH0BD") })
    }

    @Test
    fun failedStartNamesTheReason() {
        val s = run(VirtualElm327(ecus = emptyList())).single()
        assertTrue(s.contains("\"result\":\"INIT_FAILED\"") && s.contains("\"init_error\":\"UNABLE_TO_CONNECT\"") && s.contains("\"values\":0"), s)
        val echo = run(VirtualElm327(quirks = Elm327Quirks(noEcho = true))).single()
        assertTrue(echo.contains("\"init_error\":\"ECHO_MISMATCH\""), echo)
    }

    @Test
    fun silenceAndLostLinkAreDistinguished() {
        val silent = VirtualElm327().also { e -> e.replyFilter = { l, t -> if (l.startsWith("01") && l != "0100") "NO DATA" else t } }
        assertTrue(run(silent, cycles = 1).last().contains("\"result\":\"NO_VALUES\""))
        val lost = VirtualElm327().also { e -> e.replyFilter = { l, t -> if (l == "0105") e.loseLink(); t } }
        val s = run(lost).last()
        assertTrue(s.contains("\"result\":\"LINK_LOST\"") && s.contains("\"end_error\":\"LINK_LOST\"") && s.contains("\"values\":2"), s)
    }

    @Test
    fun endedSessionNamesItsFirstCause() {
        val restarted = VirtualElm327()
        restarted.replyFilter = { l, t -> if (l == "0105") "LV RESET" else t }
        val s = run(restarted).last()
        assertTrue(s.contains("\"result\":\"SESSION_ENDED\"") && s.contains("\"end_error\":\"ADAPTER_RESET\"") && s.contains("\"values\":2"), s)
        // While addressing, i.e. outside a request.
        val addressing = VirtualElm327()
        addressing.replyFilter = { l, t -> if (l.startsWith("ATSH")) addressing.loseLink(); t }
        val a = run(addressing).last()
        assertTrue(a.contains("\"result\":\"LINK_LOST\"") && a.contains("\"end_error\":\"LINK_LOST\""), a)
        assertTrue(run(VirtualElm327()).last().contains("\"end_error\":null"))
    }

    @Test
    fun durationIsBounded() {
        val slow = VirtualElm327().also { e -> e.extraDelayMs = { l -> if (l.startsWith("010")) 60 else 0 } }
        val s = run(slow, cycles = 1_000, maxReadMs = 300).last()
        assertTrue(s.contains("\"result\":\"STOPPED_TIME_LIMIT\"") && s.contains("\"cycles_wanted\":100"), s)
        val stuck = VirtualElm327().also { e -> e.extraDelayMs = { l -> if (l == "0100") 60_000 else 0 } }
        val t0 = System.nanoTime()
        assertTrue(run(stuck, hardLimitMs = 500).last().contains("\"result\":\"STOPPED_TIME_LIMIT\""))
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L)
    }

    @Test
    fun withoutVehicleOkNothingIsOpened() {
        val s = ElmRead.refusedJson()
        assertTrue(s.contains("\"result\":\"REFUSED_NEEDS_VEHICLE_OK\"") && s.contains("\"opened\":false") && s.contains("\"type\":\"summary\""), s)
    }
}
