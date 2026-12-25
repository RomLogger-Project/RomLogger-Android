package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.vehicle.DecoderRef.RecordSlice
import io.github.zawa356.romlogger.j2534.vehicle.VehicleDefinitions
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManufacturerDefinitionsTest {
    private val shipped by lazy { ManufacturerCatalog.loadAll() }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // --- shipped files -------------------------------------------------------------------

    @Test
    fun indexNamesEveryShippedFile() {
        val dir = File(assertNotNull(javaClass.getResource(ManufacturerCatalog.RESOURCE_DIRECTORY)).toURI())
        assertEquals(dir.list()!!.map { it.removeSuffix(".txt") }.sorted(), ManufacturerCatalog.FILES)
    }

    @Test
    fun shippedEntriesAreValidAttributedAndNeverLookConfirmed() {
        assertTrue(shipped.size >= 25)
        for (set in shipped) {
            assertFalse(set.synthetic, set.id)
            assertEquals(emptyList(), VehicleDefinitions.validate(set.vehicleDefinition), set.id)
            for (p in set.parameters) {
                assertEquals(DataOrigin.MANUFACTURER_SPECIFIC, p.key.origin, p.id)
                // Nothing was tried on a vehicle yet. Promote an entry together with its 'verified' line and this list.
                assertTrue(p.key.confidence in setOf(DefinitionConfidence.PUBLISHED_UNVERIFIED, DefinitionConfidence.PREDICTED), p.id)
                assertTrue(p.sources.isNotEmpty() && p.sources.all { it.url.startsWith("https://") }, p.id)
                assertFalse(ForbiddenIdentifiers.IDENTITY_NAME.containsMatchIn(p.definition.name), p.id)
                assertNull(ForbiddenIdentifiers.refusal(p.record.service, p.record.identifier), p.id)
            }
        }
    }

    @Test
    fun shippedReadsPassThePolicyOnlyWithOptIn() {
        for (set in shipped) {
            val on = ManufacturerReadOnlyPolicy(set, set.optIn("test"))
            val off = ManufacturerReadOnlyPolicy(set)
            for (record in set.parameters.map { it.record }.distinct()) {
                val id = record.identifier
                val request = if (record.service == ReadService.LOCAL_ID) b(0x21, id) else b(0x22, id ushr 8, id)
                assertNull(on.checkPayload(record.ecu, request), "${set.id} $record")
                assertNotNull(off.checkPayload(record.ecu, request), "${set.id} $record")
            }
        }
    }

    /** Values worked out by hand from the formulas as the sources print them. */
    @Test
    fun conversionsAgreeWithThePublishedFormulas() {
        fun check(id: String, vararg bytes: Int, expected: Double, tolerance: Double = 0.01) {
            val p = shipped.flatMap { it.parameters }.single { it.id == "mfr.$id" }
            val record = ByteArray(p.decoder.dataLength)
            bytes.forEachIndexed { i, v -> record[p.decoder.byteOffset + i] = v.toByte() }
            assertEquals(expected, assertNotNull(p.decoder.decode(record)), tolerance, id)
            assertTrue(expected in p.plausible, id)
        }
        fun c(fahrenheit: Double) = (fahrenheit - 32) / 1.8
        val raw = 0x8000
        check("toyota_lc200_57.atf_pan", 0x80, 0x00, expected = c((raw * 7.0 / 100 - 400) / 10), tolerance = 1.0) // the posted factor 0.07 is rounded
        check("subaru_cvt.cvt_temp", 130, expected = c(130 * 9.0 / 5 - 58))
        check("ford_escape_2013.atf", 0x05, 0xA0, expected = c((0x5A0 * 9.0 / 8 + 320) / 10))
        check("ram_68rfe.atf", 0x2D, 0x00, expected = c(0x2D00 / 64.0))
        check("gm_gen5_v8.oil_pressure", 100, expected = 100 * 0.578 * 6.894757, tolerance = 0.1)
        check("mercedes_2130.atf", 140, expected = 90.0)
        check("hyundai_cn7_16mpi.rpm", 0x10, 0x27, expected = 2500.0)
        check("hyundai_cn7_16mpi.knock_retard_1", 0xF1, expected = -3.0)
        check("renault_k9k.coolant_temp", 0x0E, 0x2E, expected = (0x0E2E - 2730) / 10.0)
        check("vag_eup.hv_current", 0x07, 0xD4, expected = (0x07D4 - 2044) / 4.0)
        check("mg_ev.hv_current", 0x9C, 0x40, expected = 0.0)
        check("nissan_leaf_gen1.hv_voltage", 0x8C, 0xA0, expected = 360.0)
    }

    // --- record fields -------------------------------------------------------------------

    @Test
    fun recordFieldDecoding() {
        val r = b(0x12, 0x34, 0xFE, 0xD4)
        assertEquals(4660.0, RecordSlice(4, true, 0, 2, 1.0).decode(r))
        assertEquals(13330.0, RecordSlice(4, true, 0, 2, 1.0, littleEndian = true).decode(r))
        assertEquals(-300.0, RecordSlice(4, true, 2, 2, 1.0, signed = true).decode(r))
        assertEquals(65236.0, RecordSlice(4, true, 2, 2, 1.0).decode(r))
        assertEquals(3.0, RecordSlice(4, true, 1, 1, 1.0, bitShift = 4, bitWidth = 4).decode(r))
        assertEquals(-2.0, RecordSlice(4, true, 2, 1, 1.0, signed = true, bitShift = 0, bitWidth = 4).decode(r))
        assertEquals(305462996.0, RecordSlice(4, true, 0, 4, 1.0).decode(r))
        assertEquals(-1.0, RecordSlice(4, true, 0, 4, 1.0, signed = true).decode(b(0xFF, 0xFF, 0xFF, 0xFF)))
        assertEquals(-128.0..127.0, RecordSlice(1, true, 0, 1, 1.0, signed = true).encodableRange())
    }

    @Test
    fun recordLengthIsCheckedNotPadded() {
        val exact = RecordSlice(3, true, 0, 1, 1.0)
        val atLeast = exact.copy(exactLength = false)
        for (n in 0..6) {
            assertEquals(n == 3, exact.decode(ByteArray(n)) != null, "exact $n")
            assertEquals(n >= 3, atLeast.decode(ByteArray(n)) != null, "at least $n")
        }
    }

    @Test
    fun recordFieldRules() {
        val ok = RecordSlice(4, true, 0, 2, 1.0)
        assertEquals(emptyList(), ok.errors())
        for (bad in listOf(
            ok.copy(dataLength = 0), ok.copy(dataLength = 5000), ok.copy(byteCount = 0), ok.copy(byteCount = 5, dataLength = 9), ok.copy(byteOffset = 3),
            ok.copy(byteOffset = -1), ok.copy(bitShift = 16), ok.copy(bitShift = 10, bitWidth = 7), ok.copy(bitWidth = -1), ok.copy(scale = 0.0), ok.copy(offset = Double.NaN),
        )) assertTrue(bad.errors().isNotEmpty(), "$bad")
    }

    // --- parser errors -------------------------------------------------------------------

    private val head = "source | S | https://example.invalid/a | facts only\nset | t | Make\nscope | any\necu | e | 7E0 | 7E8 | 1 |\n"
    private val param = "param | p | e | 22 | 1234 | 2 | 0:2 | u | 1 | 0 | °C | 0..100 | PUBLISHED_UNVERIFIED | S | Name | note"

    private fun errors(text: String) = assertFailsWith<ManufacturerDefinitionException>(text) { ManufacturerDefinitionParser.parse("f.txt", text) }.errors

    @Test
    fun minimalFileParses() {
        val set = ManufacturerDefinitionParser.parse("f.txt", head + param).single()
        assertEquals("mfr.t.p", set.parameters.single().id)
        assertEquals(set.parameters.size, ManufacturerDefinitionParser.parse("f.txt", "\uFEFF" + (head + param).replace("\n", "\r\n")).single().parameters.size)
    }

    @Test
    fun everyViolationIsReportedWithItsLine() {
        fun one(from: String, to: String, message: String) {
            assertTrue(from in param, from)
            val e = errors(head + param.replace(from, to))
            assertTrue(e.any { it.startsWith("f.txt:5: ") && message in it }, "$to -> $e")
        }
        one("| p |", "| P |", "must match")
        one("| e |", "| x |", "unknown ecu")
        one("| 22 |", "| 2E |", "not a read service")
        one("| 22 |", "| 23 |", "not a read service")
        one("| 1234 |", "| 123 |", "4 hex digits")
        one("| 1234 |", "| 12G4 |", "hex number")
        one("| 1234 |", "| F190 |", "identity")
        one("| 1234 |", "| F18C |", "identity")
        one("| 2 |", "| two |", "record length")
        one("0:2", "0-2", "offset:count")
        one("0:2", "1:2", "does not fit")
        one("0:2", "0:2/12:8", "does not fit")
        one("0:2", "0:2/0:0", "bit width")
        one("| u |", "| x |", "signedness")
        one("| 1 | 0 |", "| 0 | 0 |", "non-zero scale")
        one("| 1 | 0 |", "| a | 0 |", "not a number")
        one("0..100", "100..0", "min < max")
        one("0..100", "-20..-10", "cannot be reached")
        one("PUBLISHED_UNVERIFIED", "SURE", "unknown confidence")
        one("PUBLISHED_UNVERIFIED", "STANDARD", "reserved")
        one("PUBLISHED_UNVERIFIED", "SYNTHETIC", "belong together")
        one("| S |", "| Q |", "unknown source")
        one("| S |", "| |", "no source")
        one("| Name |", "| Serial number |", "identity")
        one("| note", "| a | b", "takes 15 fields")
        assertTrue(errors(head + param.replace("PUBLISHED_UNVERIFIED", "PREDICTED").replace("| note", "|")).any { "explain the prediction" in it })
    }

    @Test
    fun fileLevelRules() {
        fun has(text: String, message: String) = assertTrue(errors(text).any { message in it }, "$message -> ${errors(text)}")
        has("", "no definition set")
        has("$head$param\nbogus | 1", "unknown statement")
        has("scope | x", "before the first 'set'")
        has(head.replace("scope | any\n", "") + param, "no scope")
        has("$head$param\n$param", "duplicate parameter id")
        has("$head$param\n" + param.replace("| p |", "| q |"), "duplicate address")
        has("$head$param\n" + param.replace("| p |", "| q |").replace("| 2 | 0:2", "| 3 | 1:2"), "different lengths")
        has("source | U | https://example.invalid/b | x\n$head$param", "never cited")
        has("$head" + "ecu | f | 7E1 | 7E9 | 1 |\n$param", "never used")
        has("$head" + "ecu | f | 7E0 | 7E8 | 1 |\n$param", "two ecus")
        has(head.replace("7E0", "7DF") + param, "broadcast")
        has(head.replace("7E0", "123") + param, "outside the diagnostic range")
        has(head.replace("| 1 |", "| 4 |") + param, "outside 1..3")
        has("$head$param\n${head.lines().drop(1).joinToString("\n")}$param", "duplicate set")
    }

    @Test
    fun verifiedNeedsARecordAndTheOtherWayRound() {
        val v = param.replace("PUBLISHED_UNVERIFIED", "VEHICLE_VERIFIED")
        assertTrue(errors(head + v).any { "without a 'verified' statement" in it })
        assertTrue(errors("$head$param\nverified | p | 2026-01-01 | car | gauge").any { "not a VEHICLE_VERIFIED" in it })
        val set = ManufacturerDefinitionParser.parse("f.txt", "$head$v\nverified | p | 2026-01-01 | car | compared with a gauge").single()
        assertEquals(DefinitionConfidence.VEHICLE_VERIFIED, set.parameters.single().key.confidence)
        assertEquals("car", set.verifications.single().vehicle)
    }

    @Test
    fun optInNamesOnlyKnownParameters() {
        assertFailsWith<IllegalArgumentException> { shipped.first().optIn("test", setOf("mfr.other.x")) }
        assertFailsWith<IllegalArgumentException> { shipped.first().optIn(" ") }
    }
}
