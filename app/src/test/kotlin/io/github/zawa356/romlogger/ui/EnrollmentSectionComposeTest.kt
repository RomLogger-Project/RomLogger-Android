package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.zawa356.romlogger.core.enrollment.EnrollmentFailure
import io.github.zawa356.romlogger.core.enrollment.EnrollmentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Enrollment UI on Robolectric with synthetic values only. */
@RunWith(RobolectricTestRunner::class)
class EnrollmentSectionComposeTest {
    @get:Rule val compose = createComposeRule()

    private fun show(ui: EnrollmentUi, url: String? = null, logging: Boolean = false, onEnroll: (String, String) -> Unit = { _, _ -> }) {
        compose.setContent { RomLoggerTheme { EnrollmentSection(ui, url, logging, EnrollmentCallbacks(onEnroll)) } }
    }

    @Test fun firstEnrollmentNeedsOnlyUrlAndCode() {
        val calls = mutableListOf<Pair<String, String>>()
        show(EnrollmentUi()) { u, c -> calls += u to c }
        compose.onNodeWithText("未登録（ローカル記録のみ）").assertExists()
        compose.onNodeWithText("登録").assertIsNotEnabled()
        compose.onNodeWithText("Server URL (https://...)").performTextInput("https://logger.example.test")
        compose.onNodeWithText("ペアリングコード（8桁）").performTextInput("0123 4567")
        compose.onNodeWithText("登録").assertIsEnabled().performClick()
        assertEquals(listOf("https://logger.example.test" to "0123 4567"), calls)
    }

    @Test fun buttonDisabledWhileInProgressOrRecording() {
        show(EnrollmentUi(state = EnrollmentState.InProgress), url = "https://logger.example.test")
        compose.onNodeWithText("登録中…").assertExists()
        compose.onNodeWithText("登録").assertIsNotEnabled()
    }

    @Test fun recordingBlocksEnrollment() {
        show(EnrollmentUi(), url = "https://logger.example.test", logging = true)
        compose.onNodeWithText("ペアリングコード（8桁）").performTextInput("01234567")
        compose.onNodeWithText("登録").assertIsNotEnabled()
        compose.onNodeWithText("記録中は登録できません。記録を停止してから登録してください").assertExists()
    }

    @Test fun reEnrollmentAsksForConfirmationAndNamesPendingData() {
        val calls = mutableListOf<Pair<String, String>>()
        show(EnrollmentUi(vehicleDisplayName = "合成車両A", connectionConfigured = true, pendingRecords = 12),
            url = "https://logger.example.test") { u, c -> calls += u to c }
        compose.onNodeWithText("登録済み: 合成車両A").assertExists()
        compose.onNodeWithText("接続設定が未完了", substring = true).assertDoesNotExist()
        // S6: no re-entry while registered; the fields appear only on request.
        compose.onNodeWithText("ペアリングコード（8桁）").assertDoesNotExist()
        compose.onNodeWithText("別のServer・車両で登録し直す").performClick()
        compose.onNodeWithText("ペアリングコード（8桁）").performTextInput("76543210")
        compose.onNodeWithText("登録し直す").performClick()
        assertTrue(calls.isEmpty())
        compose.onNodeWithText(replaceWarning(EnrollmentUi(vehicleDisplayName = "合成車両A", pendingRecords = 12))).assertExists()
        compose.onNodeWithText("置き換えて登録").performClick()
        assertEquals(listOf("https://logger.example.test" to "76543210"), calls)
    }

    @Test fun failureMessageIsShown() {
        show(EnrollmentUi(state = EnrollmentState.Failed(EnrollmentFailure.CODE_REJECTED)))
        compose.onNodeWithText(io.github.zawa356.romlogger.core.enrollment.EnrollmentMessages.text(EnrollmentState.Failed(EnrollmentFailure.CODE_REJECTED))!!).assertExists()
    }

    @Test fun replaceWarningMentionsCount() {
        assertTrue(replaceWarning(EnrollmentUi(vehicleDisplayName = "合成車両A", pendingRecords = 3)).contains("未送信の記録3件"))
    }
}
