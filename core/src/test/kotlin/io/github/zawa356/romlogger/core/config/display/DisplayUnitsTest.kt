package io.github.zawa356.romlogger.core.config.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DisplayUnitsTest {
    private fun widget(unit: String, min: Double, max: Double, warnHigh: Double? = null) =
        DisplayWidget("ecu.x", "X", unit, "ANALOG", min, max, warnHigh = warnHigh)

    @Test fun pressureInTheChosenUnit() {
        val kPa = widget("kPa", -100.0, 150.0, 120.0)
        assertSame(kPa, DisplayUnits.of(kPa, PressureUnit.KPA))
        val bar = DisplayUnits.of(kPa, PressureUnit.BAR)
        assertEquals(listOf(-1.0, 1.5, 1.2), listOf(bar.min, bar.max, bar.warnHigh))
        assertEquals("0.64", GaugeValueFormatter.format(64.0 * bar.scale, bar.decimals))
        assertEquals(14.50377, 100.0 * DisplayUnits.of(kPa, PressureUnit.PSI).scale, 1e-4)
        assertEquals(1.0, 98.0665 * DisplayUnits.of(kPa, PressureUnit.KGF_CM2).scale, 1e-9)
        assertEquals(100.0, 14.50377 * DisplayUnits.of(widget("psi", 0.0, 30.0), PressureUnit.KPA).scale, 1e-3)
    }

    @Test fun otherUnitsStayAsTheyAre() {
        val w = widget("°C", 0.0, 120.0)
        assertSame(w, DisplayUnits.of(w, PressureUnit.BAR))
    }

    @Test fun itemsWithoutAScaleStayWithoutOne() {
        val w = DisplayUnits.of(widget("kPa", -1e9, 1e9), PressureUnit.BAR)
        assertEquals(-1e9, w.min, 0.0)
        assertEquals(1e9, w.max, 0.0)
        assertEquals(0.01, w.scale, 1e-12)
    }
}
