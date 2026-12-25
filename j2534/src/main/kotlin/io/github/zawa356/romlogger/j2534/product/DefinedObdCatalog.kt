package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinition
import io.github.zawa356.romlogger.j2534.maker.ManufacturerParameter
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import java.security.MessageDigest

/** How the value of an item comes about. */
internal sealed interface Recipe {
    data class Pid(val pid: Int) : Recipe

    /** Manifold pressure minus barometric pressure, both read in the same call. */
    data object Boost : Recipe
    class Maker(val parameter: ManufacturerParameter) : Recipe

    /** Generic OBD-II has nothing of this meaning. */
    data object None : Recipe
}

internal fun vocabularyOf(items: List<ObdItem>): ParameterCatalog {
    val byId = items.associate { it.parameterId to ParameterDef(it.parameterId, it.name, it.unit, ChannelKind.ECU) }
    return object : ParameterCatalog {
        override fun find(parameterId: String): ParameterDef? = byId[parameterId]
    }
}

/**
 * The items of generic OBD-II and of one manufacturer set.
 *
 * Ids: the core only refuses ids its vocabulary does not know, the limit is 64 characters for an
 * item id in the core (`DefinitionItems`) and 120 on the Server; units 32, names 256. "°C" is
 * written "C" as everywhere in the core.
 */
internal class DefinedObdCatalog(val maker: ManufacturerDefinition?) : ObdCatalog {
    override val makerSetId: String? = maker?.id

    val recipes: Map<String, Recipe>

    override val slow: Set<String>
    override val items: List<ObdItem>

    init {
        val list = ArrayList<ObdItem>()
        val how = LinkedHashMap<String, Recipe>()
        fun add(item: ObdItem, recipe: Recipe) {
            check(how.put(item.parameterId, recipe) == null) { "duplicate item ${item.parameterId}" }
            list += item
        }
        for (d in StandardParameters.ECU_ALL) {
            val recipe = if (d == StandardParameters.BOOST) Recipe.Boost else STANDARD[d.parameterId]?.let { Recipe.Pid(it) } ?: Recipe.None
            add(ObdItem(d.parameterId, d.name, d.unit, DefinitionConfidence.STANDARD, recipe != Recipe.None), recipe)
        }
        for ((pid, def) in Obd2Pids.ALL.toSortedMap()) {
            if (pid in STANDARD.values) continue
            val (id, name) = EXTRA[pid] ?: ("pid_%02x".format(pid) to def.name)
            add(ObdItem("ecu.obd_$id", name, unit(def.unit), DefinitionConfidence.STANDARD, true), Recipe.Pid(pid))
        }
        for (p in maker?.parameters.orEmpty()) {
            val mark = when (p.definition.confidence) {
                DefinitionConfidence.PREDICTED -> UnverifiedMark.PREDICTED
                DefinitionConfidence.VEHICLE_VERIFIED -> ""
                else -> UnverifiedMark.UNVERIFIED
            }
            add(ObdItem("ecu.mfr_${maker!!.id}_${p.id.substringAfterLast('.')}", p.key.name + mark, unit(p.key.unit), p.definition.confidence, true), Recipe.Maker(p))
        }
        items = list
        recipes = how
        slow = how.filter { (_, r) -> r is Recipe.Pid && r.pid in SLOW_PIDS || r is Recipe.Maker && r.parameter.key.unit == "°C" }.keys.toSet()
    }

    override val vocabulary: ParameterCatalog = vocabularyOf(items)

