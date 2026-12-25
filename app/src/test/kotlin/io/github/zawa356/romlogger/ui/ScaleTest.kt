package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScaleTest {
    @Test fun numbersAreRoundAndFinelyDivided() {
        val rpm = Scale.of(0.0, 8000.0, 8)
        assertEquals((0..8).map { it * 1000.0 }, rpm.numbers)
        assertEquals(81, rpm.marks.size)
        assertEquals(9, rpm.marks.count { it.second == 0 })
        assertEquals(listOf(-100.0, -50.0, 0.0, 50.0, 100.0, 150.0), Scale.of(-100.0, 150.0, 8).numbers)
        assertEquals("0.25", Scale.of(0.0, 1.0, 4).let { it.text(it.numbers[1]) })
    }

    @Test fun everyScaleOfTheBuiltInPresetsStaysInsideAndHasFewNumbers() {
        for (w in BuiltInDisplayPresets.all.flatMap { it.widgets }) for (most in listOf(4, 6, 8)) {
            val s = Scale.of(w.min, w.max, most)
            assertTrue("$w $s", s.numbers.size in 2..most + 1 && s.marks.all { it.first >= w.min - 1e-6 && it.first <= w.max + 1e-6 })
        }
    }

    @Test fun theLookFollowsTheItem() {
        val bars = BuiltInDisplayPresets.resolve("monitor").widgets.map(SelectedItems::suited).filter { it.style == "BAR" }.map { it.parameterId }
        assertEquals(listOf("ecu.knock_correction", "ecu.iam", "ecu.ignition_timing", "ecu.intake_air_temp"), bars)
    }

    @Test fun numbersOfThousandsAndBars() {
        val rpm = Scale.of(0.0, 8000.0, 8)
        assertEquals((0..8).map { "$it" }, rpm.numbers.map(rpm::text))
        val bar = Scale.of(-1.0, 1.5, 8)
        assertEquals("-1.0", bar.text(bar.numbers.first()))
        assertEquals("1.5", bar.text(bar.numbers.last()))
    }
}
