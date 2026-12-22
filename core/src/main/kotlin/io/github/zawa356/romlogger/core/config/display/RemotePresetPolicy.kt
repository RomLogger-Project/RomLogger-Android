package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import kotlin.math.abs

/**
 * Extra rules for a preset received from the Server, on top of [DisplayPresetValidator]
 * (RomRaiderServer display_delivery_v1.md §3): only the agreed unit conversions (another unit or
 * scale would show a wrong number), bounded numbers, short plain texts without links.
 */
object RemotePresetPolicy {
    const val MAX_NAME = 40
    const val MAX_LABEL = 24
    const val MAX_ABS = 1_000_000.0
    const val MIN_STALE_AFTER_MS = 500L

    /** Source unit -> (displayed unit, scale), besides the unchanged unit. */
    private val CONVERSIONS: Map<String, Pair<String, Double>> = mapOf(
        "C" to ("°C" to 1.0),
        "m/s^2" to ("m/s²" to 1.0),
        "multiplier" to ("" to 1.0),
        "m/s" to ("km/h" to 3.6),
    )

    /** The mounting direction of the device is not known, so an IMU axis has no vehicle direction. */
    private val VEHICLE_DIRECTION = Regex("[横縦前後左右][GgＧ]|前後|左右|横方向|縦方向")

    /** Empty when acceptable. [lookup] finds parameters outside the standard vocabulary. */
    fun problems(p: DisplayPreset, lookup: (String) -> ParameterDef? = { null }): List<String> {
        val out = ArrayList<String>()
        textProblem(p.name, MAX_NAME)?.let { out += "name: $it" }
        p.widgets.forEachIndexed { i, w ->
            val at = "widgets[$i]"
            if (!ID_PATTERN.matches(w.parameterId)) out += "$at: parameterId が不正"
            textProblem(w.label, MAX_LABEL)?.let { out += "$at: label: $it" }
            textProblem(w.unit, MAX_LABEL)?.let { out += "$at: unit: $it" }
            if (listOfNotNull(w.min, w.max, w.warnLow, w.warnHigh).any { abs(it) > MAX_ABS }) out += "$at: 数値が大きすぎる"
            if (w.staleAfterMs < MIN_STALE_AFTER_MS) out += "$at: staleAfterMs が短すぎる"
            val def = StandardParameters.byId(w.parameterId) ?: lookup(w.parameterId)
            val ok = when {
                // Not known here: nothing is measured under this ID, so it stays 未取得. Never rescaled.
                def == null -> w.scale == 1.0
                w.unit == def.unit -> w.scale == 1.0
                else -> CONVERSIONS[def.unit]?.let { (unit, scale) -> w.unit == unit && abs(w.scale - scale) < 1e-9 } ?: false
            }
            if (!ok) out += "$at: 単位と scale の組み合わせが不正"
            if ((def?.channel == ChannelKind.IMU || w.parameterId.startsWith("imu.")) && VEHICLE_DIRECTION.containsMatchIn(w.label)) {
                out += "$at: label に車両の向きは使えない"
            }
        }
        return out
    }

    private val ID_PATTERN = Regex("[A-Za-z0-9_.:-]{1,128}")

    private fun textProblem(s: String, max: Int): String? = when {
        s.length > max -> "長すぎる（上限 $max）"
        s.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } -> "制御文字は使えない"
        s.any { it == '<' || it == '>' } || s.contains("://") || s.contains("www.", ignoreCase = true) -> "URL・タグは使えない"
        else -> null
    }
}
