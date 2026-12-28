package io.github.zawa356.romlogger.ui

import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionState
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionStatus
import io.github.zawa356.romlogger.vehicle.DefinitionUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleFeature
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Test double of the S6 vehicle feature: records calls, never touches USB or files. */
private class FakeVehicleFeature(initial: VehicleUi) : VehicleFeature {
    val state = MutableStateFlow(initial)
    override val ui: StateFlow<VehicleUi> = state
    val calls = mutableListOf<String>()
    override fun catalog(): ParameterCatalog? = null
    override fun definitionFingerprint(): String? = null
    override fun ecuBindings(ecuIds: List<String>, targetHz: Double, remoteSwitch: Boolean): List<SourceBinding> = emptyList()
    override fun importDefinition(uri: Uri) { calls += "import" }
    override fun fetchServerDefinition() { calls += "fetch" }
    override fun loadSyntheticDefinition() { calls += "synthetic" }
    override fun checkAdapter() { calls += "adapter" }
    override fun setSafetyAcknowledged(acknowledged: Boolean) { calls += "ack:$acknowledged" }
    override fun setSourceMode(mode: VehicleSourceMode) { calls += "mode:$mode" }
    override fun setFastReads(enabled: Boolean) { calls += "fast:$enabled" }
    override fun setDebugMode(enabled: Boolean) { calls += "debug:$enabled" }
    override fun onUsbDetached() {}
    override fun onRunEnded() {}

    fun callbacks(onPick: () -> Unit) = VehicleCallbacks(
        onPickDefinition = onPick,
        onFetchServerDefinition = ::fetchServerDefinition,
        onLoadSyntheticDefinition = ::loadSyntheticDefinition,
        onCheckAdapter = ::checkAdapter,
        onAcknowledgeSafety = { setSafetyAcknowledged(true) },
        onSetSourceMode = ::setSourceMode,
        onSetDebugMode = ::setDebugMode,
        onSetFastReads = ::setFastReads,
    )
}

/** S6 product UI on Robolectric. Synthetic values only (no real vehicle data). */
@RunWith(RobolectricTestRunner::class)
class ProductUiComposeTest {
    @get:Rule val compose = createComposeRule()
    private val now = 1_700_000_000_000L

    private val syntheticVehicle = VehicleUi(
        mode = VehicleSourceMode.OPENPORT,
        debugMode = true,
        adapterLine = "アダプター未接続",
        definition = DefinitionUi("synthetic-demo.xml", "1", "0123456789ab", now - 60_000, 30, 12, 2, synthetic = true),
        safetyAcknowledged = false,
        params = listOf(
            VehicleParamUi("ecu.engine_speed", "Engine Speed", "rpm", ecuSpecific = false, support = ParamSupportUi.CANDIDATE),
            VehicleParamUi("ecu.iam", "IAM", "", ecuSpecific = true, support = ParamSupportUi.CONVERSION_UNSUPPORTED),
        ),
        linkLine = "停止中",
        startBlockers = listOf("安全確認が未完了"),
    )

