package io.github.zawa356.romlogger.core.config

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.DisplayWidget
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.vehicle.product.GaugeHint

/** Measurement profile and display preset made of the items the user ticked in the settings. */
object SelectedItems {
    /** ID of both; neither is a built-in, and the Server's own display preset is called "custom". */
    const val ID = "selected"
    const val NAME = "選んだ項目"

    /** Read as fast as the K-Line allows, with GNSS and IMU like the built-in vehicle presets. Null when nothing is ticked. */
    fun profile(s: AppSettings): MeasurementProfile? = s.selectedEcuParameters.takeIf { it.isNotEmpty() }?.let {
        MeasurementProfile(profileId = ID, version = 1, name = NAME, ecuParameters = it, ecuTargetHz = AcquisitionRequest.FASTEST,
            gnssEnabled = true, gnssHz = s.gnssHz, imuEnabled = true, imuHz = s.imuHz)
    }

    /**
     * The items ticked for display (the first [DisplayPresetValidator.MAX_WIDGETS]). An item of a built-in
     * preset has the scale and limits it has there; any other one has the name and unit of the definition. The look is the [suited] one
     * unless the user chose another.
     * Null when nothing can be shown.
     */
    fun display(s: AppSettings, find: (String) -> ParameterDef?, gauge: (String) -> GaugeHint?): DisplayPreset? {
        val widgets = s.selectedDisplayParameters.mapNotNull { id ->
            widget(id, find, gauge)?.let { w -> w.copy(style = s.selectedDisplayStyles[id]?.takeIf { hasScale(w) } ?: w.style) }
        }
            .take(DisplayPresetValidator.MAX_WIDGETS)
        return if (widgets.isEmpty()) null
        else DisplayPreset(DisplayPresetValidator.SCHEMA_VERSION, ID, 1, NAME, widgets)
    }

    fun widget(id: String, find: (String) -> ParameterDef?, gauge: (String) -> GaugeHint?): DisplayWidget? =
        (known[id] ?: find(id)?.let { widget(it, gauge(id)) })?.let(::suited)

    /**
     * [w] with the look that suits its values, if it is a plain number with a scale: temperatures, percentages,
     * values around zero and the ignition advance multiplier are read faster from a bar. For the built-in
     * presets and the user's own items; a preset from the Server is shown as asked for.
     */
    fun suited(w: DisplayWidget): DisplayWidget {
        val bar = w.style == WidgetStyle.DIGITAL.name && hasScale(w) && (w.unit in BAR_UNITS || w.min < 0 && w.max > 0 || w.parameterId == "ecu.iam")
        val (min, max) = USUAL_RANGES[w.parameterId]?.takeIf { w.min == SENSOR_MIN && w.unit == "°C" } ?: (w.min to w.max)
        return w.copy(style = if (bar) WidgetStyle.BAR.name else w.style, min = min, max = max)
    }
    /** The scale of the built-in presets begins at the lowest value of the sensor, which leaves little room for the usual ones. */
    private const val SENSOR_MIN = -40.0
    private val USUAL_RANGES = mapOf("ecu.coolant_temp" to (20.0 to 120.0), "ecu.intake_air_temp" to (-10.0 to 80.0))
    private val BAR_UNITS = setOf("C", "°C", "F", "°F", "%")

    private val known: Map<String, DisplayWidget> by lazy {
        BuiltInDisplayPresets.all.asReversed().flatMap { it.widgets }.associateBy { it.parameterId }
    }

    private fun widget(p: ParameterDef, hint: GaugeHint?): DisplayWidget {
        val range = hint?.takeIf { it.min != null && it.max != null && it.min < it.max }
        return DisplayWidget(p.parameterId, UnverifiedMark.label(p.name.trimEnd('*', ' '), MAX_LABEL), p.unit, WidgetStyle.DIGITAL.name,
            range?.min ?: -NO_RANGE, range?.max ?: NO_RANGE, decimals = hint?.decimals ?: 2)
    }

    /** A round gauge or a bar needs the ends of a scale. */
    fun hasScale(w: DisplayWidget): Boolean = w.max < NO_RANGE

    /** The meter wraps a long name onto two lines and shrinks it; names of the definition are up to about 60 characters. */
    private const val MAX_LABEL = 48
    /** A number needs no scale; the preset format wants one. */
    private const val NO_RANGE = 1_000_000.0
}
