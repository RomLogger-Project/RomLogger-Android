package io.github.zawa356.romlogger.ui

import androidx.compose.ui.graphics.Color
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay

/**
 * Ranges of a temperature in its shown unit: blue below [warm] (fluids that have to warm up), white in the
 * normal range, amber from [high], red from [hot] (the limit of the item).
 */
internal data class HeatRange(val warm: Double?, val high: Double?, val hot: Double?) {
    fun colorAt(v: Double): Color = when {
        hot != null && v >= hot -> HOT
        high != null && v >= high -> HIGH
        warm != null && v < warm -> COLD
        else -> NORMAL
    }

    /** From, to, colour: the whole scale without gaps. */
    fun parts(min: Double, max: Double): List<Triple<Double, Double, Color>> {
        val ends = (listOf(min) + listOfNotNull(warm, high, hot).filter { it > min && it < max } + max)
        return ends.zipWithNext().map { (a, b) -> Triple(a, b, colorAt(a)) }
    }

    companion object {
        val COLD = Color(0xFF3FA9FF)
        val NORMAL = Color(0xFFE4EAF0)
        val HIGH = Color(0xFFFFA62B)
        val HOT = Color(0xFFFF2D23)
        private const val WARM_C = 70.0
        private const val FLUID_HOT_C = 110.0
        private const val BEFORE_HOT_C = 10.0
        private val FLUID = Regex("coolant|(oil|fluid)[ _]temp", RegexOption.IGNORE_CASE)

        /** Null for an item that is not a temperature. */
        fun of(d: WidgetDisplay): HeatRange? {
            if (!isTemperature(d.unit)) return null
            val fahrenheit = d.unit.trim().endsWith("F")
            fun shown(c: Double) = if (fahrenheit) c * 1.8 + 32 else c
            val fluid = FLUID.containsMatchIn(d.parameterId) || FLUID.containsMatchIn(d.label)
            val hot = d.warnHigh ?: if (fluid) shown(FLUID_HOT_C) else null
            return HeatRange(if (fluid) shown(WARM_C) else null, hot?.minus(if (fahrenheit) BEFORE_HOT_C * 1.8 else BEFORE_HOT_C), hot)
        }
    }
}
