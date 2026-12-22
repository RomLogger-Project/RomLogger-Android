package io.github.zawa356.romlogger.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.service.NoteLevel
import io.github.zawa356.romlogger.service.RuntimeNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Compose UI on Robolectric with synthetic values only. */
@RunWith(RobolectricTestRunner::class)
class RuntimeUiComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun runtimeSectionShowsNotesAndForwardsActions() {
        var requested = 0
        var autoStart: Boolean? = null
        compose.setContent {
            RomLoggerTheme {
                RuntimeSection(
                    RuntimeUi(
                        permissionNotes = listOf(RuntimeNote("位置権限なし: GNSS未記録（ECU/IMUは継続）", NoteLevel.CAUTION)),
                        canRequestPermissions = true,
                        usbAutoStart = true,
                        usbStatus = "USB許可待ち",
                    ),
                    RuntimeCallbacks(onRequestPermissions = { requested++ }, onSetUsbAutoStart = { autoStart = it }),
                )
            }
        }
        compose.onNodeWithText("・位置権限なし: GNSS未記録（ECU/IMUは継続）").assertExists()
        compose.onNodeWithText("USB: USB許可待ち").assertExists()
        compose.onNodeWithText("権限を許可").assertIsEnabled().performClick()
        assertEquals(1, requested)
        compose.onNodeWithText("USB接続で記録を自動開始").assertExists()
    }

    @Test fun gnssUploadToggleExplainsMeaningAndForwardsChange() {
        var gnss: Boolean? = null
        compose.setContent {
            RomLoggerTheme {
                RuntimeSection(
                    RuntimeUi(gnssUpload = true, gnssUploadPending = true),
                    RuntimeCallbacks(onSetGnssUpload = { gnss = it }),
                )
            }
        }
        compose.onNodeWithText("位置情報（GNSS）をServerへ送信").assertExists()
        compose.onNodeWithText("OFFにしても、端末内の記録（位置情報を含む）は続きます", substring = true).assertExists()
        compose.onNodeWithText("あとでONに戻しても、それらは送信されません", substring = true).assertExists()
        compose.onNodeWithText("切替を反映中", substring = true).assertExists()
        // Second switch in the section (the first is USB auto-start).
        compose.onAllNodes(isToggleable())[1].assertIsOn().performClick()
        assertEquals(false, gnss)
    }

    /** Issue #31(1): a failed OFF save says that a restart resumes sending (not hidden). */
    @Test fun failedGnssOffSaveSaysRestartResumesSending() {
        compose.setContent {
            RomLoggerTheme { RuntimeSection(RuntimeUi(gnssUpload = false, gnssUploadFailed = true), RuntimeCallbacks()) }
        }
        compose.onNodeWithText("位置情報の送信OFFを保存できませんでした", substring = true).assertExists()
        compose.onNodeWithText("再起動すると位置情報の送信が再開します", substring = true).assertExists()
        compose.onAllNodes(isToggleable())[1].assertIsOff() // the switch shows the choice in effect now
    }

    @Test fun failedGnssOnSaveSaysRestartTurnsItOff() {
        compose.setContent {
            RomLoggerTheme { RuntimeSection(RuntimeUi(gnssUpload = true, gnssUploadFailed = true), RuntimeCallbacks()) }
        }
        compose.onNodeWithText("位置情報の送信ONを保存できませんでした", substring = true).assertExists()
        compose.onNodeWithText("再起動すると前回保存された設定", substring = true).assertExists()
    }

    @Test fun remotePermissionIsHiddenUnlessTheBuildOffersIt() {
        compose.setContent { RomLoggerTheme { RuntimeSection(RuntimeUi(), RuntimeCallbacks()) } }
        compose.onNodeWithText("遠隔からの計測・表示の変更を許可").assertDoesNotExist()
    }

    @Test fun remotePermissionSwitchForwardsTheChoice() {
        val set = mutableListOf<Boolean>()
        compose.setContent {
            RomLoggerTheme { RemotePermissionSection(RuntimeUi(remotePermissionAvailable = true), RuntimeCallbacks(onSetRemotePermission = { set += it })) }
        }
        compose.onNodeWithText("遠隔からの計測・表示の変更を許可").assertExists()
        compose.onNodeWithText("この記録で試験を開始").assertDoesNotExist()
        compose.onNode(androidx.compose.ui.test.isToggleable()).performClick()
        org.junit.Assert.assertEquals(listOf(true), set)
    }

    @Test fun heldDisplayOffersApplyOnlyWhenNotKnownToMove() {
        val calls = mutableListOf<String>()
        val ui = androidx.compose.runtime.mutableStateOf(RuntimeUi(remotePermissionAvailable = true, remotePermission = true,
            remoteDisplay = io.github.zawa356.romlogger.core.remote.display.RemoteDisplayStatus("合成の表示", "vehicle_moving")))
        compose.setContent {
            RomLoggerTheme {
                RemotePermissionSection(ui.value, RuntimeCallbacks(onApplyHeldDisplay = { calls += "apply" }, onDismissHeldDisplay = { calls += "dismiss" }))
            }
        }
        compose.onNodeWithText("保留中の表示変更: 合成の表示（走行中のため停車待ち）").assertExists()
        compose.onNodeWithText("停車中なので反映する").performClick() // disabled
        assertEquals(emptyList<String>(), calls)
        ui.value = ui.value.copy(remoteDisplay = ui.value.remoteDisplay.copy(heldReason = "stop_state_unknown"))
        compose.waitForIdle()
        compose.onNodeWithText("停車中なので反映する").performClick()
        compose.onNodeWithText("この変更を使わない").performClick()
        assertEquals(listOf("apply", "dismiss"), calls)
        ui.value = ui.value.copy(remoteDisplay = io.github.zawa356.romlogger.core.remote.display.RemoteDisplayStatus(lastProblem = "expired_while_held"))
        compose.waitForIdle()
        compose.onNodeWithText("前回の表示変更は反映していません（期限切れ）").assertExists()
        compose.onNodeWithText("停車中なので反映する").assertDoesNotExist()
    }

    @Test fun deviceSensorSwitchIsHiddenUnlessTheBuildAllowsIt() {
        compose.setContent { RomLoggerTheme { RuntimeSection(RuntimeUi(), RuntimeCallbacks()) } }
        compose.onNodeWithText("【debug】端末のGNSS/IMUを実測で記録").assertDoesNotExist()
        assertEquals(2, compose.onAllNodes(isToggleable()).fetchSemanticsNodes().size)
    }

    @Test fun deviceSensorSwitchExplainsEcuStaysUnsupportedAndForwardsChange() {
        var mode: Boolean? = null
        compose.setContent {
            RomLoggerTheme {
                RuntimeSection(
                    RuntimeUi(deviceSensorModeAvailable = true, deviceSensorMode = false),
                    RuntimeCallbacks(onSetDeviceSensorMode = { mode = it }),
                )
            }
        }
        compose.onNodeWithText("【debug】端末のGNSS/IMUを実測で記録").assertExists()
        compose.onNodeWithText("アダプターへは何も送信しません", substring = true).assertExists()
        compose.onNodeWithText("GNSSは未記録になります（値を補いません）", substring = true).assertExists()
        // Third switch in the section (USB auto-start, GNSS upload, device sensors).
        compose.onAllNodes(isToggleable())[2].assertIsOff().performClick()
        assertEquals(true, mode)
    }

    @Test fun requestButtonDisabledWhenNothingToAsk() {
        compose.setContent { RomLoggerTheme { RuntimeSection(RuntimeUi(), RuntimeCallbacks()) } }
        compose.onNodeWithText("権限: 問題なし").assertExists()
        compose.onNodeWithText("権限を許可").assertIsNotEnabled()
    }

    @Test fun meterShowsMissingSyntheticCautionAndUsbStatus() {
        val now = 1_700_000_000_000L
        val snapshot = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = LoggerState.LOGGING,
            latest = mapOf(
                "ecu.boost" to LatestValue(ParamValue("ecu.boost", 42.0), ChannelKind.ECU, Provenance.SYNTHETIC, now - 100),
            ),
        )
        val state = MeterUiStateBuilder.build(
            snapshot, null, SyncStatus(SyncPhase.IDLE, lastAckAtMs = now - 3_000),
            BuiltInDisplayPresets.resolve("standard"), "USB接続（通信未対応） / 自動開始", emptyList(), now,
            cautions = listOf("位置権限なし: GNSS未記録（ECU/IMUは継続）"),
        )
        compose.setContent { RomLoggerTheme { MeterScreen(state, onOpenSettings = {}) } }
        compose.onNodeWithText("SYNTHETIC / 合成データ").assertExists()
        compose.onNodeWithText("記録中").assertExists()
        compose.onNodeWithText("USB接続（通信未対応） / 自動開始").assertExists()
        compose.onNodeWithText("位置権限なし: GNSS未記録（ECU/IMUは継続）").assertExists()
        compose.onNodeWithText("最終ACK 3.0s前").assertExists()
        compose.onNodeWithText("42").assertExists() // boost value (synthetic)
        // Widgets without a value show 未取得, never 0.
        assertTrue(compose.onAllNodesWithText("未取得").fetchSemanticsNodes().size >= 5)
    }

    /**
     * S4-A2: the debug measured mode never looks like MOCK. ECU stays UNSUPPORTED (未取得),
     * GNSS without a fix is 接続中, measured values carry 実測, a stale one is marked 古い.
     */
    @Test fun measuredModeMeterShowsNoSyntheticBadgeAndMarksStaleAndMissing() {
        val now = 1_700_000_000_000L
        val snapshot = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = LoggerState.LOGGING,
            latest = mapOf(
                "imu.accel_x" to LatestValue(ParamValue("imu.accel_x", 0.5), ChannelKind.IMU, Provenance.MEASURED, now - 100),
                "gnss.speed" to LatestValue(ParamValue("gnss.speed", 10.0), ChannelKind.GNSS, Provenance.MEASURED, now - 10_000),
            ),
            sources = mapOf(
                ChannelKind.ECU to SourceState(SourceStatus.UNSUPPORTED, "real ECU not supported"),
                ChannelKind.GNSS to SourceState(SourceStatus.CONNECTING, "waiting for fix"),
                ChannelKind.IMU to SourceState(SourceStatus.RUNNING),
            ),
        )
        val state = MeterUiStateBuilder.build(
            snapshot, null, SyncStatus(SyncPhase.IDLE), BuiltInDisplayPresets.resolve("driving"), null, emptyList(), now,
        )
        assertFalse(state.anySynthetic)
        compose.setContent { RomLoggerTheme { MeterScreen(state, onOpenSettings = {}) } }
        compose.onNodeWithText("SYNTHETIC / 合成データ").assertDoesNotExist()
        compose.onNodeWithText("合成").assertDoesNotExist()
        compose.onNodeWithText("ECU:非対応").assertExists()
        compose.onNodeWithText("GNSS:接続中").assertExists()
        compose.onNodeWithText("IMU:取得中").assertExists()
        assertTrue(compose.onAllNodesWithText("実測").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("古い", substring = true).assertExists() // GNSS speed 10 s old (stale after 3 s)
        assertTrue(compose.onAllNodesWithText("未取得").fetchSemanticsNodes().isNotEmpty()) // ECU widgets, never 0
    }

    /** S13: the Server's stop of AI changes ends only with a confirmed action here, not with the permission. */
    @Test fun aiSuspensionIsEndedOnlyAfterConfirmation() {
        var resumed = 0
        compose.setContent {
            RomLoggerTheme {
                RemotePermissionSection(RuntimeUi(remotePermissionAvailable = true, aiChangesSuspended = true),
                    RuntimeCallbacks(onResumeAiChanges = { resumed++ }))
            }
        }
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText("遠隔変更の停止を解除").performClick()
        compose.onNodeWithText("やめる").performClick()
        assertEquals(0, resumed)
        compose.onNodeWithText("遠隔変更の停止を解除").performClick()
        compose.onNodeWithText("解除する").performClick()
        assertEquals(1, resumed)
        compose.onNodeWithText("解除する").assertDoesNotExist()
    }

    @Test fun aiSuspensionIsNotShownWhenNotSuspended() {
        compose.setContent { RomLoggerTheme { RemotePermissionSection(RuntimeUi(remotePermissionAvailable = true), RuntimeCallbacks()) } }
        compose.onNodeWithText("遠隔変更の停止を解除").assertDoesNotExist()
    }
}
