package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.config.SelectedItems

/** Unit of all pressures on the meter. */
enum class PressureUnit(val text: String, internal val kPa: Double, internal val decimals: Int) {
    KPA("kPa", 1.0, 0),
    BAR("bar", 100.0, 2),
    KGF_CM2("kgf/cm²", 98.0665, 2),
    PSI("psi", 6.894757293168, 1);

    companion object {
        fun parse(name: String?): PressureUnit = entries.firstOrNull { it.name == name } ?: KPA
    }
}

/** Pressures on the meter in the unit the user chose. Only for showing; what is recorded and sent keeps its unit. */
object DisplayUnits {
    fun of(w: DisplayWidget, pressure: PressureUnit): DisplayWidget {
        val source = PRESSURES[w.unit.trim().lowercase()]
        return if (source == null || source == pressure) w else w.converted(source.kPa / pressure.kPa, pressure.text, pressure.decimals)
    }

    private fun DisplayWidget.converted(factor: Double, unit: String, decimals: Int): DisplayWidget {
        val scaled = SelectedItems.hasScale(this)
        return copy(unit = unit, decimals = decimals, scale = scale * factor, warnLow = warnLow?.times(factor), warnHigh = warnHigh?.times(factor),
            min = if (scaled) min * factor else min, max = if (scaled) max * factor else max)
    }

    private val PRESSURES = mapOf("kpa" to PressureUnit.KPA, "bar" to PressureUnit.BAR, "psi" to PressureUnit.PSI,
        "kgf/cm²" to PressureUnit.KGF_CM2, "kgf/cm2" to PressureUnit.KGF_CM2, "kg/cm2" to PressureUnit.KGF_CM2)
}
