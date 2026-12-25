package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2MeasurementSource
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.vehicle.synthetic.SyntheticVehicles
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Obd2Client / sources → transport → session → virtual ELM327 with quirks. All synthetic. */
class Elm327EndToEndTest {
    private val ids = listOf(0x05, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x42)
    private val expected = listOf(83.0, 1726.0, 60.0, 30.0, 4.0, 20.0, 14.0)

    private fun config(protocol: Elm327Protocol? = null, interlock: EchoInterlock = EchoInterlock.REQUIRED, keepAlive: Boolean = false) = Elm327Config(
        protocol, interlock, commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15,
        allowAdapterKeepAlive = keepAlive,
    )

    private inner class Rig(val elm: VirtualElm327, config: Elm327Config = config(), multiPid: Boolean = false, policy: Elm327RequestPolicy = Elm327RequestPolicy.STANDARD_OBD) {
        val session = Elm327Session(elm, config, policy)
        val info = session.start()
        val transport = Elm327Obd2Transport(session, lateAnswerWindowMs = 30, pendingWindowMs = 30)
        val source = Elm327MeasurementSource(transport, info.protocol, synthetic = true, multiPid = multiPid)
        fun read(pid: Int) = source.poll(listOf(source.keyOf(pid)), 0).single()
        fun reason(pid: Int) = read(pid).missingReasonOrNull
        fun assertOnlyReads() = assertTrue(elm.busRequests.all { it[0].toInt() == 1 || it[0].toInt() == 9 }, "only services 01/09 on the bus")
    }

    private fun assertReadsAll(r: Rig) {
        assertIs<Obd2Result.Ok<Set<Int>>>(r.source.refreshSupport())
        val got = r.source.poll(ids.map { r.source.keyOf(it) }, 5)
        assertEquals(expected, got.map { it.valueOrNull })
        assertTrue(got.all { it.synthetic })
        r.assertOnlyReads()
    }

