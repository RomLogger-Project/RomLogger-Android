package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GarageSectionTest {
    @get:Rule val compose = createComposeRule()
    private val calls = ArrayList<String>()
    private val two = GarageUi(listOf(GarageVehicleUi("1", "合成車両A", registered = true), GarageVehicleUi("2", "合成車両B", registered = true, pendingRecords = 12)), "1")

    private fun show(ui: GarageUi, enabled: Boolean = true) = compose.setContent {
        RomLoggerTheme { GarageSection(ui, enabled, GarageCallbacks({ calls += "select $it" }, { calls += "add $it" }, { calls += "remove $it" })) }
    }

    @Test fun aTapUsesAnotherVehicle() {
        show(two)
        compose.onNodeWithText("合成車両A").performClick()
        assertTrue("already in use", calls.isEmpty())
        compose.onNodeWithText("登録済み・未送信 12件").assertExists()
        compose.onNodeWithText("合成車両B").performClick()
        assertEquals(listOf("select 2"), calls)
    }

    @Test fun removingNamesTheUnsentRecordsAndNeedsAConfirmation() {
        show(two)
        compose.onNodeWithText("削除").performClick() // only the one not in use has it
        compose.onNodeWithText("未送信の記録12件は、Serverへ送られなくなります。").assertExists()
        assertTrue(calls.isEmpty())
        compose.onNodeWithText("削除する").performClick()
        assertEquals(listOf("remove 2"), calls)
    }

    @Test fun addingNeedsAName() {
        show(two)
        compose.onNodeWithText("車両を追加").performClick()
        compose.onNodeWithText("追加して切り替える").assertIsNotEnabled()
        compose.onNodeWithText("車両の名前").performTextInput("合成車両C")
        compose.onNodeWithText("追加して切り替える").performClick()
        assertEquals(listOf("add 合成車両C"), calls)
    }

    @Test fun nothingChangesDuringARecording() {
        show(two, enabled = false)
        compose.onNodeWithText("合成車両B").performClick()
        compose.onAllNodesWithText("車両を追加").onFirst().assertIsNotEnabled()
        assertTrue(calls.isEmpty())
    }

    @Test fun theNameIsShownOnTheMeterOnlyWithSeveralVehicles() {
        assertEquals("合成車両A", two.nameToShow)
        assertNull(two.copy(vehicles = two.vehicles.take(1)).nameToShow)
    }
}