    private fun meterState(
        logger: LoggerState = LoggerState.LOGGING,
        vehicle: VehicleUi? = null,
    ): MeterUiState {
        val snapshot = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = logger,
            runId = if (logger == LoggerState.LOGGING) "00000000-0000-4000-8000-000000000000" else null,
            latest = mapOf(
                "ecu.engine_speed" to LatestValue(ParamValue("ecu.engine_speed", 3250.0), ChannelKind.ECU, Provenance.SYNTHETIC, now - 100),
                "ecu.coolant_temp" to LatestValue(ParamValue("ecu.coolant_temp", 88.0), ChannelKind.ECU, Provenance.MEASURED, now - 60_000),
            ),
            sources = mapOf(
                ChannelKind.ECU to SourceState(SourceStatus.UNSUPPORTED),
                ChannelKind.GNSS to SourceState(SourceStatus.PERMISSION_DENIED),
                ChannelKind.IMU to SourceState(SourceStatus.RUNNING),
            ),
            recentHz = 9.8,
        )
        return MeterUiStateBuilder.build(
            snapshot, SpoolStats(12, 1000, 2, null), SyncStatus(SyncPhase.IDLE), BuiltInDisplayPresets.resolve("standard"),
            null, emptyList(), now,
            measurement = listOf(MeasurementChip("計測: 端末設定", false)),
            profileName = "Standard", runStartedAtMs = now - 65_000, vehicle = vehicle,
        )
    }

    private val saved = mutableListOf<AppSettings>()
    private fun open(page: SettingsPage) = compose.onNodeWithText(page.label).performScrollTo().performClick()

    private fun settings(vehicle: VehicleUi?, callbacks: VehicleCallbacks = VehicleCallbacks(), logger: LoggerState = LoggerState.STOPPED, stored: AppSettings = AppSettings()) =
        compose.setContent {
            RomLoggerTheme {
                SettingsScreen(stored, false, BuiltInDisplayPresets.all.map { it.presetId to it }, listOf("standard", "engine"), logger,
                    onSaveSettings = { saved += it }, onSaveToken = {}, onBack = {},
                    vehicle = vehicle, vehicleCallbacks = callbacks, sync = meterState().sync)
            }
        }

    @Test fun vehicleSectionsHiddenWithoutTheFeature() {
        settings(vehicle = null)
        compose.onNodeWithText(SettingsPage.VEHICLE.label).assertDoesNotExist()
        compose.onNodeWithText("定義XMLを選択").assertDoesNotExist()
        compose.onNodeWithText("実車で使う前の確認（初回のみ）").assertDoesNotExist()
        compose.onNodeWithText("アダプターを確認").assertDoesNotExist()
        // Normal settings still offer what exists in every build.
        compose.onNodeWithText("画面に出す項目").assertExists()
        compose.onNodeWithText("記録する項目").assertExists()
        compose.onNodeWithText("Server URL（手動）").assertDoesNotExist()
        open(SettingsPage.AUTOMATION)
        compose.onNodeWithText("USB接続で記録を自動開始").assertExists()
        open(SettingsPage.SERVER)
        compose.onNodeWithText("位置情報（GNSS）をServerへ送信").assertExists()
        compose.onNodeWithText("未送信: 12件").assertExists()
        compose.onNodeWithText("端末登録").assertExists()
        open(SettingsPage.ADVANCED)
        compose.onNodeWithText("Server URL（手動）").assertExists()
        compose.onNodeWithText("USB: 接続なし").assertExists()
    }

    @Test fun theItemsOfTheLastRemotePlanCanBeChosenAgain() {
        val plan = MeasurementProfile(profileId = "remote.a", version = 1, name = "Remote plan a", ecuParameters = listOf("ecu.P3", "ecu.E44"),
            ecuTargetHz = 0.0, gnssEnabled = true, gnssHz = 1.0, imuEnabled = true, imuHz = 20.0)
        settings(syntheticVehicle, stored = AppSettings(remoteProfile = plan, activeMeasurementProfileId = "engine"))
        open(SettingsPage.ITEMS)
        compose.onNodeWithText("2項目", substring = true).performScrollTo().performClick()
        assertEquals("remote.a", saved.single().activeMeasurementProfileId)
    }

    @Test fun meterHidesVehicleChipsWithoutTheFeature() {
        compose.setContent { RomLoggerTheme { MeterScreen(meterState(), onOpenSettings = {}) } }
        compose.onNodeWithText("ECU接続:", substring = true).assertDoesNotExist()
        compose.onNodeWithText("開始前に必要", substring = true).assertDoesNotExist()
    }

    @Test fun vehicleSectionWithFakeFeatureForwardsActions() {
        val fake = FakeVehicleFeature(syntheticVehicle)
        var picked = 0
        settings(fake.ui.value, fake.callbacks { picked++ })
        compose.onNodeWithText("実車で使う前の確認（初回のみ）").assertExists()
        compose.onNodeWithText("・停車中に記録を開始する").assertExists()
        compose.onNodeWithText("・他の診断機・ツールを同時に接続しない").assertExists()
        compose.onNodeWithText("上記を確認しました").performScrollTo().performClick()
        compose.onNodeWithText("定義: synthetic-demo.xml").assertExists()
        compose.onNodeWithText("合成").assertExists() // synthetic definition label
        compose.onNodeWithText(definitionSummary(syntheticVehicle.definition!!)).assertExists()
        compose.onNodeWithText("定義XMLを選択").performScrollTo().performClick()
        compose.onNodeWithText("合成デモ定義を読込（合成）").performScrollTo().performClick()
        compose.onNodeWithText("アダプターを確認").performScrollTo().performClick()
        compose.onNodeWithText("合成SSM（試験用・合成データ）").performScrollTo().performClick()
        compose.onNodeWithText("高速読み取り").assertExists()
        compose.onNodeWithText("・安全確認が未完了").assertExists()
        compose.onNodeWithText("▶ 項目の対応状況（読取可能 1/2）").performScrollTo().performClick()
        compose.onNodeWithText("未取得: 変換式に未対応").assertExists()
        compose.onNodeWithText("読取候補（実ECU未確認）").assertExists()
        compose.onNodeWithText("ECU固有").assertExists()
        compose.onNodeWithText("標準").assertExists()
        assertEquals(1, picked)
        assertEquals(listOf("ack:true", "synthetic", "adapter", "mode:SYNTHETIC_SSM"), fake.calls)
    }

    @Test fun syntheticChoicesAppearOnlyInDebugMode() {
        val fake = FakeVehicleFeature(VehicleUi())
        settings(fake.ui.value, fake.callbacks {})
        open(SettingsPage.VEHICLE)
        compose.onNodeWithText("定義XMLを選択").assertExists()
        compose.onNodeWithText("アダプターを確認").assertExists()
        compose.onNodeWithText("取得元").assertDoesNotExist()
        assertEquals(0, compose.onAllNodesWithText("合成", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("デモ", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText("デバッグモード").assertDoesNotExist() // only in the developer settings
        open(SettingsPage.ADVANCED)
        compose.onNodeWithText("デバッグモード").assertExists()
    }

    @Test fun serverDefinitionShowsItsStateAndCanBeFetched() {
        val fake = FakeVehicleFeature(VehicleUi(serverDefinition = ServerDefinitionStatus(ServerDefinitionState.REFUSED, "形式の理由")))
        settings(fake.ui.value, fake.callbacks {})
        compose.onNodeWithText("Serverの定義XMLは使えません: 形式の理由").assertExists()
        compose.onNodeWithText("Serverから取り込む").performScrollTo().performClick()
        assertEquals(listOf("fetch"), fake.calls)
    }

    @Test fun aFailedCheckSaysWhetherADefinitionIsStillInUse() {
        val s = ServerDefinitionStatus(ServerDefinitionState.RETRYING)
        assertEquals("Serverの定義XMLを確認できませんでした。今の定義を使い続け、あとで自動的に再試行します", serverDefinitionText(s, hasDefinition = true))
        assertEquals("Serverの定義XMLを取り込めませんでした。あとで自動的に再試行します", serverDefinitionText(s, hasDefinition = false))
    }

    @Test fun withoutPairingOnlyTheManualChoiceIsOffered() {
        settings(VehicleUi(serverDefinition = ServerDefinitionStatus(ServerDefinitionState.NOT_PAIRED)))
        compose.onNodeWithText("ペアリングすると、Serverに登録した定義XMLを自動で取り込みます").assertExists()
        compose.onNodeWithText("Serverから取り込む").assertDoesNotExist()
        compose.onNodeWithText("定義XMLを選択").assertExists()
    }

    @Test fun acknowledgedSafetyHidesTheCardAndLoggingLocksTheSource() {
        settings(syntheticVehicle.copy(safetyAcknowledged = true, definitionError = "XMLの構文エラー"), logger = LoggerState.LOGGING)
        compose.onNodeWithText("実車で使う前の確認（初回のみ）").assertDoesNotExist()
        open(SettingsPage.VEHICLE)
        compose.onNodeWithText("記録中は取得元を変更できません").assertExists()
        compose.onNodeWithText("前の定義を使い続けます", substring = true).assertExists()
    }

    @Config(qualifiers = "w1280dp-h720dp-land")
    @Test fun statusLineShowsOnlyStateTimeAndOneMessage() {
        compose.setContent {
            RomLoggerTheme { MeterScreen(meterState(vehicle = syntheticVehicle.copy(linkLine = "読取中", startBlockers = emptyList())), onOpenSettings = {}) }
        }
        compose.onNodeWithText("記録中").assertIsDisplayed()
        compose.onNodeWithText("01:05").assertIsDisplayed()
        compose.onNodeWithText("ECU 読取中 ›").assertIsDisplayed() // the ECU source of this state is not running
        for (detail in listOf("プロファイル: Standard", "9.8Hz", "未送信 12", "計測: 端末設定")) {
            compose.onNodeWithText(detail).assertDoesNotExist()
            assertTrue(detail, headerItems(meterState()).any { it.text == detail })
        }
        compose.onNodeWithText("記録停止").assertIsDisplayed()
        compose.onNodeWithText("設定").assertIsDisplayed()
    }

    @Config(qualifiers = "w1280dp-h720dp-land")
    @Test fun startBlockersShownNextToStartAndStartStillForwarded() {
        var started = 0
        compose.setContent {
            RomLoggerTheme {
                MeterScreen(meterState(LoggerState.STOPPED, syntheticVehicle.copy(message = "定義XMLを読み込んでください")),
                    onOpenSettings = {}, onStart = { started++ })
            }
        }
        compose.onNodeWithText("開始前に必要: 安全確認が未完了 ›").assertIsDisplayed()
        compose.onNodeWithText("01:05").assertDoesNotExist() // not logging
        compose.onNodeWithText("記録開始").performClick()
        assertEquals(1, started)
    }

    @Test fun meterDistinguishesMissingStaleAndSynthetic() {
        compose.setContent { RomLoggerTheme { MeterScreen(meterState(), onOpenSettings = {}) } }
        compose.onNodeWithText("合成").assertExists() // synthetic rpm
        compose.onNodeWithText("実測").assertDoesNotExist() // the normal case has no mark
        compose.onNodeWithText("古い", substring = true).assertExists() // coolant 60 s old
        // boost, IAM, knock...: no value from the unsupported ECU source -> reason shown, never 0
        assertTrue(compose.onAllNodesWithText("欠測: ECU非対応").fetchSemanticsNodes().isNotEmpty())
    }

    @Config(qualifiers = "w411dp-h891dp-port")
    @Test fun portraitMeterAndSettingsDoNotCrashAndKeepControlsVisible() {
        compose.setContent {
            RomLoggerTheme { MeterScreen(meterState(LoggerState.STOPPED, syntheticVehicle), onOpenSettings = {}) }
        }
        compose.onNodeWithText("記録開始").assertIsDisplayed()
        compose.onNodeWithText("設定").assertIsDisplayed()
        compose.onNodeWithText("合成データ").assertIsDisplayed()
    }

    @Config(qualifiers = "w411dp-h891dp-port")
    @Test fun portraitSettingsRenders() {
        settings(syntheticVehicle)
        compose.onNodeWithText("← メーター").assertIsDisplayed()
        compose.onNodeWithText(SettingsPage.VEHICLE.label).assertIsDisplayed()
    }

    @Config(qualifiers = "w960dp-h540dp-land")
    @Test fun smallLandscapeHeadUnitKeepsControlsVisible() {
        compose.setContent {
            RomLoggerTheme { MeterScreen(meterState(vehicle = syntheticVehicle.copy(startBlockers = emptyList())), onOpenSettings = {}) }
        }
        compose.onNodeWithText("記録停止").assertIsDisplayed()
        compose.onNodeWithText("設定").assertIsDisplayed()
    }

    @Test fun aChoiceIsSavedAtOnce() {
        settings(vehicle = null)
        compose.onNodeWithText("Monitor").performScrollTo().performClick()
        assertEquals("monitor", saved.single().activeDisplayPresetId)
        compose.onNodeWithText("engine").performScrollTo().performClick()
        assertEquals("engine", saved.last().activeMeasurementProfileId)
    }

    @Config(qualifiers = "w1280dp-h720dp-land")
    @Test fun theDisplayIsChangedOnTheMeter() {
        val calls = mutableListOf<String>()
        compose.setContent {
            RomLoggerTheme {
                MeterScreen(meterState(), onOpenSettings = {},
                    display = DisplayMenu(listOf("standard" to "Standard", "monitor" to "Monitor"), "standard", { calls += it }, { calls += "clear" }))
            }
        }
        compose.onNodeWithText("Standard").performClick()
        compose.onNodeWithText("Monitor").performClick()
        compose.onNodeWithText("Standard").performClick()
        compose.onNodeWithText("最大・最小をリセット").performClick()
        assertEquals(listOf("monitor", "clear"), calls)
    }

    @Test fun orderAndLookOfOwnItemsAreSaved() {
        var result: Pair<List<String>, Map<String, String>>? = null
        val plain = BuiltInDisplayPresets.resolve("monitor").widgets.first { it.parameterId == "ecu.iam" }
        compose.setContent {
            RomLoggerTheme {
                ItemArrangeDialog(listOf("a", "b"), emptyMap(), { plain.copy(parameterId = it, label = "項目$it") }, { it }, {}, { o, s -> result = o to s })
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("項目b").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("項目b を上へ").performClick()
        compose.onAllNodesWithText("丸メーター")[0].performClick()
        compose.onNodeWithText("保存").performClick()
        assertEquals(listOf("b", "a") to mapOf("b" to "ANALOG"), result)
    }
}
