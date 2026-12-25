package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.maker.ManufacturerCatalog
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Elm327AllowlistAndParserTest {
    private val dest = Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7E0)
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun parse(text: String, f: Elm327Framing = Elm327Framing.CAN_11BIT, headers: Boolean = true) =
        Elm327ReplyParser.parse(Elm327ReplyParser.lines(text, "010C"), f, headers, "ELM327V1.5")

    private fun errorOf(text: String, f: Elm327Framing = Elm327Framing.CAN_11BIT, headers: Boolean = true) =
        assertIs<Elm327Reply.Failed>(parse(text, f, headers), text).error

    private fun payloads(text: String, f: Elm327Framing = Elm327Framing.CAN_11BIT, headers: Boolean = true) =
        assertIs<Elm327Reply.Messages>(parse(text, f, headers), text).messages

    @Test
    fun forbiddenAdapterCommandsAreRefused() {
        val forbidden = listOf(
            "ATPPS", "ATPP0CSV23", "ATPPFFON", "ATWM8110F13E", "ATSW01", "ATSW96", "ATSW", "ATBRD10", "ATBRT0F", "ATLP", "ATMA", "ATMR10", "ATMT10",
            "ATSP6", "ATSP00", "ATTP0", "ATTPA", "ATCAF0", "ATFCSM1", "ATFCSH7E0", "ATRTR", "ATBI", "ATFI", "ATSI", "ATIIA01", "ATSD55", "ATCEA10",
            "ATSH000", "ATSH7E8", "ATSH123", "ATSH8110F1", "ATSHDB33F2", "ATCRA123", "ATCRA7E0", "ATCRA18DA10F1", "ATCRA", "ATSH7E0", "ATCRA7E8", "ATCP18", "ATFCSM0", "ATST00", "ATCP1F", "ATR0",
            "STPX", "STP33", "", "\r", "ATI\r04", "ATI 04", "atz", "ATZ0", "04", "0100",
        )
        for (l in forbidden) assertNotNull(Elm327Allowlist.checkAt(l), l)
        for (l in listOf("ATZ", "ATSW00", "ATTP1", "ATTP6")) assertNull(Elm327Allowlist.checkAt(l), l)
    }

    @Test
    fun addressingIsLimitedToTheSelectedPair() {
        val abs = Elm327Address.manufacturer(0x784, 0x785)!!
        assertEquals(setOf("ATSH784", "ATCRA785", "ATFCSH784", "ATFCSD300000", "ATFCSM1", "ATFCSM0", "ATCEA"), Elm327Allowlist.pairCommands(abs))
        for (l in Elm327Allowlist.pairCommands(abs)) assertNull(Elm327Allowlist.checkAt(l, abs), l)
        for (l in listOf("ATSH7E0", "ATCRA784", "ATFCSH785", "ATFCSH7DF", "ATFCSD310000", "ATFCSD300000AA", "ATFCSM2", "ATCFC0", "ATCEA07")) assertNotNull(Elm327Allowlist.checkAt(l, abs), l)
        val gearbox = Elm327Address.manufacturer(0x18DA1EF1, 0x18DAF11E)!!
        assertEquals(setOf("ATCP18", "ATSHDA1EF1", "ATCRA18DAF11E", "ATFCSM0", "ATCEA"), Elm327Allowlist.pairCommands(gearbox))
        assertEquals(setOf("ATSH7DF", "ATCRA7E9", "ATFCSM0", "ATCEA"), Elm327Allowlist.pairCommands(Elm327Address.obd(0x7E9, functional = true, extended = false)!!))
        val bmw = Elm327Address.manufacturer(0x6F1, 0x607, 0x07)!!
        assertEquals(setOf("ATSH6F1", "ATCRA607", "ATFCSH6F1", "ATFCSD07300000", "ATFCSM1", "ATFCSM0", "ATCEA07"), Elm327Allowlist.pairCommands(bmw))
        for ((q, r) in listOf(0x7DF to 0x7E8, 0x7E8 to 0x7E0, 0x123 to 0x12B, 0x784 to 0x784, 0x784 to 0x100, 0x18DB33F1 to 0x18DAF110, 0x18DA1EF1 to 0x18DAF110, 0 to 8)) {
            assertNull(Elm327Address.manufacturer(q, r), "%X".format(q))
        }
        assertNull(Elm327Address.obd(0x785, functional = false, extended = false))
        // Every shipped definition can be addressed.
        val ecus = ManufacturerCatalog.loadAll().flatMap { it.ecus }
        assertEquals(emptyList(), ecus.filter { Elm327Address.of(it) == null })
    }

    @Test
    fun framesOfAPairOutsideTheObdRangeNeedThatPair() {
        val l = Elm327ReplyParser.lines("785 03 61 05 7D 00 00 00 00", null)
        assertEquals(Elm327Error.UNPARSEABLE, assertIs<Elm327Reply.Failed>(Elm327ReplyParser.parse(l, Elm327Framing.CAN_11BIT, true)).error)
        assertEquals(0x785, assertIs<Elm327Reply.Messages>(Elm327ReplyParser.parse(l, Elm327Framing.CAN_11BIT, true, responseId = 0x785)).messages.single().ecu)
    }

    @Test
    fun outerLimitHoldsEvenForAPolicyThatAllowsEverything() {
        val anything = Elm327RequestPolicy { _, _ -> null }
        for (sid in 0..0xFF) {
            assertEquals(sid !in Elm327Allowlist.READ_SERVICES, Elm327Allowlist.checkRequest(b(sid, 0), dest, anything) != null, "service %02X".format(sid))
        }
        for (sid in listOf(0x04, 0x08, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x31, 0x34, 0x36, 0x3B, 0x3D, 0x3E, 0x85)) assertNotNull(Elm327Allowlist.checkRequest(b(sid), dest, anything))
        assertNotNull(Elm327Allowlist.checkRequest(ByteArray(0), dest, anything))
        assertNotNull(Elm327Allowlist.checkRequest(b(1, 1, 2, 3, 4, 5, 6, 7), dest, anything))
        assertNull(Elm327Allowlist.checkRequest(b(0x22, 0xF1, 0x90), dest, anything))
        assertNotNull(Elm327Allowlist.checkRequest(b(0x22, 0xF1, 0x90), dest, Elm327RequestPolicy.STANDARD_OBD))
    }

    @Test
    fun singleFramesWithAndWithoutSpacesEchoAndLinefeeds() {
        for (t in listOf("7E8 04 41 0C 1A F8 00 00 00 \r\r", "010C\r7E804410C1AF8000000\r\r", "01 0C\r\n7E804410C1AF8\r\n\r\n", "SEARCHING...\r7E804410C1AF8AAAAAA\r", "SEARCHING...7E804410C1AF8AAAAAA\r")) {
            val m = payloads(t).single()
            assertEquals(0x7E8, m.ecu)
            assertContentEquals(b(0x41, 0x0C, 0x1A, 0xF8), m.payload)
        }
    }

    @Test
    fun anySingleOrDoubleLostCharacterOfAPaddedFrameIsNoticed() {
        val whole = "7E804410C1AF8000000"
        for (cut in 1..2) for (i in 0..whole.length - cut) {
            assertIs<Elm327Reply.Failed>(parse(whole.removeRange(i, i + cut)), "lost $cut at $i")
        }
    }

    @Test
    fun interleavedMultiFrameAnswersOfTwoEcus() {
        val m = payloads("7E8 10 0A 49 02 01 53 59 4E\r7E9 10 08 49 02 01 41 42 43\r7E9 21 44 45 00 00 00 00 00\r7E8 21 54 48 31 32 00 00 00\r")
        assertEquals(listOf(0x7E9, 0x7E8), m.map { it.ecu })
        assertContentEquals(b(0x49, 2, 1, 0x41, 0x42, 0x43, 0x44, 0x45), m[0].payload)
        assertContentEquals(b(0x49, 2, 1, 0x53, 0x59, 0x4E, 0x54, 0x48, 0x31, 0x32), m[1].payload)
    }

    @Test
    fun brokenMultiFrameAnswersYieldNothing() {
        val ff = "7E8 10 14 49 02 01 53 59 4E\r"
        assertEquals(Elm327Error.INCOMPLETE, errorOf(ff))
        assertEquals(Elm327Error.INCOMPLETE, errorOf(ff + "7E8 21 54 48 31 32 33 34 35\r"))
        assertEquals(Elm327Error.INCOMPLETE, errorOf(ff + "7E8 22 54 48 31 32 33 34 35\r"))
        assertEquals(Elm327Error.INCOMPLETE, errorOf("7E8 21 54 48 31 32 33 34 35\r"))
        assertEquals(Elm327Error.INCOMPLETE, errorOf(ff + ff))
    }

    @Test
    fun twentyNineBitAndKLineFrames() {
        val c = payloads("18 DA F1 10 04 41 0C 1A F8 00 00 00\r", Elm327Framing.CAN_29BIT).single()
        assertEquals(0x18DAF110, c.ecu)
        val iso = payloads("48 6B 10 41 0C 1A F8 22\r", Elm327Framing.ISO9141).single()
        assertEquals(0x10, iso.ecu)
        assertContentEquals(b(0x41, 0x0C, 0x1A, 0xF8), iso.payload)
        assertContentEquals(iso.payload, payloads("BUS INIT: OK\r84 F1 10 41 0C 1A F8 E4\r", Elm327Framing.KWP).single().payload)
        assertEquals(Elm327Error.UNPARSEABLE, errorOf("48 6B 10 41 0C 1A F9 22\r", Elm327Framing.ISO9141))
        assertEquals(Elm327Error.UNPARSEABLE, errorOf("68 6A F1 01 0C D0\r", Elm327Framing.ISO9141))
        assertEquals(Elm327Error.UNPARSEABLE, errorOf("7E0 02 01 0C\r")) // a request id
    }

    @Test
    fun repliesWithoutHeaders() {
        assertContentEquals(b(0x41, 0x0C, 0x1A, 0xF8), payloads("41 0C 1A F8\r", headers = false).single().payload)
        assertContentEquals(b(0x49, 2, 1, 0x53, 0x59, 0x4E, 0x54, 0x48), payloads("008\r0: 49 02 01 53 59 4E\r1: 54 48 00 00 00 00 00\r", headers = false).single().payload)
        assertEquals(Elm327Error.AMBIGUOUS, errorOf("41 0C 1A F8\r41 0C 00 00\r", headers = false))
        assertEquals(Elm327Error.INCOMPLETE, errorOf("014\r0: 49 02 01 53 59 4E\r1: 54 48 31 32 33 34 35\r", headers = false))
        assertEquals(Elm327Error.INCOMPLETE, errorOf("014\r0: 49 02 01 53 59 4E\r2: 54 48 31 32 33 34 35\r", headers = false))
    }

    @Test
    fun everyAdapterMessageHasItsOwnMeaning() {
        val table = mapOf(
            "NO DATA" to Elm327Error.NO_DATA, "SEARCHING...\rUNABLE TO CONNECT" to Elm327Error.UNABLE_TO_CONNECT, "CAN ERROR" to Elm327Error.CAN_ERROR,
            "BUS INIT: ...ERROR" to Elm327Error.BUS_INIT_ERROR, "BUS INIT: ERROR" to Elm327Error.BUS_INIT_ERROR, "BUS BUSY" to Elm327Error.BUS_ERROR,
            "FB ERROR" to Elm327Error.BUS_ERROR, "STOPPED" to Elm327Error.STOPPED, "7E8 04 41 0C BUFFER FULL" to Elm327Error.BUFFER_FULL,
            "7E8 04 41 0C 1A F8 00 00 00\rBUFFER FULL" to Elm327Error.BUFFER_FULL, "7E8 04 41 0C 1A F8 00 00 00 <RX ERROR" to Elm327Error.RX_ERROR,
            "48 6B 10 41 0C 1A F8 00 <DATA ERROR" to Elm327Error.DATA_ERROR, "?" to Elm327Error.NOT_UNDERSTOOD, "ERR94" to Elm327Error.ADAPTER_ERROR,
            "LV RESET" to Elm327Error.ADAPTER_RESET, "ELM327 v1.5" to Elm327Error.ADAPTER_RESET, "" to Elm327Error.UNPARSEABLE, "HELLO" to Elm327Error.UNPARSEABLE,
            "NO DAT" to Elm327Error.UNPARSEABLE,
        )
        for ((text, e) in table) assertEquals(e, errorOf(text), text)
        // None of them claims that the ECU lacks the parameter.
        val claims = setOf("NOT_SUPPORTED_BY_ECU", "POSSIBLY_UNSUPPORTED", "NOT_DEFINED")
        assertEquals(emptyList(), Elm327Error.values().filter { it.missing.name in claims })
    }
}
