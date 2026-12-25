package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.diagnostics.ChannelSummary
import io.github.zawa356.romlogger.core.diagnostics.ConnectionDiagnostics
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.DiagStage
import io.github.zawa356.romlogger.core.diagnostics.DiagStageId
import io.github.zawa356.romlogger.core.diagnostics.DiagStatus
import io.github.zawa356.romlogger.core.diagnostics.DiagnosticsText
import io.github.zawa356.romlogger.core.diagnostics.EcuReach
import io.github.zawa356.romlogger.core.diagnostics.LastRun
import io.github.zawa356.romlogger.core.diagnostics.RunEnd
import io.github.zawa356.romlogger.core.diagnostics.RunSummary
import io.github.zawa356.romlogger.core.diagnostics.RunSyncCounts
import io.github.zawa356.romlogger.core.diagnostics.Tri
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S8 details screen on Robolectric (synthetic values only). */
@RunWith(RobolectricTestRunner::class)
class DiagnosticsUiComposeTest {
    @get:Rule val compose = createComposeRule()

    private fun connection(failed: DiagStageId? = null, issue: DiagIssue? = null): ConnectionDiagnostics {
        val stages = DiagStageId.entries.map { if (it == failed) DiagStage(it, DiagStatus.FAILED, issue) else DiagStage(it, DiagStatus.OK) }
        return ConnectionDiagnostics(stages, stages.firstOrNull { it.status == DiagStatus.FAILED }, synthetic = true)
    }

    private val lastRun = LastRun.Found(RunSummary(
        "11111111-run-id", RunEnd.STOPPED, 65_000,
        listOf(ChannelSummary(ChannelKind.ECU, 120, Provenance.SYNTHETIC, Tri.NO, Tri.NO)),
        Tri.NO, Tri.NO, 0, RunSyncCounts(120, 0, 0, 0), false, EcuReach.VALUES_STORED,
    ))
    private val stopped = DiagnosticsUi(connection(), recording = false, lastRun = lastRun, devicePending = 345, shareText = "RomLogger 診断メモ")

    @Config(qualifiers = "w1280dp-h720dp-land")
    @Test fun failedStageShowsReasonAndNextActionWithoutScrolling() {
        compose.setContent {
            RomLoggerTheme { DiagnosticsScreen(stopped.copy(connection = connection(DiagStageId.USB_DETECTED, DiagIssue.USB_NO_DEVICE)), {}, {}) }
        }
        compose.onNodeWithText("次の操作: ${DiagnosticsText.action(DiagIssue.USB_NO_DEVICE)}").assertIsDisplayed()
        compose.onNodeWithText("失敗").assertIsDisplayed()
        compose.onNodeWithText("同期").assertIsDisplayed()
        // This run and the whole device are separate lines.
        compose.onNodeWithText("この記録の同期").assertIsDisplayed()
        compose.onNodeWithText("未送信 120件", substring = true).assertIsDisplayed()
        compose.onNodeWithText("345件").assertIsDisplayed()
        compose.onNodeWithText("11111111", substring = true).assertDoesNotExist()
    }

    @Test fun nothingIsSharedBeforeThePreviewIsConfirmed() {
        val shared = mutableListOf<String>()
        compose.setContent { RomLoggerTheme { DiagnosticsScreen(stopped, {}, { shared += it }) } }
        compose.onNodeWithText("診断テキストを確認").performClick()
        compose.onNodeWithText("RomLogger 診断メモ").assertExists()
        compose.onNodeWithText("閉じる").performClick()
        assertEquals(emptyList<String>(), shared)
        compose.onNodeWithText("診断テキストを確認").performClick()
        compose.onNodeWithText("共有先を選ぶ").performClick()
        assertEquals(listOf("RomLogger 診断メモ"), shared)
    }

    @Config(qualifiers = "w411dp-h891dp-port")
    @Test fun whileRecordingNoOldResultAndNoSharing() {
        compose.setContent {
            RomLoggerTheme { DiagnosticsScreen(stopped.copy(recording = true, lastRun = null, shareText = null), {}, {}) }
        }
        compose.onNodeWithText("記録中です。停止すると、この記録の結果を表示します。").assertExists()
        compose.onNodeWithText("120件", substring = true).assertDoesNotExist()
        compose.onNodeWithText("診断テキストを確認").assertIsNotEnabled()
    }

    @Test fun oneTapFromTheMeterStartsNothing() {
        val calls = mutableListOf<String>()
        val meter = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(loggerState = LoggerState.STOPPED), null, null,
            BuiltInDisplayPresets.resolve("standard"), null, emptyList(), 0)
        compose.setContent {
            RomLoggerRoot(meter, AppSettings(), false, emptyList(),
                RomLoggerCallbacks({ calls += "settings" }, { calls += "token" }, { calls += "start" }, { calls += "stop" }),
                diagnostics = MutableStateFlow(stopped))
        }
        compose.onNodeWithContentDescription(OPEN_DIAGNOSTICS).performClick()
        compose.onNodeWithText("直近の記録の結果").assertExists()
        compose.onNodeWithText("診断テキストを確認").assertIsEnabled()
        compose.onNodeWithText("← メーター").performClick()
        compose.onNodeWithText("記録開始").assertExists()
        assertEquals(emptyList<String>(), calls)
    }

    /** The meter header has a fixed size, so everything it may cut is listed here. */
    @Test fun detailsListEveryCautionOfTheMeter() {
        val meter = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(dropCount = 12, writeFailure = "disk full"), null, null,
            BuiltInDisplayPresets.resolve("standard"), "USB接続", emptyList(), 0, cautions = listOf("注意1", "注意2", "注意3"))
        compose.setContent {
            RomLoggerRoot(meter, AppSettings(), false, emptyList(), RomLoggerCallbacks({}, {}, {}, {}), diagnostics = MutableStateFlow(stopped))
        }
        compose.onNodeWithContentDescription(OPEN_DIAGNOSTICS).performClick()
        for (text in listOf("保存失敗: disk full", "注意1", "注意2", "注意3", "欠落 12", "USB接続", "表示: Standard")) {
            compose.onNodeWithText(text).assertExists()
        }
    }
}
