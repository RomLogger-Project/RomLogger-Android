package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.j2534.maker.ManufacturerCatalog
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObdCatalogTest {
    private val plain = ObdProduct.catalog(null)
    private fun recipe(id: String) = (plain as DefinedObdCatalog).recipes.getValue(id)

    @Test fun `the twelve standard items come first with the core's names and units`() {
        assertEquals(StandardParameters.ECU_ALL.map { Triple(it.parameterId, it.name, it.unit) }, plain.items.take(12).map { Triple(it.parameterId, it.name, it.unit) })
        assertEquals(setOf("ecu.iam", "ecu.knock_correction", "ecu.afr"), plain.items.filter { !it.readable }.map { it.parameterId }.toSet())
        val pids = mapOf(
            "ecu.engine_speed" to 0x0C, "ecu.throttle" to 0x11, "ecu.coolant_temp" to 0x05, "ecu.intake_air_temp" to 0x0F, "ecu.vehicle_speed" to 0x0D,
            "ecu.ignition_timing" to 0x0E, "ecu.maf" to 0x10, "ecu.battery_voltage" to 0x42,
        )
        for ((id, pid) in pids) {
            assertEquals(Recipe.Pid(pid), recipe(id))
            val unit = Obd2Pids.ALL.getValue(pid).unit
            assertEquals(StandardParameters.byId(id)!!.unit, mapOf("°C" to "C", "°" to "deg")[unit] ?: unit, id)
        }
        assertEquals(Recipe.Boost, recipe("ecu.boost"))
    }

    @Test fun `the short label of every unverified item keeps its mark`() {
        var checked = 0
        for (set in ObdProduct.makerSets()) for (i in ObdProduct.catalog(set.id).items.filter { it.parameterId.startsWith("ecu.mfr_") }) {
            val mark = if (i.confidence == DefinitionConfidence.PREDICTED) "予測 " else "未確認 "
            val label = SelectedItems.widget(i.parameterId, ObdProduct.catalog(set.id).vocabulary::find) { null }!!.label
            assertTrue(label.startsWith(mark) && label.length in mark.length + 1..48, label)
            assertTrue("実車未確認" in i.name)
            checked++
        }
        assertTrue(checked > 100)
        // Items without a mark look as before.
        assertEquals("A long name that is cut at", UnverifiedMark.label("A long name that is cut at the end", 26))
    }

    @Test fun `every source of the shipped definitions is in the notices`() {
        val text = ObdProduct.definitionSources()
        assertEquals(java.io.File("../THIRD_PARTY_NOTICES.md").readText(), text)
        val sources = java.io.File("src/main/resources/manufacturer-definitions").listFiles()!!.flatMap { f -> f.readLines().filter { it.startsWith("source |") } }.map { l -> l.split('|').map { it.trim() } }
        assertTrue(sources.size > 50)
        for ((_, id, url, terms) in sources) assertTrue("- $id: $url\n  利用条件: $terms。" in text, id)
    }

    /** Recordings and profiles keep these ids: this list may grow, never change. */
    @Test fun `ids of the other PIDs are pinned`() {
        val expected = mapOf(
            0x04 to "engine_load", 0x06 to "short_fuel_trim_1", 0x07 to "long_fuel_trim_1", 0x08 to "short_fuel_trim_2", 0x09 to "long_fuel_trim_2",
            0x0A to "fuel_pressure", 0x0B to "manifold_pressure", 0x1F to "run_time", 0x21 to "distance_with_mil", 0x2F to "fuel_level",
            0x33 to "barometric_pressure", 0x43 to "absolute_load", 0x44 to "commanded_lambda", 0x45 to "relative_throttle", 0x46 to "ambient_temp",
            0x49 to "accelerator_d", 0x4A to "accelerator_e", 0x4C to "commanded_throttle", 0x5C to "oil_temp", 0x5E to "fuel_rate",
            0x14 to "o2_voltage_b1s1", 0x15 to "o2_voltage_b1s2", 0x22 to "rail_pressure_relative", 0x23 to "rail_pressure", 0x24 to "lambda_b1s1",
            0x25 to "lambda_b1s2", 0x2C to "commanded_egr", 0x2D to "egr_error", 0x2E to "evap_purge", 0x34 to "lambda_b1s1_current",
            0x35 to "lambda_b1s2_current", 0x3C to "catalyst_temp_b1s1", 0x3D to "catalyst_temp_b2s1", 0x3E to "catalyst_temp_b1s2", 0x3F to "catalyst_temp_b2s2",
            0x47 to "throttle_b", 0x52 to "ethanol", 0x59 to "rail_pressure_absolute", 0x5A to "relative_accelerator", 0x5B to "hybrid_battery",
            0x5D to "injection_timing", 0x61 to "demanded_torque", 0x62 to "actual_torque", 0x63 to "reference_torque",
        ).toSortedMap().mapValues { "ecu.obd_${it.value}" }
        val extra = plain.items.drop(12)
        assertEquals(expected.entries.map { it.value to Recipe.Pid(it.key) }, extra.map { it.parameterId to recipe(it.parameterId) })
        // Every PID the client decodes is covered, once.
        assertEquals(Obd2Pids.ALL.keys, plain.items.mapNotNull { (recipe(it.parameterId) as? Recipe.Pid)?.pid }.also { assertEquals(it.size, it.toSet().size) }.toSet())
    }

    @Test fun `ids of all sets are unique, within the limits, and names carry the mark`() {
        assertEquals(listOf(ObdProduct.SSM_OVER_CAN, ObdProduct.J1939), ObdProduct.makerSets().take(2).map { it.id })
        val sets = ObdProduct.makerSets().drop(2)
        assertEquals(ManufacturerCatalog.loadAll().map { it.id }, sets.map { it.id })
        val seen = HashSet<String>()
        for (set in sets) {
            val c = ObdProduct.catalog(set.id)
            assertEquals(set.id, c.makerSetId)
            assertEquals(plain.items, c.items.take(plain.items.size))
            val own = c.items.drop(plain.items.size)
            assertEquals(set.published + set.predicted, own.size)
            assertEquals(set.predicted, own.count { it.name.endsWith("（予測・実車未確認）") && it.confidence == DefinitionConfidence.PREDICTED })
            assertEquals(set.published, own.count { it.name.endsWith("（実車未確認）") && it.confidence == DefinitionConfidence.PUBLISHED_UNVERIFIED })
            for (i in own) {
                assertTrue(i.parameterId.startsWith("ecu.mfr_${set.id}_"))
                assertTrue(seen.add(i.parameterId), i.parameterId)
            }
            for (i in c.items) {
                assertTrue(Regex("[a-z0-9_.]{1,64}").matches(i.parameterId), i.parameterId)
                assertTrue(i.name.length in 1..256 && i.unit.length <= 32, i.parameterId)
                assertEquals(ChannelKind.ECU, c.vocabulary.find(i.parameterId)?.channel)
            }
        }
        assertFailsWith<IllegalArgumentException> { ObdProduct.catalog("no_such_set") }
    }

    @Test fun `the core's profile validator accepts every item of a catalog and no foreign one`() {
        val c = ObdProduct.catalog("subaru_cvt")
        val v = MeasurementProfileValidator(c.vocabulary)
        fun profile(ids: List<String>) = MeasurementProfile(
            profileId = "p", version = 1, name = "n", ecuParameters = ids, ecuTargetHz = 1.0,
            gnssEnabled = false, gnssHz = 1.0, imuEnabled = false, imuHz = 10.0,
        )
        assertTrue(v.validate(profile(c.items.map { it.parameterId })).isValid)
        assertEquals(listOf(MeasurementProfileValidator.UNKNOWN_PARAMETER), MeasurementProfileValidator(plain.vocabulary).validate(profile(listOf("ecu.mfr_subaru_cvt_cvt_temp"))).codes())
        assertNull(plain.vocabulary.find("gnss.speed"))
    }

    @Test fun `the fingerprint is stable and differs per set`() {
        val all = listOf(null) + ObdProduct.makerSets().map { it.id }
        val prints = all.map { ObdProduct.catalog(it).fingerprint }
        assertEquals(prints.size, prints.toSet().size)
        assertTrue(prints.all { Regex("[0-9a-f]{64}").matches(it) })
        assertEquals(plain.fingerprint, ObdProduct.catalog(null).fingerprint)
        assertNotEquals(plain.fingerprint, prints[1])
    }

    @Test fun `slow items take turns, an item without a turn is left out`() {
        val fast = listOf("ecu.engine_speed", "ecu.iam")
        val slow = listOf("ecu.coolant_temp", "ecu.battery_voltage")
        val s = ObdReadSchedule(plain, fast + slow)
        assertEquals(fast + slow, s.next())
        assertEquals(List(2) { listOf(fast + slow[0], fast + slow[1], fast, fast) }.flatten(), List(8) { s.next() })
        val onlySlow = ObdReadSchedule(plain, slow + "ecu.afr")
        repeat(3) { assertEquals(slow + "ecu.afr", onlySlow.next()) }
    }
}
