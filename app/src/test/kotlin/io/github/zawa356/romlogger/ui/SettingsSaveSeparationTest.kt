package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.enrollment.EnrollmentState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Normal save vs manual-connection save (review P2). Synthetic values only. */
@RunWith(RobolectricTestRunner::class)
class SettingsSaveSeparationTest {
    @get:Rule val compose = createComposeRule()
    private val base = AppSettings(serverBaseUrl = "https://logger.example.test",
        deviceId = "00000000-0000-4000-8000-000000000001", vehicleId = "00000000-0000-4000-8000-000000000002")

    private fun show(saved: MutableList<AppSettings>, enrollment: EnrollmentUi = EnrollmentUi()) = compose.setContent {
        RomLoggerTheme {
            SettingsScreen(base, true, BuiltInDisplayPresets.all, listOf("standard"), LoggerState.STOPPED,
                onSaveSettings = { saved += it }, onSaveToken = {}, onStart = {}, onStop = {}, onBack = {},
                enrollment = enrollment)
        }
    }

    @Test fun normalSaveIgnoresUnsavedManualConnectionEdits() {
        val saved = mutableListOf<AppSettings>()
        show(saved)
        compose.onNodeWithText("▶ 開発者向け詳細設定（手動接続）").performScrollTo().performClick()
        compose.onNodeWithText("Server URL（手動）").performScrollTo().performTextClearance()
        compose.onNodeWithText("Server URL（手動）").performTextInput("https://other.example.test")
        compose.onNodeWithText("▼ 開発者向け詳細設定（手動接続）").performScrollTo().performClick()
        compose.onNodeWithText("ACK済みデータ保持日数").performScrollTo().performTextClearance()
        compose.onNodeWithText("ACK済みデータ保持日数").performTextInput("3")
        compose.onNodeWithText("設定を保存").performScrollTo().performClick()
        assertEquals(1, saved.size)
        assertEquals("https://logger.example.test", saved[0].serverBaseUrl)
        assertEquals(base.deviceId, saved[0].deviceId)
        assertEquals(3, saved[0].ackedRetentionDays)
    }

    @Test fun manualSaveChangesOnlyTheConnection() {
        val saved = mutableListOf<AppSettings>()
        show(saved)
        compose.onNodeWithText("ACK済みデータ保持日数").performScrollTo().performTextClearance()
        compose.onNodeWithText("ACK済みデータ保持日数").performTextInput("3")
        compose.onNodeWithText("▶ 開発者向け詳細設定（手動接続）").performScrollTo().performClick()
        compose.onNodeWithText("Server URL（手動）").performScrollTo().performTextClearance()
        compose.onNodeWithText("Server URL（手動）").performTextInput("https://other.example.test")
        compose.onNodeWithText("手動接続設定を保存").performScrollTo().performClick()
        assertEquals(1, saved.size)
        assertEquals("https://other.example.test", saved[0].serverBaseUrl)
        assertEquals(base.ackedRetentionDays, saved[0].ackedRetentionDays)
    }

    @Test fun savesDisabledWhileEnrolling() {
        show(mutableListOf(), EnrollmentUi(state = EnrollmentState.InProgress))
        compose.onNodeWithText("設定を保存").performScrollTo().assertIsNotEnabled()
    }
}
