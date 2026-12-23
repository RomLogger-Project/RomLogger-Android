package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Choosing any item of the definition. Invented items only. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1024dp-h600dp")
class ItemPickerTest {
    @get:Rule val compose = createComposeRule()

    private fun param(id: String, name: String, onThisEcu: Boolean?) =
        VehicleParamUi(id, name, "u", ecuSpecific = false, support = ParamSupportUi.CANDIDATE, onThisEcu = onThisEcu)
    private val params = listOf(param("ecu.P2", "Mass Airflow", true), param("ecu.E2", "Fine Learning Knock", true), param("ecu.E3", "Other Car", false))

    @Test fun showingMeasuresTooAndUntickingMeasureHidesIt() {
        val s = ItemSelection(emptyList(), emptyList()).show("a", true).measure("b", true)
        assertEquals(ItemSelection(listOf("a", "b"), listOf("a")), s)
        assertEquals(ItemSelection(listOf("a", "b"), emptyList()), s.show("a", false))
        assertEquals(ItemSelection(listOf("b"), emptyList()), s.measure("a", false))
        assertEquals(s, s.measure("a", true).show("a", true))
    }

    @Test fun limitsStopFurtherTicksWithoutDroppingAny() {
        val shown = (1..DisplayPresetValidator.MAX_WIDGETS).fold(ItemSelection(emptyList(), emptyList())) { s, i -> s.show("i$i", true) }
        assertFalse(shown.canShow("more"))
        assertEquals(shown, shown.show("more", true))
        val full = (1..ItemSelection.MAX_MEASURED).fold(ItemSelection(emptyList(), emptyList())) { s, i -> s.measure("i$i", true) }
        assertEquals(full, full.measure("more", true))
        assertFalse(full.canShow("more"))
        assertTrue(full.canShow("i1"))
    }

    @Test fun moreAddressesThanOneRequestHoldsAreToldBeforeRecording() {
        val items = List(11) { VehicleParamUi("ecu.x$it", "X$it", "", true, ParamSupportUi.CANDIDATE, null, addresses = 4) }
        assertFalse(needsSeveralRequests(items, items.take(10).map { it.parameterId }))
        assertTrue(needsSeveralRequests(items, items.map { it.parameterId }))
    }

    @Test fun searchFindsEveryWordInNameOrId() {
        fun ids(q: String, only: Boolean = false, selected: Collection<String>? = null) = filterItems(params, q, only, selected).map { it.parameterId }
        assertEquals(listOf("ecu.E2"), ids(" knock  FINE "))
        assertEquals(listOf("ecu.E3"), ids("e3"))
        assertEquals(listOf("ecu.P2", "ecu.E2"), ids("", only = true))
        assertEquals(listOf("ecu.E2"), ids("", selected = listOf("ecu.E2")))
        assertEquals("unsupported ones stay, last", listOf("b", "a"),
            filterItems(listOf(param("a", "x", false), param("b", "x", true)), "", false, null).map { it.parameterId })
        assertEquals("not known yet", 1, filterItems(listOf(param("ecu.P9", "x", null)), "", true, null).size)
    }

    @Test fun pickedItemsAreSaved() {
        var saved: Pair<List<String>, List<String>>? = null
        compose.setContent {
            RomLoggerTheme { ItemPickerDialog(params, listOf("ecu.P2", "ecu.gone"), emptyList(), { it.size * 10.0 }, {}, { m, s -> saved = m to s }) }
        }
        compose.onNodeWithText("Other Car (u)").assertExists()
        compose.onNodeWithText("この車で読める項目だけ").performClick()
        compose.onNodeWithText("Other Car (u)").assertDoesNotExist()
        compose.onNodeWithText("検索（例: boost）").performTextInput("knock")
        compose.onNodeWithContentDescription("計測 Mass Airflow").assertDoesNotExist()
        compose.onNodeWithContentDescription("表示 Fine Learning Knock").performClick()
        compose.onNodeWithText("見込み 毎秒 約20回", substring = true).assertExists()
        compose.onNodeWithText("この項目を使う").performClick()
        assertEquals(listOf("ecu.P2", "ecu.E2") to listOf("ecu.E2"), saved)
    }

    @Test fun nothingTickedCannotBeSaved() {
        compose.setContent { RomLoggerTheme { ItemPickerDialog(params, emptyList(), emptyList(), { null }, {}, { _, _ -> }) } }
        compose.onNodeWithText("この項目を使う").assertIsNotEnabled()
    }
}
