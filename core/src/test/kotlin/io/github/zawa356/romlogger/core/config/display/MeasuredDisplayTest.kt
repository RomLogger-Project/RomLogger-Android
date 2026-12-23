package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.model.StandardParameters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** rc.3 on the car: "First Check" measures two items, and four of the six places of "Standard" stayed empty. */
class MeasuredDisplayTest {
    private val standard = BuiltInDisplayPresets.resolve("standard")
    private fun shown(preset: DisplayPreset, measured: List<String>) =
        MeasuredDisplay.of(preset, measured) { id -> SelectedItems.widget(id, StandardParameters::byId) { null } }

    @Test fun measuredItemsTakeThePlacesOfItemsThatAreNotMeasured() {
        val p = shown(standard, listOf("ecu.coolant_temp", "ecu.throttle", "ecu.engine_speed", "ecu.maf"))
        assertEquals(listOf("ecu.engine_speed", "ecu.throttle", "ecu.coolant_temp", "ecu.maf"), p.widgets.map { it.parameterId })
        assertEquals("standard", p.presetId)
        assertEquals("スロットル", p.widgets[1].label)
    }

    @Test fun placesWithNothingToShowAreRemoved() =
        assertEquals(listOf("ecu.engine_speed", "ecu.coolant_temp"),
            shown(standard, listOf("ecu.engine_speed", "ecu.coolant_temp", "gnss.speed")).widgets.map { it.parameterId })

    @Test fun nothingChangesWhenEverythingIsMeasuredOrNothingOfTheEcuIs() {
        assertSame(standard, shown(standard, standard.widgets.map { it.parameterId } + "ecu.maf"))
        assertSame(standard, shown(standard, listOf("gnss.speed")))
        assertSame(standard, shown(standard, emptyList()))
    }

    @Test fun positionAndMotionItemsKeepTheirPlaces() {
        val driving = BuiltInDisplayPresets.resolve("driving")
        assertEquals(listOf("ecu.iam", "gnss.speed", "imu.accel_x", "imu.accel_y"), shown(driving, listOf("ecu.iam")).widgets.map { it.parameterId })
    }
}
