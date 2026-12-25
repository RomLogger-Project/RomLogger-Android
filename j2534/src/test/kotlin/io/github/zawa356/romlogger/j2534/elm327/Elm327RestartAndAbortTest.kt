package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.maker.SyntheticManufacturerVehicle
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Lost adapter settings, aborted lines and answers without a sender: nothing may be guessed. All synthetic. */
class Elm327RestartAndAbortTest {
    private fun config(interlock: EchoInterlock = EchoInterlock.REQUIRED) = Elm327Config(
        null, interlock, commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15,
    )

    private inner class Rig(val elm: VirtualElm327, policy: Elm327RequestPolicy = Elm327RequestPolicy.STANDARD_OBD, interlock: EchoInterlock = EchoInterlock.REQUIRED) {
        val session = Elm327Session(elm, config(interlock), policy)
        val info = session.start()
        val transport = Elm327Obd2Transport(session, lateAnswerWindowMs = 30, pendingWindowMs = 30)
        val source = Elm327MeasurementSource(transport, info.protocol, synthetic = true)
        fun read(pid: Int) = source.poll(listOf(source.keyOf(pid)), 0).single()
    }

    private val anyRead = Elm327RequestPolicy { _, _ -> null }
    private val foreign = Obd2VehicleProfile(mapOf(0x0C to byteArrayOf(0, 0), 0x0D to byteArrayOf(0)), "SYNTHNA0000000009")

