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

    private fun parameter(id: String) = shipped.flatMap { it.parameters }.single { it.id == "mfr.$id" }

    /** Values worked out by hand from the formulas as the sources print them; records are written out literally. */
    @Test
    fun conversionsAgreeWithThePublishedFormulas() {
        fun check(id: String, record: ByteArray, expected: Double, tolerance: Double = 0.01) {
            val p = parameter(id)
            assertEquals(expected, assertNotNull(p.decoder.decode(record), id), tolerance, id)
            assertTrue(expected in p.plausible, id)
        }
        fun c(fahrenheit: Double) = (fahrenheit - 32) / 1.8
        // The posted factor 0.07 is rounded, hence the tolerance.
        check("toyota_lc200_57.atf_pan", b(0x80, 0x00, 0, 0), c((0x8000 * 7.0 / 100 - 400) / 10), tolerance = 1.0)
        check("subaru_cvt.cvt_temp", b(130), c(130 * 9.0 / 5 - 58))
        check("ford_escape_2013.atf", b(0x05, 0xA0), c((0x5A0 * 9.0 / 8 + 320) / 10))
        check("ram_68rfe.atf", b(0x2D, 0x00), c(0x2D00 / 64.0))
        check("gm_gen5_v8.oil_pressure", b(100), 100 * 0.578 * 6.894757, tolerance = 0.1)
        check("renault_k9k.coolant_temp", b(0x0E, 0x2E), (0x0E2E - 2730) / 10.0)
        check("vag_eup.hv_current", b(0x07, 0xD4), (0x07D4 - 2044) / 4.0)
        check("mg_ev.hv_current", b(0x9C, 0x40), 0.0)
        check("toyota_prius_gen4.inverter_coolant_temp", b(90), c(90 * 9.0 / 5 - 40))
        check("byd_atto3.hv_voltage", b(0x90, 0x01), 400.0)
        check("byd_atto3.hv_current", b(0xEC, 0x13), 10.0)
        check("jaguar_ipace.hv_soc", b(0x1D, 0x4C), 75.0)
        check("jaguar_ipace.hv_temp_max", b(130), 25.0)
        check("mazda_cx5_tpms.tyre_1_pressure", b(168), 168 * 1373 / 1000.0 * 0.145037738 * 6.894757, tolerance = 0.1)
        check("isuzu_dmax_2014.atf", b(130), 90.0)
        check("nissan_patrol_y62.oil_temp", b(140), 90.0)
        check("renault_zoe_ph2.hv_current", b(0x7F, 0x00), 0x7F00 / 32.0 - 1020)
        check("renault_zoe_ph2.hv_temp_avg", b(0x04, 0x00), (0x0400 - 640) / 16.0)
        check("renault_zoe_ph2.inverter_temp", b(0x00, 0xB4, 0x00), 0xB400 / 512.0 - 40)
        check("renault_zoe_ph2.rotor_temp", b(0x2D, 0x00), 0x2D00 / 128.0 - 40)
        check("renault_zoe_ph2.cabin_temp", b(0x02, 0x58), (600 - 400) / 10.0)
        check("smart_eq_453.dcdc_voltage", b(100), 4 + 100 * 0.1)
        check("smart_ed_451.hv_current", b(0xFE, 0xC0), -320 / 32.0)
        check("maxus_t90ev.hv_current", b(0x7F, 0x9C), (0x7F9C - 32768) / 10.0)
        check("maxus_euniq6.hv_current", b(0x13, 0x24), (0x1324 - 5000) / 10.0)
        check("maxus_euniq6.tyre_pressure_fl", b(0x00, 0x5A), 3.122 * 90 - 29.26)
        check("mg_ev.hv_soc", b(0x02, 0x58), 60.0)
        check("mg_ev.vehicle_speed", b(0x62, 0x70), (25200 - 20000) / 100.0)
        check("mg_ev.motor_rpm", b(0x83, 0xE7), 0x83E7 - 32767.0)
        check("ford_mach_e.vehicle_speed", b(0x32, 0x00), 0x3200 / 128.0)
        check("gm_bolt_ev.hv_current", b(0xFE, 0x70), -400 / 20.0)
        check("jaguar_ipace.hv_current", b(0x81, 0x90), 400 / 40.0)
        check("vag_simos18.oil_temp", b(0x0E, 0x2E), (0x0E2E - 2731.4) / 10)
        check("vag_simos18.ambient_pressure", b(0x2F, 0xBB), 0x2FBB / 120.60176665439)
        check("vag_simos18.knock_retard_1", b(0xFE, 0xD4), -3.0)
        check("vag_simos18.wastegate", b(0x0F, 0xA0), 100 - 4000 / 100.0)
        check("vag_eup.cell_max", b(0x3C, 0x00), 3.75)
        check("vag_eup.dcdc_current", b(0x01, 0x40), 20.0)
        check("aiways_u5.hv_current", b(0x1B, 0xBC), (0x1BBC - 7000) / 10.0)
        check("alfa_multiair.oil_temp", b(0x19, 0x64), 6500 * 0.02 - 40)
        check("alfa_multiair.boost", b(0x07, 0xD0), (2000 / 1000.0) * 100)
    }

    /** One field of a record: literal bytes at a literal position (counted from 0 after the echoed identifier) and the value they mean. */
    private class Field(val id: String, val at: Int, val expected: Double, vararg val bytes: Int)

    /**
     * Byte positions as the sources give them, written down here a second time. Must not be
     * derived from the parsed entry: a wrong position in a definition file has to fail.
     * Torque letters: A = 0 … Z = 25, AA = 26, AB = 27, AC = 28, AH = 33, AI = 34, AY = 50.
     */
    private val positions = listOf(
        Field("bmw_i3.hv_soc", 0, 75.0, 0x02, 0xEE),
        Field("bmw_i3.soc_limit_max", 2, 90.0, 0x03, 0x84),
        Field("bmw_i3.soc_limit_min", 4, 10.0, 0x00, 0x64),
        Field("bmw_i3.cell_min", 0, 3.6, 0x0E, 0x10),
        Field("bmw_i3.cell_max", 2, 3.7, 0x0E, 0x74),
        Field("bmw_i3.hv_temp_min", 0, -5.0, 0xFE, 0x0C),
        Field("bmw_i3.hv_temp_max", 2, 25.0, 0x09, 0xC4),
        Field("bmw_i3.hv_temp_avg", 4, 20.0, 0x07, 0xD0),
        Field("bmw_i3.aux_battery_temp", 0, 20.0, 0x00, 0xC8),
        Field("bmw_i3.aux_voltage", 2, 14.0, 0x7D, 0x00),
        Field("bmw_i3.aux_current", 4, 40.0, 0x07, 0xD0),
        Field("mini_cooper_se.hv_soh", 3, 95.0, 95),
        Field("mini_cooper_se.hv_temp_avg", 4, 20.0, 0x07, 0xD0),
        Field("ford_67_powerstroke.egt_11", 1, 410.0, 0x11, 0x94),
        Field("ford_67_powerstroke.egt_12", 3, 410.0, 0x11, 0x94),
        Field("ford_67_powerstroke.egt_13", 5, 410.0, 0x11, 0x94),
        Field("ford_67_powerstroke.egt_14", 7, 410.0, 0x11, 0x94),
        Field("honda_odyssey.atf", 26, 90.0, 130),
        Field("honda_odyssey.active_cylinders", 50, 3.0, 3),
        Field("hyundai_e001_turbo.oil_temp", 34, 90.0, 184),
        Field("hyundai_cn7_16mpi.oil_temp", 34, 90.0, 184),
        Field("hyundai_cn7_16mpi.coolant_temp", 25, 90.0, 184),
        Field("hyundai_cn7_16mpi.map", 16, 100.0, 0x00, 0x64),
        Field("hyundai_cn7_16mpi.rpm", 7, 2500.0, 0x10, 0x27),
        Field("hyundai_cn7_16mpi.knock_retard_1", 12, -3.0, 0xF1),
        Field("hyundai_cn7_16mpi.knock_retard_2", 13, -3.0, 0xF1),
        Field("hyundai_cn7_16mpi.knock_retard_3", 14, -3.0, 0xF1),
        Field("hyundai_cn7_16mpi.knock_retard_4", 15, -3.0, 0xF1),
        Field("kia_niro_ev.hv_soc", 4, 75.0, 150),
        Field("kia_niro_ev.hv_current", 10, -30.0, 0xFE, 0xD4),
        Field("kia_niro_ev.hv_voltage", 12, 360.0, 0x0E, 0x10),
        Field("kia_niro_ev.hv_temp_max", 14, 25.0, 25),
        Field("kia_niro_ev.hv_temp_min", 15, -5.0, 0xFB),
        Field("kia_niro_ev.cell_max", 23, 4.0, 200),
        Field("kia_niro_ev.cell_min", 25, 4.0, 200),
        Field("mazda_mx5_nd2.accelerator", 1, 50.0, 100),
        Field("mercedes_2130.atf", 11, 90.0, 140),
        Field("mitsubishi_cvt.primary_speed", 0, 1600.0, 50),
        Field("mitsubishi_cvt.secondary_speed", 1, 3200.0, 50),
        Field("mitsubishi_cvt.speed_ratio", 4, 0.5, 50),
        Field("mitsubishi_cvt.cvt_temp_count", 13, 160.0, 160),
        Field("mitsubishi_cvt.lockup_current", 0, 300.0, 0x01, 0x2C),
        Field("mitsubishi_cvt.coolant_temp", 1, 90.0, 130),
        Field("mitsubishi_abs.wheel_fl", 0, 50.0, 0x13, 0x88),
        Field("mitsubishi_abs.wheel_fr", 2, 50.0, 0x13, 0x88),
        Field("mitsubishi_abs.wheel_rl", 4, 50.0, 0x13, 0x88),
        Field("mitsubishi_abs.wheel_rr", 6, 50.0, 0x13, 0x88),
        Field("mitsubishi_imiev.hv_soc", 0, 75.0, 160),
        Field("mitsubishi_imiev.hv_capacity", 27, 45.0, 0x01, 0xC2),
        Field("mitsubishi_pajero_aisin.atf", 5, 90.0, 140),
        Field("nissan_leaf_gen1.hv_voltage", 192, 360.0, 0x8C, 0xA0),
        Field("nissan_leaf_gen1.cell_1_voltage", 0, 4.0, 0x0F, 0xA0),
        Field("nissan_leaf_gen1.pack_temp_1", 2, 25.0, 25),
        Field("nissan_leaf_gen1.pack_temp_2", 5, 25.0, 25),
        Field("nissan_leaf_gen1.pack_temp_4", 11, 25.0, 25),
        Field("toyota_lc200_57.atf_pan", 0, 90.0, 0x82, 0x00),
        Field("toyota_lc200_57.atf_converter", 2, 90.0, 0x82, 0x00),
        Field("toyota_tacoma_4cyl.atf_pan", 0, 90.0, 0x82, 0x00),
        Field("toyota_tacoma_4cyl.atf_converter", 2, 90.0, 0x82, 0x00),
        Field("toyota_lc200_diesel.atf_pan", 4, 90.0, 0x82, 0x00),
        Field("toyota_lc200_diesel.atf_outlet", 6, 90.0, 0x82, 0x00),
        Field("toyota_ft86_gen1.oil_temp", 28, 90.0, 130),
        Field("toyota_etnga.hv_voltage", 2, 360.0, 0x5A, 0x00),
        Field("toyota_etnga.hv_current", 4, -30.0, 0xFE, 0xD4),
        Field("toyota_prius_gen3.hv_temp_1", 2, 30.0, 0x50, 0x00),
        Field("toyota_prius_gen3.hv_temp_2", 4, 30.0, 0x50, 0x00),
        Field("toyota_prius_gen3.hv_temp_3", 6, 30.0, 0x50, 0x00),
        Field("toyota_prius_gen3.hv_current", 0, 10.0, 0x83, 0xE8),
        Field("toyota_prius_gen3.hv_soc", 28, 60.0, 153),
        Field("toyota_prius_gen4.converter_temp_upper", 0, 50.0, 90),
        Field("toyota_prius_gen4.converter_temp_lower", 1, 50.0, 90),
        // Electric cars, positions converted from the notation of the source (character index, column letter, frame and byte).
        Field("kia_niro_ev.battery_inlet_temp", 22, 25.0, 0x19),
        Field("kia_niro_ev.hv_soh", 25, 98.0, 0x03, 0xD4),
        Field("kia_niro_ev.soc_display", 31, 75.0, 0x96),
        Field("kia_niro_ev.coolant_temp", 4, 25.0, 0x19),
        Field("kia_niro_ev.inverter_temp", 14, 45.0, 0x2D),
        Field("kia_niro_ev.motor_temp", 15, 55.0, 0x37),
        Field("hyundai_egmp.hv_soc", 4, 75.0, 0x96),
        Field("hyundai_egmp.hv_current", 10, -30.0, 0xFE, 0xD4),
        Field("hyundai_egmp.hv_voltage", 12, 650.0, 0x19, 0x64),
        Field("hyundai_egmp.hv_temp_max", 14, 25.0, 0x19),
        Field("hyundai_egmp.hv_temp_min", 15, -5.0, 0xFB),
        Field("hyundai_egmp.battery_inlet_temp", 22, 25.0, 0x19),
        Field("hyundai_egmp.cell_max", 23, 3.7, 0xB9),
        Field("hyundai_egmp.cell_min", 25, 3.6, 0xB4),
        Field("hyundai_egmp.aux_voltage", 29, 14.0, 0x8C),
        Field("hyundai_egmp.motor_rpm_1", 53, 4660.0, 0x12, 0x34),
        Field("hyundai_egmp.motor_rpm_2", 55, -300.0, 0xFE, 0xD4),
        Field("hyundai_egmp.hv_soh", 25, 98.0, 0x03, 0xD4),
        Field("hyundai_egmp.soc_display", 31, 75.0, 0x96),
        Field("hyundai_egmp.coolant_temp", 4, 25.0, 0x19),
        Field("hyundai_egmp.cabin_temp", 5, 20.0, 0x78),
        Field("hyundai_egmp.outside_temp", 6, 10.0, 0x64),
        Field("hyundai_egmp.tyre_pressure_fl", 4, 248.21, 0xB4),
        Field("hyundai_egmp.tyre_temp_fl", 5, 25.0, 0x4B),
        Field("hyundai_egmp.tyre_pressure_fr", 9, 248.21, 0xB4),
        Field("hyundai_egmp.tyre_temp_fr", 10, 25.0, 0x4B),
        Field("hyundai_egmp.tyre_pressure_rl", 14, 248.21, 0xB4),
        Field("hyundai_egmp.tyre_temp_rl", 15, 25.0, 0x4B),
        Field("hyundai_egmp.tyre_pressure_rr", 19, 248.21, 0xB4),
        Field("hyundai_egmp.tyre_temp_rr", 20, 25.0, 0x4B),
        Field("hyundai_ioniq_28.hv_soc", 4, 75.0, 0x96),
        Field("hyundai_ioniq_28.hv_current", 10, -30.0, 0xFE, 0xD4),
        Field("hyundai_ioniq_28.hv_voltage", 12, 360.0, 0x0E, 0x10),
        Field("hyundai_ioniq_28.hv_temp_1", 16, 25.0, 0x19),
        Field("hyundai_ioniq_28.cell_max", 23, 3.7, 0xB9),
        Field("hyundai_ioniq_28.cell_min", 25, 3.6, 0xB4),
        Field("hyundai_ioniq_28.aux_voltage", 29, 14.0, 0x8C),
        Field("hyundai_ioniq_28.hv_soh", 25, 98.0, 0x03, 0xD4),
        Field("hyundai_ioniq_28.soc_display", 31, 75.0, 0x96),
        Field("hyundai_ioniq_28.tyre_pressure_fl", 4, 248.21, 0xB4),
        Field("hyundai_ioniq_28.tyre_temp_fl", 5, 25.0, 0x4B),
        Field("hyundai_ioniq_28.tyre_pressure_fr", 8, 248.21, 0xB4),
        Field("hyundai_ioniq_28.tyre_temp_fr", 9, 25.0, 0x4B),
        Field("hyundai_ioniq_28.tyre_pressure_rr", 12, 248.21, 0xB4),
        Field("hyundai_ioniq_28.tyre_temp_rr", 13, 25.0, 0x4B),
        Field("hyundai_ioniq_28.tyre_pressure_rl", 16, 248.21, 0xB4),
        Field("hyundai_ioniq_28.tyre_temp_rl", 17, 25.0, 0x4B),
        Field("kia_soul_ev.hv_current", 10, -30.0, 0xFE, 0xD4),
        Field("kia_soul_ev.hv_voltage", 12, 360.0, 0x0E, 0x10),
        Field("kia_soul_ev.hv_temp_1", 14, 25.0, 0x19),
        Field("kia_soul_ev.cell_max", 23, 3.7, 0xB9),
        Field("kia_soul_ev.cell_min", 25, 3.6, 0xB4),
        Field("kia_soul_ev.aux_voltage", 29, 14.0, 0x8C),
        Field("kia_soul_ev.motor_temp", 22, 50.0, 0x5A),
        Field("kia_soul_ev.inverter_temp", 23, 45.0, 0x55),
        Field("kia_soul_ev.ac_voltage", 6, 230.0, 0x08, 0xFC),
        Field("kia_soul_ev.charger_temp_1", 18, 30.0, 0x1E),
        Field("kia_soul_ev.tyre_pressure_fl", 4, 248.21, 0x90),
        Field("kia_soul_ev.tyre_temp_fl", 5, 25.0, 0x41),
        Field("kia_soul_ev.tyre_pressure_fr", 12, 248.21, 0x90),
        Field("kia_soul_ev.tyre_temp_fr", 13, 25.0, 0x41),
        Field("kia_soul_ev.tyre_pressure_rl", 20, 248.21, 0x90),
        Field("kia_soul_ev.tyre_temp_rl", 21, 25.0, 0x41),
        Field("kia_soul_ev.tyre_pressure_rr", 28, 248.21, 0x90),
        Field("kia_soul_ev.tyre_temp_rr", 29, 25.0, 0x41),
        Field("smart_eq_453.cell_min", 0, 3.5, 0x0E, 0x00),
        Field("smart_eq_453.cell_max", 2, 3.75, 0x0F, 0x00),
        Field("smart_eq_453.link_voltage", 4, 360.0, 0x5A, 0x00),
        Field("smart_eq_453.hv_voltage", 8, 360.0, 0x5A, 0x00),
        Field("smart_eq_453.hv_current", 10, -32.0, 0xFC, 0x00),
        Field("smart_eq_453.motor_rpm", 17, 2330.0, 0x12, 0x34),
        Field("smart_eq_453.hv_soc", 6, 75.0, 0x04, 0xB0),
        Field("smart_eq_453.soc_min", 2, 74.0, 0x04, 0xA0),
        Field("smart_eq_453.soc_max", 4, 76.0, 0x04, 0xC0),
        Field("smart_eq_453.hv_soh", 8, 95.0, 0xBE),
        Field("smart_eq_453.hv_temp_min", 0, -5.0, 0xFE, 0xC0),
        Field("smart_eq_453.hv_temp_max", 2, 25.0, 0x06, 0x40),
        Field("smart_eq_453.hv_temp_avg", 4, 20.0, 0x05, 0x00),
        Field("smart_ed_451.hv_voltage", 8, 360.0, 0x5A, 0x00),
        Field("smart_ed_451.hv_temp_max", 0, 25.0, 0x06, 0x40),
        Field("smart_ed_451.hv_temp_min", 2, -5.0, 0xFE, 0xC0),
        Field("smart_ed_451.hv_temp_avg", 4, 20.0, 0x05, 0x00),
        Field("smart_ed_451.hv_coolant_temp", 6, 15.0, 0x03, 0xC0),
        Field("maxus_t90ev.hv_temp_max", 0, 25.0, 0x00, 0xFA),
        Field("maxus_t90ev.hv_temp_min", 2, 20.0, 0x00, 0xC8),
        Field("maxus_t90ev.hv_temp_avg", 4, 22.0, 0x00, 0xDC),
        Field("honda_eny1.hv_soc", 50, 75.0, 0x4B),
        Field("honda_eny1.hv_voltage", 55, 360.0, 0x1C, 0x20),
        Field("honda_eny1.hv_current", 57, -3.0, 0xFE, 0xD4),
        Field("honda_eny1.hv_soh", 242, 100.0, 0xFF),
        Field("honda_eny1.vehicle_speed", 10, 96.56, 0x3C),
        Field("honda_eny1.outside_temp", 17, 20.0, 0x14),
    )

    @Test
    fun fieldsOfLongRecordsSitWhereTheSourcesPutThem() {
        for (f in positions) {
            val p = parameter(f.id)
            val length = maxOf(p.decoder.dataLength, f.at + f.bytes.size)
            // Every other byte differs from the wanted ones, so a neighbouring position gives another value.
            val record = ByteArray(length) { 0xEF.toByte() }
            f.bytes.forEachIndexed { i, v -> record[f.at + i] = v.toByte() }
            assertEquals(f.expected, assertNotNull(p.decoder.decode(record), f.id), 0.01, f.id)
            assertTrue(f.expected in p.plausible, f.id)
        }
    }

    @Test
    fun everyLongRecordFieldHasAnIndependentPosition() {
        val long = shipped.flatMap { it.parameters }.filter { it.decoder.dataLength > it.decoder.byteCount }.map { it.id.removePrefix("mfr.") }
        assertEquals(emptyList(), long - positions.map { it.id }.toSet(), "add the position from the source to the table above")
        assertEquals(positions.size, positions.map { it.id }.toSet().size)
    }

    // --- records that say which fields are real --------------------------------------------

    @Test
    fun sensorsThatAreNotFittedGiveNoValue() {
        val egt = (1..4).map { parameter("ford_67_powerstroke.egt_1$it").decoder }
        assertTrue(egt.all { it.decode(ByteArray(9)) == null }, "all zero record is not -40 °C")
        for (flags in 0..15) {
            val record = b(flags, 0x11, 0x94, 0x11, 0x94, 0x11, 0x94, 0x11, 0x94)
            egt.forEachIndexed { i, d ->
                val fitted = flags and (1 shl i) != 0
                assertEquals(fitted, d.isPresent(record))
                assertEquals(if (fitted) 410.0 else null, d.decode(record))
            }
        }
    }

    /** Identifiers 0xF4xx copy the standard PID xx. Those PIDs start with a byte that names the fitted sensors. */
    @Test
    fun copiesOfStandardPidsWithSensorFlagsUseThem() {
        // PIDs of SAE J1979 known to start with such a byte (from general descriptions, not from the standard's text).
        val flagged = (0x65..0x87).toSet() - setOf(0x7D, 0x7E, 0x80, 0x84)
        for (p in shipped.flatMap { it.parameters }.filter { it.record.service == ReadService.DATA_ID && it.record.identifier in 0xF400..0xF4FF }) {
            if (p.record.identifier and 0xFF in flagged) assertTrue(p.decoder.validByte == 0, "${p.id} ignores the sensor flags")
        }
    }

    @Test
    fun knownBogusReadingsAreOutsideTheRange() {
        val ft86 = parameter("toyota_ft86_gen1.oil_temp")
        for (raw in 0..1) assertFalse(ft86.decoder.decode(ByteArray(29).also { it[28] = raw.toByte() })!! in ft86.plausible, "raw $raw")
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
            ok.copy(validByte = 4), ok.copy(validByte = -2), ok.copy(validByte = 3, validBit = 8), ok.copy(validByte = 1),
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
        one("0:2", "0:2?2.0", "validity flag in byte 2")
        one("0:2", "0:2?99999999999.0", "validity flag")
        one("0:2", "0:2?1.0", "inside the field")
        one("0:2", "0:1?1.8", "validity bit 8")
        one("0:2", "0:1?1", "offset:count")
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