    override val fingerprint: String = run {
        val text = items.joinToString("\n", "obd-catalog 1\n") { "${it.parameterId}|${it.name}|${it.unit}|${it.confidence}|${definition(recipes.getValue(it.parameterId))}" }
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Everything that decides the meaning of a value; the formula of a PID by what it yields. */
    private fun definition(r: Recipe): String = when (r) {
        Recipe.None -> "none"
        Recipe.Boost -> definition(Recipe.Pid(MAP)) + " - " + definition(Recipe.Pid(BARO))
        is Recipe.Pid -> Obd2Pids.ALL.getValue(r.pid).let { d ->
            "01 %02X %d ".format(r.pid, d.length) + PROBES.joinToString(",") { d.decode(it.copyOf(d.length)).toString() }
        }
        is Recipe.Maker -> r.parameter.let { p ->
            "%X>%X %02X %X ".format(p.record.ecu.requestId, p.record.ecu.responseId, p.record.service.sid, p.record.identifier) + "${p.decoder} ${p.plausible}"
        }
    }

    companion object {
        const val MAP = 0x0B
        const val BARO = 0x33

        /** Same meaning and unit as the core's item. Not mapped: IAM and knock correction, which J1979 does not have, and A/F, which it has as λ (another unit). */
        private val STANDARD = mapOf(
            StandardParameters.ENGINE_SPEED to 0x0C, StandardParameters.THROTTLE to 0x11, StandardParameters.COOLANT_TEMP to 0x05,
            StandardParameters.INTAKE_AIR_TEMP to 0x0F, StandardParameters.VEHICLE_SPEED to 0x0D, StandardParameters.IGNITION_TIMING to 0x0E,
            StandardParameters.MAF to 0x10, StandardParameters.BATTERY_VOLTAGE to 0x42,
        ).mapKeys { it.key.parameterId }

        /** Id suffix and name. Ids are stored with recordings: never change or reuse one. */
        private val EXTRA = mapOf(
            0x04 to ("engine_load" to "エンジン負荷（計算値）"),
            0x06 to ("short_fuel_trim_1" to "短期燃料補正 バンク1"),
            0x07 to ("long_fuel_trim_1" to "長期燃料補正 バンク1"),
            0x08 to ("short_fuel_trim_2" to "短期燃料補正 バンク2"),
            0x09 to ("long_fuel_trim_2" to "長期燃料補正 バンク2"),
            0x0A to ("fuel_pressure" to "燃圧（ゲージ圧）"),
            0x0B to ("manifold_pressure" to "吸気管圧力（絶対圧）"),
            0x1F to ("run_time" to "始動後の経過時間"),
            0x21 to ("distance_with_mil" to "警告灯点灯後の走行距離"),
            0x2F to ("fuel_level" to "燃料残量"),
            0x33 to ("barometric_pressure" to "大気圧"),
            0x43 to ("absolute_load" to "絶対負荷"),
            0x44 to ("commanded_lambda" to "目標空燃比（λ）"),
            0x45 to ("relative_throttle" to "スロットル開度（相対）"),
            0x46 to ("ambient_temp" to "外気温"),
            0x49 to ("accelerator_d" to "アクセル開度 D"),
            0x4A to ("accelerator_e" to "アクセル開度 E"),
            0x4C to ("commanded_throttle" to "スロットル開度（目標）"),
            0x5C to ("oil_temp" to "エンジン油温"),
            0x5E to ("fuel_rate" to "燃料消費率"),
            0x14 to ("o2_voltage_b1s1" to "O2センサー電圧 バンク1 前"),
            0x15 to ("o2_voltage_b1s2" to "O2センサー電圧 バンク1 後"),
            0x22 to ("rail_pressure_relative" to "燃料レール圧（吸気管圧との差）"),
            0x23 to ("rail_pressure" to "燃料レール圧（直噴・ディーゼル）"),
            0x24 to ("lambda_b1s1" to "実測空燃比（λ）バンク1 前"),
            0x25 to ("lambda_b1s2" to "実測空燃比（λ）バンク1 後"),
            0x2C to ("commanded_egr" to "EGR 開度（目標）"),
            0x2D to ("egr_error" to "EGR 誤差"),
            0x2E to ("evap_purge" to "エバポパージ（目標）"),
            0x34 to ("lambda_b1s1_current" to "実測空燃比（λ）バンク1 前（電流式）"),
            0x35 to ("lambda_b1s2_current" to "実測空燃比（λ）バンク1 後（電流式）"),
            0x3C to ("catalyst_temp_b1s1" to "触媒温度 バンク1 前"),
            0x3D to ("catalyst_temp_b2s1" to "触媒温度 バンク2 前"),
            0x3E to ("catalyst_temp_b1s2" to "触媒温度 バンク1 後"),
            0x3F to ("catalyst_temp_b2s2" to "触媒温度 バンク2 後"),
            0x47 to ("throttle_b" to "スロットル開度 B"),
            0x52 to ("ethanol" to "エタノール濃度"),
            0x59 to ("rail_pressure_absolute" to "燃料レール圧（絶対圧）"),
            0x5A to ("relative_accelerator" to "アクセル開度（相対）"),
            0x5B to ("hybrid_battery" to "駆動用バッテリー残量"),
            0x5D to ("injection_timing" to "燃料噴射時期"),
            0x61 to ("demanded_torque" to "要求トルク"),
            0x62 to ("actual_torque" to "実トルク"),
            0x63 to ("reference_torque" to "基準トルク"),
        )

        private val SLOW_PIDS = setOf(0x05, 0x0F, 0x1F, 0x21, 0x2F, BARO, 0x42, 0x46, 0x5C, 0x3C, 0x3D, 0x3E, 0x3F, 0x52, 0x5B, 0x63)
        private val PROBES = listOf(byteArrayOf(0, 0), byteArrayOf(0x12, 0x34), byteArrayOf(0x80.toByte(), 1), byteArrayOf(-1, -1))

        private fun unit(u: String) = if (u == "°C") "C" else u
    }
}
