package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.config.display.WarningLevel
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeatRangeTest {
    private fun shown(label: String, unit: String, warnHigh: Double? = null) = WidgetDisplay("ecu.x", label, unit, WidgetStyle.BAR,
        Freshness.FRESH, "0", 0.0, 0f, WarningLevel.NONE, null, 0, -40.0, 130.0, null, warnHigh)

    @Test fun aFluidIsColdNormalHighOrHot() {
        val r = HeatRange.of(shown("Coolant Temperature", "°C", 105.0))!!
        assertEquals(listOf(HeatRange.COLD, HeatRange.NORMAL, HeatRange.HIGH, HeatRange.HOT), listOf(69.0, 70.0, 95.0, 105.0).map(r::colorAt))
        assertEquals(listOf(-40.0, 70.0, 95.0, 105.0), r.parts(-40.0, 130.0).map { it.first })
        assertEquals(130.0, r.parts(-40.0, 130.0).last().second, 0.0)
    }

    @Test fun airIsNeverTooCold() = assertEquals(HeatRange.NORMAL, HeatRange.of(shown("吸気温", "°C", 60.0))!!.colorAt(-20.0))

    @Test fun fahrenheit() = assertEquals(HeatRange.COLD, HeatRange.of(shown("Engine Oil Temperature", "°F"))!!.colorAt(150.0))

    @Test fun otherItemsHaveNone() = assertNull(HeatRange.of(shown("BOOST", "kPa")))
}