    @Test
    fun allProtocolsAutomaticAndFixed() {
        for (p in Elm327Protocol.values().toList() - Elm327Protocol.J1939) for (fixed in listOf(null, p)) {
            val r = Rig(VirtualElm327(p), config(fixed))
            assertEquals(p, r.info.protocol)
            assertReadsAll(r)
            assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(Obd2Client(r.transport).readVin()).value, "$p")
        }
    }

    @Test
    fun quirksThatMustNotMatter() {
        val quirks = mapOf(
            "genuine" to Elm327Quirks.genuineLike(),
            "clone v1.5" to Elm327Quirks.cloneV15Like(),
            "spaces, linefeeds" to Elm327Quirks(spacesStuckOn = true, linefeedsStuckOn = true),
            "single bytes" to Elm327Quirks(chunk = 1),
            "MTU 20" to Elm327Quirks(chunk = 20, spacesStuckOn = true),
            "slow" to Elm327Quirks(latencyMs = 40),
            "headers ignored" to Elm327Quirks(headersStuckOff = true),
            "ATSH refused" to Elm327Quirks(unknownCommands = listOf("ATSH", "ATCRA")),
        )
        for ((name, q) in quirks) {
            val r = Rig(VirtualElm327(quirks = q))
            assertReadsAll(r)
            assertEquals(0, r.session.resyncs, name)
            assertEquals(!q.headersStuckOff, r.info.headersShown, name)
            assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(Obd2Client(r.transport).readVin()).value, name)
        }
    }

    @Test
    fun plainObd2SourceWorksUnchanged() {
        val r = Rig(VirtualElm327())
        val s = Obd2MeasurementSource(Obd2Client(r.transport), synthetic = true)
        s.refreshSupport()
        assertEquals(expected, s.poll(ids.map { s.keyOf(it) }, 0).map { it.valueOrNull })
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, s.poll(listOf(s.keyOf(0x5C)), 0).single().missingReasonOrNull)
    }

    @Test
    fun echoStuckOnWithoutInterlock() {
        val r = Rig(VirtualElm327(quirks = Elm327Quirks(echoStuckOn = true)), config(interlock = EchoInterlock.OFF))
        assertFalse(r.info.echoInterlock)
        assertReadsAll(r)
        assertReadsAll(Rig(VirtualElm327(), config(interlock = EchoInterlock.OFF)))
    }

    @Test
    fun adapterWithoutEchoIsRefusedUnlessTheCallerAcceptsIt() {
        val elm = VirtualElm327(quirks = Elm327Quirks(noEcho = true))
        assertEquals(Elm327Error.ECHO_MISMATCH, assertFailsWith<Elm327Exception> { Elm327Session(elm, config()).start() }.error)
        assertEquals(0, elm.busRequests.size)
        val r = Rig(VirtualElm327(quirks = Elm327Quirks(noEcho = true)), config(interlock = EchoInterlock.IF_AVAILABLE))
        assertFalse(r.info.echoInterlock)
        assertReadsAll(r)
    }

    /** Losing the `1` of `0142` leaves `042`, i.e. service 04 with a response count. */
    @Test
    fun lostInputCharacterCannotTurnAReadIntoAClear() {
        fun loseDigit(elm: VirtualElm327) {
            var armed = true
            elm.inputFilter = { b ->
                val s = String(b, Charsets.ISO_8859_1)
                if (armed && s.startsWith("0142")) { armed = false; s.removeRange(1, 2).toByteArray(Charsets.ISO_8859_1) } else b
            }
        }
        val guarded = Rig(VirtualElm327())
        loseDigit(guarded.elm)
        assertEquals(MissingReason.NOT_ATTEMPTED, guarded.reason(0x42))
        guarded.assertOnlyReads()
        assertEquals(14.0, guarded.read(0x42).valueOrNull)

        // The hazard is real in this model: without the interlock the clear request gets out.
        val open = Rig(VirtualElm327(), config(interlock = EchoInterlock.OFF))
        loseDigit(open.elm)
        open.read(0x42)
        assertTrue(open.elm.busRequests.any { it.contentEquals(byteArrayOf(4)) })
    }

    @Test
    fun droppedOutputByteIsMalformedAndTheNextReadIsRight() {
        val r = Rig(VirtualElm327())
        for (i in 0 until "7E804410C1AF8000000".length) {
            var armed = true
            r.elm.replyFilter = { l, t -> if (armed && l == "010C") { armed = false; t.removeRange(i, i + 1) } else t }
            assertEquals(MissingReason.MALFORMED_FRAME, r.reason(0x0C), "position $i")
            assertEquals(1726.0, r.read(0x0C).valueOrNull)
            assertEquals(60.0, r.read(0x0D).valueOrNull)
        }
        r.assertOnlyReads()
    }

    @Test
    fun lostPromptIsATimeoutAndRecovers() {
        val r = Rig(VirtualElm327())
        var armed = true
        r.elm.promptAfter = { l -> !(armed && l == "010C").also { if (it) armed = false } }
        assertEquals(MissingReason.TIMEOUT, r.reason(0x0C))
        assertEquals(60.0, r.read(0x0D).valueOrNull)
        assertEquals(1, r.session.resyncs)
    }

    /** The answer to request 1 comes long after its timeout, while its value has changed meanwhile. */
    @Test
    fun delayedAnswerIsNeverTakenForALaterRequest() {
        for (ignores in listOf(false, true)) {
            val r = Rig(VirtualElm327(quirks = Elm327Quirks(ignoresInterrupt = ignores)))
            var armed = true
            r.elm.replyFilter = { l, t -> if (armed && l == "010C") t.replace("1AF8", "0BB8").also { armed = false } else t }
            var delayed = true
            r.elm.extraDelayMs = { l -> if (delayed && l == "010C") 330.also { delayed = false } else 0 }
            assertEquals(MissingReason.TIMEOUT, r.reason(0x0C), "ignoresInterrupt=$ignores")
            assertEquals(1726.0, r.read(0x0C).valueOrNull, "not the old 750 rpm")
            assertEquals(60.0, r.read(0x0D).valueOrNull)
            assertEquals(1726.0, r.read(0x0C).valueOrNull)
        }
    }

    @Test
    fun unresponsiveAdapterFailsClosed() {
        val r = Rig(VirtualElm327())
        r.elm.promptAfter = { false }
        assertEquals(MissingReason.LINK_DOWN, r.reason(0x0C))
        assertTrue(r.session.failed)
        val written = r.elm.bytesReceived
        r.elm.promptAfter = { true }
        assertEquals(MissingReason.LINK_DOWN, r.reason(0x0D))
        assertEquals(written, r.elm.bytesReceived)
    }

    @Test
    fun linkLossIsLinkDownNotSilence() {
        val r = Rig(VirtualElm327())
        assertEquals(1726.0, r.read(0x0C).valueOrNull)
        r.elm.loseLink()
        assertEquals(MissingReason.LINK_DOWN, r.reason(0x0C))
        assertTrue(r.session.failed)
        assertEquals(Elm327Error.LINK_LOST, assertFailsWith<Elm327Exception> { Elm327Session(VirtualElm327().also { it.loseLink() }, config()).start() }.error)
    }

    @Test
    fun adapterMessagesBecomeTheRightReason() {
        val r = Rig(VirtualElm327())
        val table = mapOf(
            "NO DATA" to MissingReason.TIMEOUT, "UNABLE TO CONNECT" to MissingReason.LINK_DOWN, "CAN ERROR" to MissingReason.LINK_DOWN,
            "7E8044\rBUFFER FULL" to MissingReason.AMBIGUOUS_RESPONSE, "STOPPED" to MissingReason.AMBIGUOUS_RESPONSE,
            "7E804410C1AF8000000<RX ERROR" to MissingReason.MALFORMED_FRAME, "?" to MissingReason.NOT_ATTEMPTED,
            "7E804410C1AF8000000\r7E804410C0000000000" to MissingReason.AMBIGUOUS_RESPONSE,
            "7E8037F0112000000" to MissingReason.MALFORMED_FRAME, "7E8037F011200000000" to MissingReason.NOT_SUPPORTED_BY_ECU,
            "7E8037F012200000000" to MissingReason.NEGATIVE_RESPONSE, "7E804410D3C00000000" to MissingReason.TIMEOUT,
            "7E9 04 41 0C 00 00 00 00 00" to MissingReason.TIMEOUT,
        )
        for ((text, reason) in table) {
            Thread.sleep(35) // let the late-answer window of the previous case pass
            r.elm.replyFilter = { l, t -> if (l == "010C") text else t }
            val s = r.read(0x0C)
            assertNull(s.valueOrNull, text)
            assertEquals(reason, s.missingReasonOrNull, text)
            r.elm.replyFilter = { _, t -> t }
            assertEquals(60.0, r.read(0x0D).valueOrNull, "after $text")
        }
        r.assertOnlyReads()
    }

    @Test
    fun negativeResponseAfterSilenceIsNotAttributed() {
        val r = Rig(VirtualElm327())
        r.elm.replyFilter = { l, t -> if (l == "010C") "NO DATA" else if (l == "010D") "7E8 03 7F 01 12 00 00 00 00" else t }
        assertEquals(MissingReason.TIMEOUT, r.reason(0x0C))
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, r.reason(0x0D))
    }

    @Test
    fun adapterRestartEndsTheSession() {
        val r = Rig(VirtualElm327())
        r.elm.replyFilter = { l, t -> if (l == "010C") "\rELM327 v2.2" else t }
        assertEquals(MissingReason.LINK_DOWN, r.reason(0x0C))
        assertTrue(r.session.failed)
    }

    @Test
    fun unsolicitedTextBeforeARequestIsDiscarded() {
        val r = Rig(VirtualElm327())
        r.elm.injectUnsolicited("7E804410C0000000000\r\r>")
        assertEquals(1726.0, r.read(0x0C).valueOrNull)
        assertEquals(1, r.session.resyncs)
    }

    @Test
    fun refusedRequestsWriteNothing() {
        val r = Rig(VirtualElm327())
        r.read(0x0C)
        val before = r.elm.bytesReceived
        for (req in listOf(byteArrayOf(4), byteArrayOf(0x10, 3), byteArrayOf(0x22, 0x10, 0x20), byteArrayOf(0x3E), ByteArray(0))) {
            assertEquals(Elm327Error.REFUSED, assertIs<Elm327Reply.Failed>(r.session.request(req)).error)
        }
        assertFailsWith<Obd2TransportException> { r.transport.send(byteArrayOf(4), false) }
        assertEquals(Elm327SettingResult.REFUSED, r.session.select(Elm327Address.manufacturer(0x18DA10F1, 0x18DAF110)!!), "29-bit pair on an 11-bit bus")
        assertEquals(before, r.elm.bytesReceived)
        assertEquals(1726.0, r.read(0x0C).valueOrNull)
        assertTrue(r.elm.executedLines.none { it.startsWith("ATPP") || it.startsWith("ATMA") || it.startsWith("ATBR") })
    }

    @Test
    fun injectedPolicySeesTheDestinationAndCanAllowMore() {
        val seen = ArrayList<Elm327Destination>()
        val r = Rig(VirtualElm327(), policy = { p, d -> seen += d; if (p[0] == 0x22.toByte() && d.functional) "physical only" else null })
        assertEquals(Elm327Error.REFUSED, assertIs<Elm327Reply.Failed>(r.session.request(byteArrayOf(0x22, 0x10, 0x20))).error)
        r.read(0x0C)
        val answer = assertIs<Elm327Reply.Messages>(r.session.request(byteArrayOf(0x22, 0x10, 0x20))).messages.single()
        assertContentEquals(byteArrayOf(0x7F, 0x22, 0x11), answer.payload)
        assertEquals(Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7E0), seen.last())
        assertContentEquals(byteArrayOf(0x22, 0x10, 0x20), r.elm.busRequests.last())
        assertEquals(Elm327Error.REFUSED, assertIs<Elm327Reply.Failed>(r.session.request(byteArrayOf(0x2E, 0x10, 0x20))).error)
    }

    @Test
    fun otherEcusAreNeverMixedIn() {
        val other = Obd2VehicleProfile(mapOf(0x0C to byteArrayOf(0, 0), 0x0D to byteArrayOf(0)), "SYNTHNA0000000009")
        val ecus = listOf(VirtualElmEcu(0x7E9, other), VirtualElmEcu(0x7E8))
        for (q in listOf(Elm327Quirks(), Elm327Quirks(unknownCommands = listOf("ATSH", "ATCRA")))) {
            val r = Rig(VirtualElm327(quirks = q, ecus = ecus))
            assertEquals(listOf(0x7E9, 0x7E8), r.info.ecus)
            assertEquals(0x7E8, r.transport.ecu)
            assertReadsAll(r)
        }
        // Without headers and without addressing nobody can tell who answered: no value at all.
        val blind = Rig(VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true, unknownCommands = listOf("ATSH", "ATCRA")), ecus = ecus))
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, blind.reason(0x0C))
    }

    @Test
    fun severalPidsPerRequestWhenTheAdapterManagesIt() {
        val good = Rig(VirtualElm327(), multiPid = true)
        assertReadsAll(good)
        assertTrue(good.source.batching)
        assertTrue(good.elm.busRequests.any { it.size == 7 })

        // A clone that forwards two bytes only: values still right, batching given up.
        val clone = Rig(VirtualElm327(quirks = Elm327Quirks.cloneV15Like()), multiPid = true)
        repeat(3) { assertReadsAll(clone) }
        assertFalse(clone.source.batching)

        val v = SyntheticVehicles.SMALL_PETROL_NA
        val r = Rig(VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, v.profile))), multiPid = true)
        r.source.refreshSupport()
        assertEquals(0.0, assertIs<Reading.Value>(r.read(0x0D).reading).value)
    }

    @Test
    fun keepAliveOfTheAdapterMustBeOffOnKLine() {
        val q = Elm327Quirks(unknownCommands = listOf("ATSW"))
        assertEquals(Elm327Error.REFUSED, assertFailsWith<Elm327Exception> { Elm327Session(VirtualElm327(Elm327Protocol.ISO14230_FAST, q), config()).start() }.error)
        assertReadsAll(Rig(VirtualElm327(Elm327Protocol.ISO14230_FAST, q), config(keepAlive = true)))
    }

    @Test
    fun failedStartsNameTheReason() {
        fun error(elm: VirtualElm327, c: Elm327Config = config()) = assertFailsWith<Elm327Exception> { Elm327Session(elm, c).start() }.error
        assertEquals(Elm327Error.UNABLE_TO_CONNECT, error(VirtualElm327(ecus = emptyList())))
        assertEquals(Elm327Error.CAN_ERROR, error(VirtualElm327(), config(Elm327Protocol.CAN_11BIT_250K)))
        assertEquals(Elm327Error.BUS_INIT_ERROR, error(VirtualElm327(), config(Elm327Protocol.ISO9141_2)))
        assertEquals(Elm327Error.NOT_UNDERSTOOD, error(VirtualElm327(quirks = Elm327Quirks(unknownCommands = listOf("ATTP"))), config(Elm327Protocol.CAN_11BIT_500K)))
        assertEquals(Elm327Error.UNPARSEABLE, error(VirtualElm327(quirks = Elm327Quirks(unknownCommands = listOf("ATDPN")))))
        assertEquals(Elm327Error.UNPARSEABLE, error(VirtualElm327(quirks = Elm327Quirks(identity = "4100BE3E"))))
        assertEquals(Elm327Error.NO_PROMPT, error(VirtualElm327().also { it.promptAfter = { false } }))
    }
}
