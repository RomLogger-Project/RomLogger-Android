package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.model.StandardParameters
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Result of validating/decoding a preset. Rejected presets are never shown. */
sealed class PresetValidation {
    data class Accepted(
        val preset: DisplayPreset,
        /** Parameter IDs not in [StandardParameters]; allowed, shown as 未取得 until received. */
        val unknownParameterIds: List<String>,
    ) : PresetValidation()

    data class Rejected(val reasons: List<String>) : PresetValidation()
}

object DisplayPresetValidator {
    const val SCHEMA_VERSION = 1
    const val MAX_WIDGETS = 12
    const val MAX_DECIMALS = 4
    const val MAX_STALE_AFTER_MS = 600_000L
    private val ID_PATTERN = Regex("[a-z0-9_.-]{1,64}")

    private val json = Json { ignoreUnknownKeys = false }

    /** Decodes JSON text and validates it. Malformed JSON is rejected with a reason. */
    fun decode(text: String): PresetValidation {
        val preset = try {
            json.decodeFromString(DisplayPreset.serializer(), text)
        } catch (e: SerializationException) {
            return PresetValidation.Rejected(listOf("JSONの形式が不正: ${e.message?.take(200)}"))
        } catch (e: IllegalArgumentException) {
            return PresetValidation.Rejected(listOf("JSONの形式が不正: ${e.message?.take(200)}"))
        }
        return validate(preset)
    }

    fun encode(preset: DisplayPreset): String = json.encodeToString(DisplayPreset.serializer(), preset)

    fun validate(preset: DisplayPreset): PresetValidation {
        val reasons = mutableListOf<String>()
        if (preset.schemaVersion != SCHEMA_VERSION) {
            reasons += "schemaVersion ${preset.schemaVersion} は未対応（対応: $SCHEMA_VERSION）"
        }
        if (!ID_PATTERN.matches(preset.presetId)) reasons += "presetId が不正: '${preset.presetId}'"
        if (preset.version < 1) reasons += "version は1以上: ${preset.version}"
        if (preset.name.isBlank()) reasons += "name が空"
        if (preset.widgets.isEmpty()) reasons += "widgets が空"
        if (preset.widgets.size > MAX_WIDGETS) {
            reasons += "widgets が多すぎる: ${preset.widgets.size}（上限 $MAX_WIDGETS）"
        }
        val seen = HashSet<String>()
        preset.widgets.forEachIndexed { i, w ->
            val at = "widgets[$i](${w.parameterId})"
            if (w.parameterId.isBlank()) reasons += "$at: parameterId が空"
            if (!seen.add(w.parameterId)) reasons += "$at: parameterId が重複"
            if (w.label.isBlank()) reasons += "$at: label が空"
            if (w.widgetStyle == null) reasons += "$at: 未知の style '${w.style}'"
            if (!w.min.isFinite() || !w.max.isFinite()) {
                reasons += "$at: min/max が有限値でない"
            } else if (w.min >= w.max) {
                reasons += "$at: min(${w.min}) >= max(${w.max})"
            }
            w.warnLow?.let { if (!it.isFinite()) reasons += "$at: warnLow が有限値でない" }
            w.warnHigh?.let { if (!it.isFinite()) reasons += "$at: warnHigh が有限値でない" }
            val lo = w.warnLow
            val hi = w.warnHigh
            if (lo != null && hi != null && lo >= hi) reasons += "$at: warnLow >= warnHigh"
            if (w.decimals !in 0..MAX_DECIMALS) reasons += "$at: decimals は0..$MAX_DECIMALS: ${w.decimals}"
            if (w.staleAfterMs !in 1..MAX_STALE_AFTER_MS) {
                reasons += "$at: staleAfterMs は1..$MAX_STALE_AFTER_MS: ${w.staleAfterMs}"
            }
            if (!w.scale.isFinite() || w.scale == 0.0) reasons += "$at: scale が不正: ${w.scale}"
        }
        if (reasons.isNotEmpty()) return PresetValidation.Rejected(reasons)
        val unknown = preset.widgets.map { it.parameterId }.filter { StandardParameters.byId(it) == null }
        return PresetValidation.Accepted(preset, unknown)
    }
}
