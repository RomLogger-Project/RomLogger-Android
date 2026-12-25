package io.github.zawa356.romlogger.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.inspector.WindowInspector
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.acquisition.ValuePeak
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.vehicle.DefinitionUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The screens of a phone in a holder with invented values; the pictures go to build/meter-pictures (CI artifact). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class PhonePictures(private val prefix: String) {
    @get:Rule val compose = createComposeRule()
    private val now = 1_700_000_000_000L

    private lateinit var view: View

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        view = LocalView.current
        RomLoggerTheme { content() }
    }

    private fun save(name: String, view: View = this.view) {
        compose.waitForIdle()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File("build/meter-pictures/$prefix-$name.png").also { it.parentFile!!.mkdirs() }
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun meter(name: String, count: Int, vehicleName: String? = null) {
        val all = (BuiltInDisplayPresets.resolve("monitor").widgets + BuiltInDisplayPresets.resolve("engine").widgets).distinctBy { it.parameterId }.take(count)
        val values = mapOf("ecu.boost" to 64.0, "ecu.afr" to 12.1, "ecu.knock_correction" to -2.81, "ecu.iam" to 0.8125, "ecu.ignition_timing" to 24.5,
            "ecu.intake_air_temp" to 31.0, "ecu.engine_speed" to 4_250.0, "ecu.coolant_temp" to 88.0, "ecu.throttle" to 37.0, "ecu.maf" to 82.4)
        val state = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(
                loggerState = LoggerState.LOGGING, runId = "00000000-0000-4000-8000-000000000000", recentHz = 5.0,
                latest = values.mapValues { (id, v) -> LatestValue(ParamValue(id, v), ChannelKind.ECU, Provenance.MEASURED, now - 100) },
                peaks = values.mapValues { (_, v) -> ValuePeak(v - 8, v + 5) },
                sources = ChannelKind.entries.associateWith { SourceState(SourceStatus.RUNNING) }, lastObservedAtMs = now - 100,
            ),
            SpoolStats(41, 1000, 0, null), SyncStatus(SyncPhase.IDLE, lastAckAtMs = now - 900),
            DisplayPreset(1, "selected", 1, "Monitor", all.map { SelectedItems.suited(it) }), null, emptyList(), now,
            profileName = "Vehicle Monitor", runStartedAtMs = now - 65_000, vehicle = VehicleUi(mode = VehicleSourceMode.ELM327_BLUETOOTH),
        )
        show { MeterScreen(state.copy(vehicleName = vehicleName), onOpenSettings = {}, display = DisplayMenu(listOf("monitor" to "Monitor"), "monitor", {}, {})) }
        save(name)
    }

    @Test fun twoItems() = meter("two", 2)
    @Test fun sixItems() = meter("six", 6)
    @Test fun severalVehicles() {
        meter("vehicle-name", 6, "レガシィ ツーリングワゴン")
        compose.onNodeWithText("レガシィ ツーリングワゴン").assertIsDisplayed()
    }
    @Test fun tenItems() = meter("ten", 10)

    /** A dialog is a window of its own, the newest one. */
    private fun saveDialog(name: String) = save(name, WindowInspector.getGlobalWindowViews().last())

    /** Everything a dialog offers stays on the screen of an upright phone. */
    @Test fun itemPicker() {
        show { ItemPickerDialog(PARAMS, listOf("ecu.x0"), listOf("ecu.x0"), { 5.0 }, {}, { _, _ -> }) }
        for (text in listOf("やめる", "この項目を使う", "選択中だけ", "この車で読める項目だけ")) compose.onNodeWithText(text).assertIsDisplayed()
        saveDialog("item-picker")
    }

    @Test fun itemArrange() {
        val iam = BuiltInDisplayPresets.resolve("monitor").widgets.first { it.parameterId == "ecu.iam" }
        show { ItemArrangeDialog(listOf("a", "b"), emptyMap(), { iam.copy(parameterId = it, label = "Fine Learning Knock Correction") }, { it }, {}, { _, _ -> }) }
        compose.onAllNodesWithText("↓").onFirst().assertIsDisplayed()
        saveDialog("item-arrange")
    }

    @Test fun settings() {
        val vehicle = VehicleUi(
            mode = VehicleSourceMode.ELM327_BLUETOOTH, adapterLine = "ELM327", linkLine = "停止中", safetyAcknowledged = true,
            definition = DefinitionUi("synthetic-demo.xml", "370", "0123456789ab", now, 621, 600, 2, synthetic = false),
            params = PARAMS,
        )
        show {
            SettingsScreen(AppSettings(activeDisplayPresetId = "monitor", activeMeasurementProfileId = "vehicle_monitor"), true,
                BuiltInDisplayPresets.all.map { it.presetId to it }, listOf("vehicle_basic", "vehicle_monitor", "engine"), LoggerState.STOPPED,
                onSaveSettings = {}, onSaveToken = {}, onBack = {}, vehicle = vehicle, runtime = RuntimeUi(remotePermissionAvailable = true),
                sync = SyncUi(SyncPhase.IDLE, 0, 0, null, null, null, 900),
                garage = GARAGE)
        }
        save("settings-items")
        compose.onNodeWithText(SettingsPage.VEHICLE.label).performClick()
        save("settings-vehicle")
    }

    protected companion object {
        val GARAGE = GarageUi(listOf(GarageVehicleUi("1", "レガシィ", registered = true, pendingRecords = 0), GarageVehicleUi("2", "友人の車", pendingRecords = 0),
            GarageVehicleUi("3", "合成車両 C", registered = true, pendingRecords = 1_204)), "1")
        val PARAMS = listOf("Engine Speed" to "rpm", "Fine Learning Knock Correction" to "degrees", "Manifold Relative Pressure (Corrected)" to "kPa")
            .mapIndexed { i, (n, u) -> VehicleParamUi("ecu.x$i", n, u, ecuSpecific = i > 0, support = ParamSupportUi.CANDIDATE, addresses = 2, onThisEcu = i < 2) }
    }
}

@Config(qualifiers = "w360dp-h720dp-port-xhdpi")
class PhonePortraitPictureTest : PhonePictures("phone-portrait")

@Config(qualifiers = "w740dp-h340dp-land-xhdpi")
class PhoneLandscapePictureTest : PhonePictures("phone-landscape")
