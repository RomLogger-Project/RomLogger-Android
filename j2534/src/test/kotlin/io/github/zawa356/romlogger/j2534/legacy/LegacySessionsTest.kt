package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacySessionsTest {
    private fun LegacyMeasurementSource.all() = poll(catalog().keys.toList(), 1)
    private fun List<MeasurementSample>.value(id: String) = single { it.key.id.endsWith(".$id") }.valueOrNull
    private fun List<MeasurementSample>.reasons() = map { it.missingReasonOrNull }.toSet()
    private fun Map<Int, LegacyByte>.raw() = mapValues { (it.value as? LegacyByte.Got)?.raw }
    private fun Map<Int, LegacyByte>.reasons() = values.map { (it as? LegacyByte.Lost)?.missing?.reason }.toSet()

    // ---- Consult

    private fun consultEcu() = VirtualConsultEcu(
        mutableMapOf(
            0x00 to 0x00, 0x01 to 0x75, 0x04 to 0x01, 0x05 to 0x2C, 0x08 to 130, 0x09 to 45, 0x0B to 30, 0x0C to 180, 0x0D to 25,
            0x11 to 75, 0x14 to 0x00, 0x15 to 0xFF, 0x16 to 95, 0x17 to 61, 0x1A to 100, 0x1B to 101,
        ),
    )

    private fun consult(ecu: VirtualConsultEcu) = LegacyMeasurementSource(ConsultSession(ecu), LegacyDefinitions.NISSAN_CONSULT, synthetic = true)

    @Test
    fun consultValues() {
        val ecu = consultEcu()
        val source = consult(ecu)
        repeat(2) {
            val s = source.all()
            val expected = mapOf(
                "rpm" to 1462.5, "maf" to 1.5, "coolant" to 80.0, "o2" to 0.45, "speed" to 60.0, "battery" to 14.4, "throttle" to 0.5,
                "intake_temp" to 25.0, "injection" to 2.55, "timing" to 15.0, "idle_valve" to 30.5, "alpha" to 100.0, "alpha_rh" to 101.0,
            )
            expected.forEach { (id, v) -> assertEquals(v, s.value(id)!!, 1e-9, id) }
            assertTrue(s.all { it.synthetic })
            assertFalse(ecu.streaming)
        }
        assertEquals(1, ecu.written.windowed(3).count { it == ConsultAllowlist.INIT }, "one initialisation is enough")
        assertEquals(emptyList(), ecu.foreign)
        assertFalse(0x0A in ecu.written)
    }

    @Test
    fun consultStopsAStreamLeftOverFromBefore() {
        val ecu = consultEcu()
        assertEquals(180, ConsultSession(ecu).read(listOf(0x0C)).raw()[0x0C])
        bytesOf(listOf(0x5A, 0x08, 0xF0)).let(ecu::write)
        assertTrue(ecu.streaming)
        assertEquals(180, ConsultSession(ecu).read(listOf(0x0C)).raw()[0x0C])
    }

    @Test
    fun consultRejectedRegisterDoesNotTakeTheOthersAlong() {
        val ecu = consultEcu().apply { registers.remove(0x1B) }
        val source = consult(ecu)
        val key = source.catalog().keys.single { it.id == "nissan.consult.alpha_rh" }
        val first = source.all()
        assertEquals(1462.5, first.value("rpm"))
        assertEquals(MissingReason.NEGATIVE_RESPONSE, first.single { it.key == key }.missingReasonOrNull)
        val second = source.all().single { it.key == key }.reading
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, assertIs<Reading.Missing>(second).reason)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, second.evidence)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, source.catalog()[key])
        ecu.written.clear()
        source.all()
        assertFalse(0x1B in ecu.written, "not asked again")
    }

    @Test
    fun consultLostRequestByteNeverStartsAnything() {
        // Losing any one byte that we send: no value from it, nothing foreign, and the next read works.
        val sent = consultEcu().also { ConsultSession(it).read(listOf(0x00, 0x08)) }.written.size
        for (lose in 0 until sent) {
            val ecu = consultEcu()
            var n = 0
            ecu.onLine = { b -> b.takeIf { n++ != lose } }
            val session = ConsultSession(ecu)
            session.read(listOf(0x00, 0x08)).raw().forEach { (r, v) -> if (v != null) assertEquals(ecu.registers[r], v, "byte $lose lost") }
            assertEquals(emptyList(), ecu.foreign, "byte $lose lost")
            ecu.onLine = { it }
            assertEquals(mapOf<Int, Int?>(0x00 to 0x00, 0x08 to 130), session.read(listOf(0x00, 0x08)).raw(), "after byte $lose lost")
        }
    }

    @Test
    fun consultWrongEchoOrExtraByteMeansNoStart() {
        val faults = mapOf<String, (List<Int>) -> List<Int>>(
            "wrong command echo" to { r -> if (r == listOf(0xA5)) listOf(0xA4) else r },
            "wrong register echo" to { r -> if (r == listOf(0x08)) listOf(0x09) else r },
            "extra byte" to { r -> if (r == listOf(0x08)) listOf(0x08, 0x08) else r },
            "silent" to { r -> if (r == listOf(0xA5)) emptyList() else r },
        )
        for ((name, fault) in faults) {
            val ecu = consultEcu().apply { reply = fault }
            assertNull(ConsultSession(ecu).read(listOf(0x08)).raw()[0x08], name)
            assertFalse(ConsultAllowlist.START in ecu.written, name)
        }
    }

    @Test
    fun consultInitialisation() {
        val silent = consultEcu().apply { reply = { emptyList() } }
        assertEquals(setOf<MissingReason?>(MissingReason.TIMEOUT), consult(silent).all().reasons())
        assertFalse(ConsultAllowlist.SELECT in silent.written)
        val otherUnit = consultEcu().apply { reply = { r -> if (r == listOf(0x10)) listOf(0x12) else r } }
        assertNull(ConsultSession(otherUnit).read(listOf(0x08)).raw()[0x08])
        assertFalse(ConsultAllowlist.SELECT in otherUnit.written)
        val zeros = consultEcu().apply { reply = { r -> if (r == listOf(0x10)) listOf(0, 0, 0x10) else r } }
        assertEquals(130, ConsultSession(zeros).read(listOf(0x08)).raw()[0x08])
    }

    @Test
    fun consultDamagedFrameGivesNoValue() {
        val regs = listOf(0x04, 0x08, 0x0C)
        val faults = mapOf<String, (List<Int>) -> List<Int>>(
            "lost data byte" to { f -> f.filterIndexed { i, _ -> i != 3 } },
            "lost last byte" to { f -> f.dropLast(1) },
            "extra data byte" to { f -> f.take(3) + 0x77 + f.drop(3) },
            "extra byte after" to { f -> f + 0x77 },
            "wrong length" to { f -> listOf(f[0], f[1] + 1) + f.drop(2) },
            "lost header" to { f -> f.drop(1) },
            "nothing" to { emptyList() },
        )
        for ((name, fault) in faults) {
            val ecu = consultEcu().apply { frame = fault }
            val session = ConsultSession(ecu)
            assertEquals(setOf<Int?>(null), session.read(regs).raw().values.toSet(), name)
            ecu.frame = { it }
            assertEquals(listOf<Int?>(0x01, 130, 180), session.read(regs).raw().values.toList(), "after: $name")
        }
    }

    // ---- MUT-II

    private fun mutEcu() = VirtualMutEcu(
        mutableMapOf(0x06 to 25, 0x10 to 120, 0x11 to 65, 0x13 to 40, 0x14 to 190, 0x15 to 202, 0x17 to 51, 0x1A to 8, 0x21 to 32, 0x2F to 30),
    )

    @Test
    fun mutValues() {
        val session = MutSession(mutEcu())
        assertTrue(session.start())
        val s = LegacyMeasurementSource(session, LegacyDefinitions.MITSUBISHI_MUT, synthetic = true).all()
        val expected = mapOf(
            "timing" to 5.0, "coolant" to 80.0, "intake_temp" to 25.0, "o2" to 0.78, "battery" to 13.927, "baro" to 98.98,
            "throttle" to 20.0, "airflow" to 50.0, "rpm" to 1000.0, "speed" to 60.0,
        )
        expected.forEach { (id, v) -> assertEquals(v, s.value(id)!!, 1e-9, id) }
    }

    @Test
    fun mutWritesNothingWithoutTheRightStartAnswer() {
        for (answer in listOf(listOf(), listOf(0x55, 0xEF), listOf(0x55, 0x73, 0x85), listOf(0xC0, 0xC0, 0x55, 0xEF, 0x85), listOf(0x55, 0xEF, 0x85, 0x00))) {
            val ecu = mutEcu()
            while (ecu.read(ByteArray(3), 1) > 0) Unit
            ecu.noise(*answer.toIntArray())
            val session = MutSession(ecu)
            assertFalse(session.start(), "$answer")
            assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), session.read(listOf(0x21)).reasons())
            assertEquals(emptyList(), ecu.written)
        }
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), MutSession(mutEcu()).read(listOf(0x21)).reasons())
    }

    @Test
    fun mutWrongEchoEndsTheSession() {
        val ecu = mutEcu()
        val session = MutSession(ecu).also { it.start() }
        ecu.onLine = { it xor 0x80 }
        assertEquals(setOf<MissingReason?>(MissingReason.UNEXPECTED_RESPONSE), session.read(listOf(0x21)).reasons())
        ecu.onLine = { it }
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), session.read(listOf(0x21, 0x14)).reasons())
        assertEquals(listOf(0x21), ecu.written)
    }

    @Test
    fun mutLostExtraAndLateBytes() {
        val ecu = mutEcu()
        val session = MutSession(ecu).also { it.start() }
        fun one() = session.read(listOf(0x21))
        ecu.reply = { it.take(1) }
        assertEquals(setOf<MissingReason?>(MissingReason.TIMEOUT), one().reasons())
        ecu.noise(0x99) // the value after all, too late
        ecu.reply = { it }
        assertEquals(32, one().raw()[0x21])
        ecu.reply = { it + 0x01 }
        assertEquals(setOf<MissingReason?>(MissingReason.AMBIGUOUS_RESPONSE), one().reasons())
        ecu.reply = { it }
        assertEquals(32, one().raw()[0x21])
        ecu.reply = { it.drop(1) } // echo lost, value there
        assertNull(one().raw()[0x21])
    }

    @Test
    fun mutSilenceEndsTheSession() {
        val ecu = mutEcu()
        val session = MutSession(ecu).also { it.start() }
        ecu.reply = { emptyList() }
        repeat(3) { assertEquals(setOf<MissingReason?>(MissingReason.TIMEOUT), session.read(listOf(0x21)).reasons()) }
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), session.read(listOf(0x21)).reasons())
        assertEquals(3, ecu.written.size)
    }

    // ---- SDL

    private fun sdlEcu() = VirtualSdlEcu(
        mutableMapOf(
            0x04 to 0x13, 0x05 to 0x88, 0x07 to 60, 0x08 to 192, 0x09 to 104, 0x0B to 64, 0x0C to 32, 0x0F to 62, 0x10 to 100, 0x11 to 186,
            0x13 to 144, 0x16 to 180,
        ),
    )

    private fun sdl(ecu: VirtualSdlEcu) = LegacyMeasurementSource(SdlSession(ecu), LegacyDefinitions.SUZUKI_SDL, synthetic = true)

    @Test
    fun sdlValuesInOneRequest() {
        val ecu = sdlEcu()
        val s = sdl(ecu).all()
        val expected = mapOf(
            "rpm" to 975.0, "speed" to 60.0, "coolant" to 80.0, "intake_temp" to 25.0, "throttle" to 1.25, "o2" to 0.625, "timing" to 10.0,
            "map" to 45.511, "baro" to 101.27684, "fuel_trim" to 12.5, "battery" to 14.0625,
        )
        expected.forEach { (id, v) -> assertEquals(v, s.value(id)!!, 1e-9, id) }
        assertEquals(12 + 3, ecu.written.size)
    }

    @Test
    fun sdlSpeedMarkedInvalidIsMissing() {
        val s = sdl(sdlEcu().apply { memory[0x04] = 0x53 }).all().single { it.key.id == "suzuki.sdl.rpm" }
        assertEquals(MissingReason.DECODE_FAILED, s.missingReasonOrNull)
    }

    @Test
    fun sdlDamagedAnswerGivesNoValue() {
        val size = 4 // echo of a one-address request
        val faults = mapOf<String, Pair<MissingReason, (List<Int>) -> List<Int>>>(
            "silence" to (MissingReason.TIMEOUT to { emptyList() }),
            "echo only" to (MissingReason.TIMEOUT to { it.take(size) }),
            "no echo" to (MissingReason.UNEXPECTED_RESPONSE to { it.drop(size) }),
            "wrong echo" to (MissingReason.UNEXPECTED_RESPONSE to { listOf(0x15) + it.drop(1) }),
            "short" to (MissingReason.MALFORMED_FRAME to { it.dropLast(1) }),
            "extra" to (MissingReason.AMBIGUOUS_RESPONSE to { it + 0 }),
            "bad checksum" to (MissingReason.MALFORMED_FRAME to { it.dropLast(1) + (it.last() xor 1) }),
            "other header" to (MissingReason.UNEXPECTED_RESPONSE to { it.take(size) + sdlFrame(0x10, listOf(1)) }),
            "other length" to (MissingReason.MALFORMED_FRAME to { it.take(size) + sdlFrame(0x13, listOf(1, 2)) }),
        )
        for ((name, f) in faults) {
            val ecu = sdlEcu().apply { reply = f.second }
            val session = SdlSession(ecu)
            assertEquals(setOf<MissingReason?>(f.first), session.read(listOf(0x08)).reasons(), name)
            ecu.reply = { it }
            assertEquals(192, session.read(listOf(0x08)).raw()[0x08], "after: $name")
        }
    }

    // ---- common

    @Test
    fun extremeRawValuesAreNeitherLimitedNorDropped() {
        for (raw in listOf(0x00, 0xFF)) {
            val c = consult(consultEcu().apply { registers.keys.toList().forEach { registers[it] = raw } }).all()
            assertEquals(raw - 50.0, c.value("coolant"))
            assertEquals(110.0 - raw, c.value("timing"))
            assertEquals(raw * 257 * 12.5, c.value("rpm"))
            val m = MutSession(mutEcu().apply { values.keys.toList().forEach { values[it] = raw } }).also { it.start() }
            assertEquals(raw * 31.25, LegacyMeasurementSource(m, LegacyDefinitions.MITSUBISHI_MUT, true).all().value("rpm"))
            val s = sdl(sdlEcu().apply { memory.keys.toList().forEach { memory[it] = raw } }).all()
            assertEquals(raw * 0.625 - 40, s.value("coolant"))
            assertEquals(raw * 0.64844 - 19.333, s.value("map"))
        }
    }

    @Test
    fun unpluggedAndForeignKeys() {
        val ecu = consultEcu()
        val source = consult(ecu)
        val keys = source.catalog().keys.toList()
        source.all()
        ecu.close()
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), source.all().reasons(), "never the older value")
        val m = mutEcu()
        val session = MutSession(m).also { it.start() }
        m.close()
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), session.read(listOf(0x21, 0x14)).reasons())
        val s = sdlEcu().also { it.close() }
        assertEquals(setOf<MissingReason?>(MissingReason.LINK_DOWN), sdl(s).all().reasons())
        val foreign = LegacyDefinitions.MITSUBISHI_MUT.first().key
        val order = listOf(keys[1], foreign, keys[0], keys[1])
        val polled = source.poll(order, 7)
        assertEquals(order, polled.map { it.key })
        assertEquals(MissingReason.NOT_DEFINED, polled[1].missingReasonOrNull)
    }
}