    /** CAN, K-Line, and adapters whose answers look the same before and after a restart. */
    private fun adapters() = mapOf(
        "CAN" to VirtualElm327(),
        "K-Line" to VirtualElm327(Elm327Protocol.ISO14230_FAST),
        "headers ignored" to VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true)),
        "headers ignored, K-Line" to VirtualElm327(Elm327Protocol.ISO14230_FAST, Elm327Quirks(headersStuckOff = true)),
        "linefeeds by default" to VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true, linefeedsByDefault = true)),
        "linefeeds fixed" to VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true, linefeedsStuckOn = true)),
    )

    private fun assertEnded(name: String, r: Rig) {
        assertTrue(r.session.failed, name)
        val written = r.elm.bytesReceived
        assertEquals(MissingReason.LINK_DOWN, r.read(0x0D).missingReasonOrNull, name)
        assertEquals(written, r.elm.bytesReceived, name)
    }

    @Test
    fun restartWhileIdleEndsTheSessionBeforeTheNextRequest() {
        for ((name, elm) in adapters()) {
            val r = Rig(elm)
            assertEquals(1726.0, r.read(0x0C).valueOrNull, name)
            assertFalse(elm.keepAlive, name)
            val requests = elm.busRequests.size
            elm.restart()
            assertTrue(elm.keepAlive, name)
            assertEquals(MissingReason.LINK_DOWN, r.read(0x0C).missingReasonOrNull, name)
            assertEquals(Elm327Error.ADAPTER_RESET, r.transport.lastFailure?.error, name)
            assertEquals(requests, elm.busRequests.size, name)
            assertEnded(name, r)
        }
    }

    @Test
    fun lowVoltageMessageWhileIdleEndsTheSession() {
        val r = Rig(VirtualElm327())
        r.elm.injectUnsolicited("\r\rLV RESET\r\r>")
        assertEquals(MissingReason.LINK_DOWN, r.read(0x0C).missingReasonOrNull)
        assertEnded("LV RESET", r)
    }

    /** The prompt of a request gets lost and the adapter restarts when the session tries to synchronise. */
    @Test
    fun restartDuringResyncIsNotTakenForItsProof() {
        for ((name, elm) in adapters()) for (banner in listOf(true, false)) {
            val r = Rig(elm.takeIf { banner } ?: adapters().getValue(name))
            r.elm.promptAfter = { it != "010C" }
            var armed = true
            r.elm.inputFilter = { b -> if (armed && b.contentEquals(" ".toByteArray())) ByteArray(0).also { armed = false; r.elm.restart(banner) } else b }
            assertNull(r.read(0x0C).valueOrNull, name)
            // Without proof of the settings the session ends before it even tries.
            assertEquals(!r.info.restartProof, armed, name)
            assertEnded("$name banner=$banner", r)
        }
    }

    /** Neither banner nor headers show the restart, and only another unit answers: no 0 rpm for the engine. */
    @Test
    fun silentRestartDoesNotAttributeAForeignAnswer() {
        val engine = VirtualElmEcu(0x7E8)
        for (headersOff in listOf(true, false)) {
            engine.silent = false
            val r = Rig(VirtualElm327(quirks = Elm327Quirks(headersStuckOff = headersOff), ecus = listOf(engine, VirtualElmEcu(0x7E9, foreign))))
            assertEquals(1726.0, r.read(0x0C).valueOrNull)
            r.elm.restart(banner = false)
            engine.silent = true
            assertNull(r.read(0x0C).valueOrNull)
            assertEnded("headersOff=$headersOff", r)
        }
    }

    /** Also when the adapter is alive: without a way to verify its settings the session does not go on. */
    @Test
    fun resyncWithoutVerifiableSettingsEndsTheSession() {
        val r = Rig(VirtualElm327(quirks = Elm327Quirks(linefeedsStuckOn = true)))
        r.elm.promptAfter = { it != "010C" }
        assertNull(r.read(0x0C).valueOrNull)
        assertEnded("no witness", r)
    }

    /** A clone that ends some answers differently must not lose its session over that. */
    @Test
    fun oddLineEndOfOneAnswerIsCheckedNotFatal() {
        val elm = VirtualElm327(quirks = Elm327Quirks(linefeedsByDefault = true))
        val r = Rig(elm)
        elm.replyFilter = { l, t -> if (l == "010C") "$t\n" else t }
        assertEquals(1726.0, r.read(0x0C).valueOrNull)
        assertEquals(60.0, r.read(0x0D).valueOrNull)
        assertTrue(r.session.ready)
    }

    /** `0142` arrives as `042` and the abort characters are lost: the CR must not follow. */
    @Test
    fun abortWithoutProofNeverSendsTheCarriageReturn() {
        val r = Rig(VirtualElm327())
        var lossy = false
        r.elm.inputFilter = { b ->
            val s = String(b, Charsets.ISO_8859_1)
            when {
                s.startsWith("0142") -> "042".toByteArray().also { lossy = true }
                lossy -> s.filter { it == '\r' }.toByteArray()
                else -> b
            }
        }
        assertEquals(MissingReason.NOT_ATTEMPTED, r.read(0x42).missingReasonOrNull)
        assertTrue(lossy)
        assertTrue(r.elm.executedLines.none { it.startsWith("04") }, "${r.elm.executedLines}")
        assertTrue(r.elm.busRequests.none { it[0].toInt() == 4 })
        assertEnded("abort", r)
    }

    @Test
    fun abortWithOneSurvivingCharacterRecovers() {
        val r = Rig(VirtualElm327())
        var armed = true
        r.elm.inputFilter = { b ->
            val s = String(b, Charsets.ISO_8859_1)
            if (armed && s.startsWith("0142")) "042".toByteArray().also { armed = false } else if ("ZZZZ" in s) s.replace("ZZZZ", "Z").toByteArray() else b
        }
        assertEquals(MissingReason.NOT_ATTEMPTED, r.read(0x42).missingReasonOrNull)
        assertEquals(14.0, r.read(0x42).valueOrNull)
        assertTrue(r.elm.busRequests.none { it[0].toInt() == 4 })
    }

    /** An earlier connection left `04` in the adapter's input and the first line is damaged on its way. */
    @Test
    fun startDoesNotExecuteWhatAnEarlierConnectionLeft() {
        val elm = VirtualElm327()
        elm.write("04".toByteArray())
        elm.inputFilter = { b -> String(b, Charsets.ISO_8859_1).replace("TZ", "").toByteArray() }
        assertFailsWith<Elm327Exception> { Elm327Session(elm, config()).start() }
        assertTrue(elm.executedLines.isNotEmpty() && elm.executedLines.all { "Z" in it }, "cancelled, not executed: ${elm.executedLines}")
        assertEquals(0, elm.busRequests.size)
    }

    /** Harmless text that arrives late, between `ATZ` and its CR. */
    @Test
    fun startSurvivesLateTextFromTheAdapter() {
        // (echo at first, what happens when ATZ arrives, does ATZ itself arrive)
        val cases = mapOf<String, Triple<Boolean, (VirtualElm327) -> Unit, Boolean>>(
            "prompt, echo off" to Triple(false, { it.injectUnsolicited("\r>") }, true),
            "message, echo off" to Triple(false, { it.injectUnsolicited("NO DATA\r\r>") }, true),
            "prompt" to Triple(true, { it.injectUnsolicited("\r>") }, true),
            "power-on" to Triple(true, { it.restart() }, false),
            "power-on, echo was off" to Triple(false, { it.restart() }, false),
            "answer, ATZ lost" to Triple(true, { it.injectUnsolicited("7E804410C") }, false),
        )
        for ((name, c) in cases) {
            val elm = VirtualElm327(quirks = Elm327Quirks(echoAtFirst = c.first))
            var armed = true
            elm.inputFilter = { b -> if (armed && String(b).startsWith("ATZ")) { armed = false; c.second(elm); if (c.third) b else ByteArray(0) } else b }
            assertEquals(1726.0, Rig(elm).read(0x0C).valueOrNull, name)
            assertTrue(elm.busRequests.all { it[0].toInt() == 1 }, name)
        }
    }

    /** `AT Z` answered with `?` was no reset: the line ends seen after it are not those of a reset. */
    @Test
    fun rejectedResetIsRepeated() {
        val elm = VirtualElm327()
        elm.write("ATL1\rXY".toByteArray())
        val r = Rig(elm)
        assertTrue(r.info.restartProof)
        elm.restart(banner = false)
        assertNull(r.read(0x0C).valueOrNull)
        assertEnded("reset form", r)
    }

    /** Text that is no adapter message, and no way to cancel what may be in the input: no CR at all. */
    @Test
    fun unknownTextWithoutEchoEndsTheStartWithoutACarriageReturn() {
        val elm = VirtualElm327(quirks = Elm327Quirks(echoAtFirst = false))
        elm.inputFilter = { b -> b.also { if (String(it).startsWith("ATZ")) elm.injectUnsolicited("7E804410C") } }
        assertEquals(Elm327Error.ECHO_MISMATCH, assertFailsWith<Elm327Exception> { Elm327Session(elm, config()).start() }.error)
        assertEquals(emptyList(), elm.executedLines.toList())
    }

    /** Without the echo check one lost character looks like an unsupported command. */
    @Test
    fun oneDamagedSettingIsNotUnsupportedWithoutInterlock() {
        for (line in listOf("ATH1", "ATSH7E0", "ATCRA7E8")) {
            val elm = VirtualElm327()
            var armed = true
            elm.inputFilter = { b -> String(b).let { if (armed && it.startsWith(line)) { armed = false; "AT" + it.drop(3) } else it }.toByteArray() }
            val r = Rig(elm, interlock = EchoInterlock.OFF)
            assertEquals(1726.0, r.read(0x0C).valueOrNull, line)
            assertFalse(armed)
            assertTrue(r.info.headersShown, line)
            assertEquals(0x7E0, r.session.address?.requestId, line)
            assertTrue("ATCRA7E8" in elm.executedLines, line)
        }
        val refusing = VirtualElm327(quirks = Elm327Quirks(unknownCommands = listOf("ATSH")))
        val r = Rig(refusing, interlock = EchoInterlock.OFF)
        repeat(3) { assertEquals(1726.0, r.read(0x0C).valueOrNull) }
        assertEquals(2, refusing.executedLines.count { it.startsWith("ATSH") }, "asked twice, then remembered")
    }

    @Test
    fun writeLimitThreadEndsWhenOnlyTheLinkIsClosed() {
        fun threads() = Thread.getAllStackTraces().keys.filter { it.name == "elm327-write-limit" && it.isAlive }.toSet()
        val before = threads()
        val r = Rig(VirtualElm327())
        r.elm.close()
        val until = System.nanoTime() + 5_000_000_000L
        while ((threads() - before).isNotEmpty() && System.nanoTime() < until) Thread.sleep(50)
        assertEquals(emptySet(), threads() - before)
    }

    /** `ATE1` without `AT` is the request E1: setting lines are verified like requests. */
    @Test
    fun damagedSettingLinesDuringStartNeverReachTheBus() {
        for (line in listOf("ATE1", "ATAL", "ATCAF1", "ATAT1", "ATST32", "ATSP0", "ATDPN")) {
            val elm = VirtualElm327()
            elm.inputFilter = { b -> String(b, Charsets.ISO_8859_1).let { if (it.startsWith(line)) it.replace("T", "").replace("S", "") else it }.toByteArray() }
            runCatching { Elm327Session(elm, config()).start() }
            assertTrue(elm.busRequests.all { it[0].toInt() == 1 }, "$line: ${elm.executedLines}")
        }
    }

    @Test
    fun physicalRequestIsNeverBroadcast() {
        val rigs = listOf(
            Rig(VirtualElm327(quirks = Elm327Quirks(unknownCommands = listOf("ATSH"))), anyRead),
            Rig(VirtualElm327(Elm327Protocol.ISO14230_FAST), anyRead),
        )
        for (r in rigs) for (request in listOf(byteArrayOf(0x22, 0x10, 0x20), byteArrayOf(0x21, 1), byteArrayOf(0x03))) {
            val before = r.elm.busRequests.size
            assertFailsWith<Obd2TransportException> { r.transport.send(request, functional = false) }
            assertEquals(Elm327Error.REFUSED, r.transport.lastFailure?.error)
            assertEquals(before, r.elm.busRequests.size)
            // Now the refusal of AT SH is known: not even that is tried again.
            val written = r.elm.bytesReceived
            assertFailsWith<Obd2TransportException> { r.transport.send(request, functional = false) }
            assertEquals(written, r.elm.bytesReceived)
            assertEquals(1726.0, r.read(0x0C).valueOrNull, "services 01 and 09 may be asked functionally")
        }
    }

    @Test
    fun shippedManufacturerPolicyRefusesFunctionalAndUnaddressedRequests() {
        val def = SyntheticManufacturerVehicle.definition()
        val optIn = def.optIn("test")
        val ecu = def.ecus.first()
        val record = def.parameters.first { it.record.ecu == ecu }.record
        val request = byteArrayOf(record.service.sid.toByte()) + (if (record.service.sid == 0x22) byteArrayOf((record.identifier shr 8).toByte(), record.identifier.toByte()) else byteArrayOf(record.identifier.toByte()))
        val can = Elm327Protocol.CAN_11BIT_500K
        for (policy in listOf(Elm327Policies.manufacturer(def, optIn), Elm327Policies.obdAnd(def, optIn))) {
            assertNull(policy.check(request, Elm327Destination(can, false, ecu.requestId)))
            assertNotNull(policy.check(request, Elm327Destination(can, true, ecu.requestId)))
            assertNotNull(policy.check(request, Elm327Destination(can, true, 0x7DF)))
            assertNotNull(policy.check(request, Elm327Destination(can, true, null)))
            assertNotNull(policy.check(request, Elm327Destination(can, false, null)))
            assertNotNull(policy.check(request, Elm327Destination(Elm327Protocol.ISO14230_FAST, false, ecu.requestId)))
            assertNotNull(policy.check(request, Elm327Destination(null, false, ecu.requestId)))
        }
    }

    /** Two units answered the opening request, one knows the PID, and nothing shows which one. */
    @Test
    fun singleAnswerWithoutSenderIsAmbiguousUnlessOnlyOneUnitExists() {
        val engine = Obd2VehicleProfile(mapOf(0x0D to byteArrayOf(60)), "SYNTHNA0000000009")
        val blind = Elm327Quirks(headersStuckOff = true, unknownCommands = listOf("ATSH", "ATCRA"))
        val two = Rig(VirtualElm327(quirks = blind, ecus = listOf(VirtualElmEcu(0x7E8, engine), VirtualElmEcu(0x7E9, foreign))))
        assertEquals(2, two.info.responders)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, two.read(0x0C).missingReasonOrNull)

        val kLine = Rig(VirtualElm327(Elm327Protocol.ISO14230_FAST, Elm327Quirks(headersStuckOff = true), listOf(VirtualElmEcu(0x10, engine), VirtualElmEcu(0x18, foreign))))
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, kLine.read(0x0C).missingReasonOrNull)

        val one = Rig(VirtualElm327(quirks = blind))
        assertEquals(1, one.info.responders)
        assertEquals(1726.0, one.read(0x0C).valueOrNull)

        // Physical addressing works: the sender is known although it is not shown.
        val addressed = Rig(VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true), ecus = listOf(VirtualElmEcu(0x7E8), VirtualElmEcu(0x7E9, foreign))))
        assertEquals(1726.0, addressed.read(0x0C).valueOrNull)
        addressed.transport.send(byteArrayOf(0x01, 0x0D), functional = false)
        assertIs<ByteArray>(addressed.transport.receive(0))
        assertFailsWith<Obd2TransportException> { addressed.transport.send(byteArrayOf(0x01, 0x05), functional = true) }
    }

    /** A functional request must not go out on the header another transport of the session has set. */
    @Test
    fun functionalRequestDoesNotUseAnotherTransportsAddress() {
        val r = Rig(VirtualElm327(quirks = Elm327Quirks(headersStuckOff = true), ecus = listOf(VirtualElmEcu(0x7E8), VirtualElmEcu(0x7E9, foreign))))
        val gearbox = Elm327Obd2Transport(r.session, target = Elm327Address.manufacturer(0x7E1, 0x7E9)!!)
        gearbox.send(byteArrayOf(0x01, 0x0D), functional = false)
        assertEquals(0, gearbox.receive(0)!![2].toInt())
        assertFailsWith<Obd2TransportException> { r.transport.send(byteArrayOf(0x01, 0x0D), functional = true) }
        assertTrue(r.session.address!!.functional)
        assertNull(r.transport.receive(0))
    }
}
