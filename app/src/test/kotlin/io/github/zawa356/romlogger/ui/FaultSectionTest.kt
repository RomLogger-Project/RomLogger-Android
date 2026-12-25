package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.core.vehicle.faults.FaultHistory
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.vehicle.FaultUi
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h800dp-land-mdpi")
class FaultSectionTest {
    @get:Rule val compose = createComposeRule()
    private val ui = mutableStateOf(VehicleUi(faults = FAULTS))
    private val logging = mutableStateOf(false)
    private val cleared = mutableListOf<Set<String>>()
    private val allowed = mutableListOf<Boolean>()

    private fun show() = compose.setContent {
        val c = VehicleCallbacks(onClearFaults = { cleared += it }, onSetRiskyAllowed = { allowed += it })
        Column { FaultSection(ui.value, logging.value, c); RiskySection(ui.value, c) }
    }

    @Test fun onlyALongPressInTheDialogClearsTheShownCodes() {
        show()
        compose.onNodeWithText("消去…").performClick()
        for (c in FAULTS.latest!!.read.readout.all) compose.onNodeWithText(c).assertExists()
        compose.onNodeWithText("消去する（長押し）").performClick()
        compose.onNodeWithText("実行するには長押ししてください").assertExists()
        assertEquals(emptyList<Set<String>>(), cleared)
        compose.onNodeWithText("消去する（長押し）").performTouchInput { longClick() }
        assertEquals(listOf(FAULTS.latest!!.read.readout.all), cleared)
        compose.onNodeWithText("消去する（長押し）").assertDoesNotExist()
    }

    @Test fun withoutThePermissionThereIsNoClearButton() {
        ui.value = VehicleUi(faults = FAULTS.copy(riskyAllowed = false))
        show()
        compose.onNodeWithText("消去…").assertDoesNotExist()
        compose.onNodeWithText("故障コードを読む").assertIsEnabled()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        assertEquals(emptyList<Boolean>(), allowed)
        compose.onNodeWithText("許可する").performClick()
        assertEquals(listOf(true), allowed)
    }

    @Test fun recordingLocksTheButtonsAndAFailureIsNotShownAsNoCodes() {
        logging.value = true
        show()
        compose.onNodeWithText("故障コードを読む").assertIsNotEnabled()
        compose.onNodeWithText("消去…").assertIsNotEnabled()
        logging.value = false
        ui.value = VehicleUi(faults = FaultUi(inDefinition = true, message = "読み取れませんでした。"))
        compose.onNodeWithText("読み取れませんでした。").assertExists()
        compose.onNodeWithText("なし").assertDoesNotExist()
    }

    @Test fun afterAClearItMustBeReadAgainFirst() {
        val read = FAULTS.latest!!.read
        val clear = read.copy(atMs = read.atMs + 1, kind = FaultEventKind.CLEAR_ACCEPTED)
        fun faults(vararg e: io.github.zawa356.romlogger.core.vehicle.faults.FaultEvent) = VehicleUi(faults = FAULTS.copy(latest = FaultHistory.latest(e.toList())))
        ui.value = faults(read, clear)
        show()
        compose.onNodeWithText("消去…").assertIsNotEnabled()
        compose.onNodeWithText("ECU が消去を受け付けました。イグニッションをOFFにしてからONに戻し、もう一度読んでください。").assertExists()
        ui.value = faults(read, clear, read.copy(atMs = read.atMs + 2, readout = FaultReadout(emptyList(), emptyList())))
        compose.onNodeWithText("消去後の読み取りで、コードはありませんでした。").assertExists()
    }
}
