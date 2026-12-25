package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinitionParser
import io.github.zawa356.romlogger.j2534.maker.SyntheticManufacturerVehicle
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Manufacturer reads through the virtual ELM327. Identifiers, layouts and values are invented. */
class Elm327ManufacturerTest {
    private val def = ManufacturerDefinitionParser.parse("synthetic", """
source | invented | none | invented for this project
set | elm | Synthetic
scope | pretend vehicle, no real counterpart
synthetic | yes
ecu | engine | 7E0 | 7E8 | 3 | standard pair
ecu | gearbox | 7E1 | 7E9 | 1 | standard pair, not in the opening answer
ecu | brakes | 784 | 785 | 1 | answer = request + 1
ecu | meter | 7C0 | 7C8 | 1 | outside the OBD range
ecu | battery | 79B | 7BB | 1 | answer = request + 0x20
param | oil | engine | 22 | 4001 | 1 | 0:1 | u | 1 | -40 | °C | -40..180 | SYNTHETIC | invented | Oil temperature |
param | boost | engine | 22 | 4002 | 2 | 0:2 | u | 0.1 | 0 | kPa | 10..400 | SYNTHETIC | invented | Boost |
param | atf | gearbox | 22 | 5001 | 2 | 0:2 | s | 0.0625 | 0 | °C | -40..200 | SYNTHETIC | invented | Fluid temperature |
param | pressure | brakes | 21 | 07 | 2 | 0:2 | u | 0.1 | 0 | bar | 0..250 | SYNTHETIC | invented | Brake pressure |
param | lamp | meter | 22 | 6001 | 1 | 0:1 | u | 1 | 0 | count | 0..9 | SYNTHETIC | invented | Lamp count |
param | soc | battery | 22 | 7001 | 20+ | 16:2 | u | 0.1 | 0 | % | 0..100 | SYNTHETIC | invented | Charge (multi-frame) |
""").single()

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val config = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15)

    private inner class Rig(quirks: Elm327Quirks = Elm327Quirks(), optIn: ReviewedAllowlist = def.optIn("test")) {
        val engine = VirtualElmEcu(0x7E8, records = mapOf((0x22 to 0x4001) to b(130), (0x22 to 0x4002) to b(7, 8)))
        val gearbox = VirtualElmEcu(0x7E9, null, records = mapOf((0x22 to 0x5001) to b(5, 0x50)))
        val brakes = VirtualElmEcu(0x785, null, 0x784, mapOf((0x21 to 7) to b(1, 0xF4)))
        val meter = VirtualElmEcu(0x7C8, null, 0x7C0, mapOf((0x22 to 0x6001) to b(4)))
        val battery = VirtualElmEcu(0x7BB, null, 0x79B, mapOf((0x22 to 0x7001) to ByteArray(24).also { it[16] = 3; it[17] = 0x20 }))
        val elm = VirtualElm327(quirks = quirks, ecus = listOf(engine, gearbox, brakes, meter, battery))
        val session = Elm327Session(elm, config, Elm327Policies.obdAnd(def, optIn)).also { it.start() }
        val source = Elm327ManufacturerSource(session, def, synthetic = true, optIn = optIn, lateAnswerWindowMs = 30)
        fun key(name: String) = def.parameters.single { it.id.endsWith(".$name") }.key
        fun value(name: String) = one(name).valueOrNull
        fun one(name: String) = source.poll(listOf(key(name)), 0).single()
        fun reason(name: String) = one(name).missingReasonOrNull
    }

    @Test
    fun allControlUnitsInOneSessionWithSwitching() {
        val r = Rig()
        assertEquals(listOf(0x7E8), r.session.info!!.ecus, "the others do not answer the opening request")
        val names = listOf("oil", "boost", "atf", "pressure", "lamp", "soc")
        repeat(2) {
            val got = r.source.poll(names.map { n -> r.key(n) }, 3)
            assertEquals(listOf(90.0, 180.0, 85.0, 50.0, 4.0, 80.0), got.map { it.valueOrNull })
            assertTrue(got.all { it.synthetic })
        }
        // Multi-frame answers (engine: two identifiers at once) got flow control on their own request ids only.
        assertEquals(setOf(0x7E0, 0x79B), r.elm.flowControlIds.toSet())
        val obd = Elm327MeasurementSource(Elm327Obd2Transport(r.session), r.session.info!!.protocol, synthetic = true)
        assertEquals(1726.0, obd.poll(listOf(obd.keyOf(0x0C)), 0).single().valueOrNull, "back to generic OBD")
        assertEquals("ATFCSM0", r.elm.executedLines.last { it.startsWith("ATFCSM") })
        assertEquals(0, r.session.resyncs)
        // Every request reached exactly the unit it was meant for.
        assertTrue(r.brakes.requests.all { it[0].toInt() == 0x21 } && r.battery.requests.all { it.contentEquals(b(0x22, 0x70, 0x01)) })
    }

    @Test
    fun standardMultiFrameAnswerUsesAutomaticFlowControl() {
        val r = Rig()
        r.engine.records = mapOf((0x22 to 0x4001) to ByteArray(12))
        assertEquals(MissingReason.DECODE_FAILED, r.reason("oil"))
        assertEquals(listOf(0x7E0), r.elm.flowControlIds)
        assertFalse(r.elm.executedLines.any { it.startsWith("ATFC") })
    }

    @Test
    fun twentyNineBitUnitsNeedTheir29BitSession() {
        val d = SyntheticManufacturerVehicle.definition()
        val gear = VirtualElmEcu(0x18DAF11E, null, records = SyntheticManufacturerVehicle.gearboxRecords())
        val elm = VirtualElm327(Elm327Protocol.CAN_29BIT_500K, ecus = listOf(VirtualElmEcu(0x18DAF110), gear))
        val s = Elm327Session(elm, config, Elm327Policies.obdAnd(d, d.optIn("test"))).also { it.start() }
        val source = Elm327ManufacturerSource(s, d, true, d.optIn("test"))
        val keys = listOf("atf", "boost").map { n -> d.parameters.single { it.id.endsWith(".$n") }.key }
        val got = source.poll(keys, 0)
        assertEquals(85.0, got[0].valueOrNull)
        assertEquals(MissingReason.NOT_ATTEMPTED, got[1].missingReasonOrNull, "7E0 cannot be addressed on this bus")
    }

    @Test
    fun refusedIdentifierWritesNothing() {
        val r = Rig(optIn = def.optIn("test", setOf("mfr.elm.oil")))
        val before = r.elm.bytesReceived
        assertEquals(MissingReason.REFUSED_BY_POLICY, r.reason("pressure"))
        // Also below the source, where only transport and session check.
        val brakes = Elm327Obd2Transport(r.session, target = Elm327Address.manufacturer(0x784, 0x785))
        for (req in listOf(b(0x21, 7), b(0x21, 8), b(0x22, 0xF1, 0x90), b(0x2E, 1, 2), b(0x10, 3), b(0x3E, 0))) {
            assertFailsWith<Obd2TransportException> { brakes.send(req, false) }
            assertEquals(Elm327Error.REFUSED, brakes.lastFailure!!.error)
        }
        val engine = Elm327Obd2Transport(r.session, target = Elm327Address.manufacturer(0x7E0, 0x7E8))
        assertFailsWith<Obd2TransportException> { engine.send(b(0x22, 0x40, 0x02), false) }
        assertEquals(before, r.elm.bytesReceived)
        assertEquals(90.0, r.value("oil"))
        assertEquals(MissingReason.REFUSED_BY_POLICY, Rig(optIn = ReviewedAllowlist.NONE).reason("oil"))
    }

    @Test
    fun negativeAnswersAndSilence() {
        val r = Rig()
        r.engine.negatives = mapOf((0x22 to 0x4001) to 0x22)
        r.brakes.negatives = mapOf((0x21 to 7) to 0x31)
        r.meter.silent = true
        assertEquals(MissingReason.NEGATIVE_RESPONSE, r.reason("oil"))
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, r.reason("pressure"))
        assertEquals(MissingReason.TIMEOUT, r.reason("lamp"))
        assertEquals(80.0, r.value("soc"))
        r.meter.silent = false
        Thread.sleep(35)
        assertEquals(4.0, r.value("lamp"))
    }

    /** The answer of one unit arrives after its timeout, while another unit is being asked. */
    @Test
    fun lateAnswerDoesNotCrossAnEcuSwitch() {
        for (ignores in listOf(false, true)) {
            val r = Rig(Elm327Quirks(ignoresInterrupt = ignores))
            var delayed = true
            r.elm.extraDelayMs = { l -> if (delayed && l == "225001") 330.also { delayed = false } else 0 }
            assertEquals(MissingReason.TIMEOUT, r.reason("atf"))
            r.gearbox.records = mapOf((0x22 to 0x5001) to b(6, 0x40))
            assertEquals(50.0, r.value("pressure"))
            Thread.sleep(35)
            assertEquals(100.0, r.value("atf"), "new value, not the late old one")
        }
    }

    @Test
    fun unknownOutcomeOfAnAddressingCommandSendsNothing() {
        for (lost in listOf("ATSH784", "ATFCSH784", "ATFCSD300000", "ATFCSM1", "ATCRA785")) {
            val r = Rig()
            assertEquals(90.0, r.value("oil"))
            var armed = true
            r.elm.replyFilter = { l, t -> if (armed && l == lost) "O".also { armed = false } else t }
            val before = r.elm.busRequests.size
            assertEquals(MissingReason.NOT_ATTEMPTED, r.reason("pressure"), lost)
            assertEquals(Elm327Error.NOT_UNDERSTOOD, (r.session.request(b(1, 0x0C)) as Elm327Reply.Failed).error, "session stays blocked")
            assertEquals(before, r.elm.busRequests.size)
            // Going back must set the engine's header again, although it was the last known one.
            assertEquals(90.0, r.value("oil"), lost)
            assertEquals(50.0, r.value("pressure"), lost)
            assertTrue(r.engine.requests.all { it[0].toInt() == 1 || it[0].toInt() == 0x22 })
        }
    }

    @Test
    fun withoutFlowControlOrFilterCommandsOnlyStandardPairsAreRead() {
        for (missing in listOf("ATFC", "ATCRA")) {
            val r = Rig(Elm327Quirks(unknownCommands = listOf(missing)))
            assertEquals(90.0, r.value("oil"))
            repeat(2) { assertEquals(MissingReason.NOT_ATTEMPTED, r.reason("pressure"), missing) }
            assertTrue(r.brakes.requests.isEmpty())
            assertEquals(85.0, r.value("atf"), "standard pair still works after the refusal")
            assertEquals(90.0, r.value("oil"))
        }
        val r = Rig(Elm327Quirks(unknownCommands = listOf("ATSH")))
        assertEquals(MissingReason.NOT_ATTEMPTED, r.reason("oil"), "never on the functional id")
        assertTrue(r.elm.busRequests.all { it[0].toInt() == 1 })
    }

    @Test
    fun adapterFailuresKeepTheirReason() {
        val r = Rig()
        r.elm.replyFilter = { l, t -> if (l == "225001") "7E9 05 62 50 01 05 5" else t }
        assertEquals(MissingReason.MALFORMED_FRAME, r.reason("atf"))
        r.elm.replyFilter = { _, t -> t }
        r.elm.loseLink()
        assertEquals(MissingReason.LINK_DOWN, r.reason("oil"))
    }
}
