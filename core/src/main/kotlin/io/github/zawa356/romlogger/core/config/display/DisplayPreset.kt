package io.github.zawa356.romlogger.core.config.display

import kotlinx.serialization.Serializable

/**
 * Declarative display preset (what the meter shows). Independent of the measurement
 * profile (what is acquired): a widget whose parameter is not acquired is shown as
 * "未取得", never as 0.
 *
 * JSON format (schemaVersion 1):
 * ```
 * {"schemaVersion":1,"presetId":"standard","version":1,"name":"Standard",
 *  "widgets":[{"parameterId":"ecu.engine_speed","label":"RPM","unit":"rpm",
 *              "style":"ANALOG","min":0,"max":8000,"warnHigh":7000,"decimals":0,
 *              "staleAfterMs":2000}]}
 * ```
 */
@Serializable
data class DisplayPreset(
    val schemaVersion: Int,
    val presetId: String,
    val version: Int,
    val name: String,
    val widgets: List<DisplayWidget>,
)

/**
 * One meter element. [style] is kept as text so that an unknown style in a JSON file is
 * reported by [DisplayPresetValidator] with a reason instead of failing the whole decode.
 * [scale] converts the source unit to the displayed [unit] (e.g. m/s -> km/h = 3.6);
 * min/max/warn limits are expressed in the displayed unit.
 */
@Serializable
data class DisplayWidget(
    val parameterId: String,
    val label: String,
    val unit: String,
    val style: String,
    val min: Double,
    val max: Double,
    val warnLow: Double? = null,
    val warnHigh: Double? = null,
    val decimals: Int = 0,
    val staleAfterMs: Long = 2000,
    val scale: Double = 1.0,
) {
    /** Parsed style, or null when unknown (such a preset is rejected by the validator). */
    val widgetStyle: WidgetStyle? get() = WidgetStyle.parse(style)
}

enum class WidgetStyle {
    ANALOG, DIGITAL, BAR;

    companion object {
        fun parse(text: String): WidgetStyle? = entries.firstOrNull { it.name == text }
    }
}
