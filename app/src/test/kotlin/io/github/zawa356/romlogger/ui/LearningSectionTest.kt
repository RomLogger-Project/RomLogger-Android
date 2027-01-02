package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.vehicle.addon.LearningMissing
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h1600dp-land-mdpi")
class LearningSectionTest {
    @get:Rule val compose = createComposeRule()
    private val ui = mutableStateOf(VehicleUi(learning = LEARNING))
    private val logging = mutableStateOf(false)
    private val saved = mutableListOf<String>()

    private fun show() = compose.setContent {
        Column { LearningSection(ui.value, logging.value, VehicleCallbacks(onSaveLearningCsv = { id, _ -> saved += id })) }
    }

    @Test fun theNewestIsShownAndAnotherCanBeChosenAndSaved() {
        show()
        compose.onNodeWithText("-1.41").assertExists()
        compose.onNodeWithText("番地は未確認です。値が正しくない可能性があります").assertExists()
        compose.onNodeWithText("▶ 履歴（2件）").performClick()
        compose.onNodeWithText("ノック学習の最小: -0.70").performClick()
        compose.onNodeWithText("-0.70").assertExists()
        compose.onNodeWithText("CSV に保存").performClick()
        assertEquals(listOf("a"), saved)
    }

    @Test fun nothingIsReadWhileRecording() {
        show()
        compose.onNodeWithText("学習値を読む").assertIsEnabled()
        logging.value = true
        compose.onNodeWithText("学習値を読む").assertIsNotEnabled()
    }

    @Test fun aMissingTableSaysWhyInsteadOfZeros() {
        val r = LEARNING.readings.first()
        ui.value = VehicleUi(learning = LEARNING.copy(readings = listOf(r.copy(values = r.values.copy(knock = null, knockMissing = LearningMissing.ROM_MISMATCH)))))
        show()
        compose.onNodeWithText("登録された ROM ID が、つないだ ECU と違います。Web の登録を確かめてください").assertExists()
        compose.onNodeWithText("rpm＼負荷").assertDoesNotExist()
    }

    @Test fun onlyAVehicleWithTheAddonHasThePage() {
        ui.value = VehicleUi()
        compose.setContent {
            SettingsScreen(AppSettings(), false, emptyList(), emptyList(), LoggerState.STOPPED, onSaveSettings = {}, onSaveToken = {}, onBack = {}, vehicle = ui.value)
        }
        compose.onNodeWithText("学習値").assertDoesNotExist()
        ui.value = VehicleUi(learning = LEARNING)
        compose.onNodeWithText("学習値").assertExists()
    }
}
