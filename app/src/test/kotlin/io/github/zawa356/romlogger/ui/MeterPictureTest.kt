package io.github.zawa356.romlogger.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.acquisition.ValuePeak
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayUnits
import io.github.zawa356.romlogger.core.config.display.DisplayWidget
import io.github.zawa356.romlogger.core.config.display.PressureUnit
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.core.i18n.Texts
import io.github.zawa356.romlogger.core.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.hypot

/** The meter of a head unit with invented values; the pictures go to build/meter-pictures (CI artifact). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp-land-mdpi")
class MeterPictureTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val japanese = LanguageRule("ja") // back to Japanese after the English test
    private val now = 1_700_000_000_000L
    private var pressure = PressureUnit.KPA
    private var provenance = Provenance.MEASURED

    private fun picture(name: String, preset: String, values: Map<String, Double>, staleId: String? = null) =
        picture(name, BuiltInDisplayPresets.resolve(preset), values, staleId)

    private fun picture(name: String, preset: DisplayPreset, values: Map<String, Double>, staleId: String? = null,
                        peaks: Map<String, ValuePeak> = emptyMap(), sync: SyncStatus = SyncStatus(SyncPhase.IDLE, lastAckAtMs = now - 900)): Bitmap {
        val latest = values.mapValues { (id, v) ->
            LatestValue(ParamValue(id, v), ChannelKind.ECU, provenance, now - if (id == staleId) 8_000 else 100)
        }
        val state = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(
                loggerState = LoggerState.LOGGING, runId = "00000000-0000-4000-8000-000000000000", latest = latest, recentHz = 20.0, peaks = peaks,
                sources = ChannelKind.entries.associateWith { SourceState(SourceStatus.RUNNING) }, lastObservedAtMs = now - 100,
            ),
            SpoolStats(41, 1000, 0, null), sync, preset.copy(widgets = preset.widgets.map { DisplayUnits.of(SelectedItems.suited(it), pressure) }),
            "USB接続 / 自動開始", emptyList(), now, profileName = "Vehicle Monitor", runStartedAtMs = now - 65_000,
            vehicle = VehicleUi(mode = VehicleSourceMode.OPENPORT, linkLine = tr("読取中") + tr("・連続")),
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            RomLoggerTheme { MeterScreen(state, onOpenSettings = {}, display = DisplayMenu(listOf("monitor" to "Monitor"), "monitor", {}, {})) }
        }
        compose.waitForIdle()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        val file = File("build/meter-pictures/$name.png").also { it.parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertEquals(1280 to 800, bitmap.width to bitmap.height)
        return bitmap
    }

    @Test fun monitorWithoutProblems() {
        picture("monitor", BuiltInDisplayPresets.resolve("monitor"), mapOf("ecu.boost" to 64.0, "ecu.afr" to 14.7, "ecu.knock_correction" to 0.0, "ecu.iam" to 1.0,
            "ecu.ignition_timing" to 24.5, "ecu.intake_air_temp" to 31.0),
            peaks = mapOf("ecu.boost" to ValuePeak(-71.0, 112.0), "ecu.afr" to ValuePeak(10.8, 19.9), "ecu.knock_correction" to ValuePeak(-1.41, 0.0),
                "ecu.iam" to ValuePeak(1.0, 1.0), "ecu.ignition_timing" to ValuePeak(-8.5, 44.0), "ecu.intake_air_temp" to ValuePeak(18.0, 42.0)))
        compose.onNodeWithText("最小 -71  最大 112").assertIsDisplayed()
        compose.onNodeWithText("▲ 上限").assertDoesNotExist()
        compose.onNodeWithText("▼ 下限").assertDoesNotExist()
    }

    /** Test drive with rc.4: the names were too small to tell what a number is, and BOOST took half of the screen. */
    @Test fun namesAreReadFromTheSeatAndOneRoundGaugeDoesNotTakeHalfOfTheScreen() {
        val monitor = BuiltInDisplayPresets.resolve("monitor")
        val driven = monitor.copy(widgets = monitor.widgets.map { if (it.parameterId == "ecu.boost") it else it.copy(style = WidgetStyle.DIGITAL.name) })
        picture("one-gauge", driven, mapOf("ecu.boost" to 64.0, "ecu.afr" to 14.7, "ecu.knock_correction" to -0.35, "ecu.iam" to 0.8125,
            "ecu.ignition_timing" to 24.5, "ecu.intake_air_temp" to 31.0))
        for (name in listOf("BOOST", "IAM", "A/F", "ノック補正", "点火時期", "吸気温")) {
            val b = compose.onNodeWithText(name).getUnclippedBoundsInRoot()
            assertTrue("$name $b", b.bottom - b.top >= 34.dp)
        }
        val gauge = compose.onNodeWithTag("ecu.boost").getUnclippedBoundsInRoot()
        assertTrue("$gauge", gauge.right - gauge.left <= 1280.dp * 0.4f)
        val iam = compose.onNodeWithTag("ecu.iam").getUnclippedBoundsInRoot()
        assertTrue("$iam", iam.right - iam.left >= 1280.dp * 0.28f)
    }

    /** Problems are told by text and frame too, not only by colour; an old or missing value stays recognisable. */
    @Test fun standardWithAnAlertAnOldAndAMissingValue() {
        picture("standard-alert", "standard", mapOf("ecu.engine_speed" to 7_250.0, "ecu.boost" to -62.0, "ecu.coolant_temp" to 88.0,
            "ecu.iam" to 1.0, "ecu.knock_correction" to -2.81), staleId = "ecu.coolant_temp")
        compose.onNodeWithText("▲ 上限").assertIsDisplayed()
        compose.onNodeWithText("▼ 下限").assertIsDisplayed()
        compose.onNodeWithText("古い 8.0s").assertIsDisplayed()
        compose.onNodeWithText("未取得").assertIsDisplayed()
    }

    /** rc.3 on the car: the needle crossed the value. Now its inner part is not drawn. */
    @Test fun theValueStandsInTheMiddle() {
        picture("standard", "standard", mapOf("ecu.engine_speed" to 3_120.0, "ecu.boost" to -100.0))
        val gauge = compose.onNodeWithTag("ecu.engine_speed").getUnclippedBoundsInRoot()
        val side = minOf(gauge.right - gauge.left, gauge.bottom - gauge.top).value - 8f
        val value = compose.onNodeWithText("3120").getUnclippedBoundsInRoot()
        val corner = hypot((value.right - value.left).value / 2f, (value.bottom - value.top).value * 0.3f) // half the height of the digits
        assertTrue("$corner of $side", corner < side * GaugeGeometry.MIDDLE)
    }

    @Test fun pressureInBar() {
        pressure = PressureUnit.BAR
        picture("bar", BuiltInDisplayPresets.resolve("monitor"), mapOf("ecu.boost" to 64.0, "ecu.afr" to 14.7, "ecu.iam" to 1.0), peaks = mapOf("ecu.boost" to ValuePeak(-71.0, 112.0)))
        compose.onNodeWithText("0.64").assertIsDisplayed()
        compose.onNodeWithText("最小 -0.71  最大 1.12").assertIsDisplayed()
    }

    /** Cold, normal, high and too hot. */
    @Test fun temperatures() {
        val coolant = BuiltInDisplayPresets.resolve("standard").widgets.first { it.parameterId == "ecu.coolant_temp" }
        val oil = DisplayWidget("ecu.oil", "油温", "°C", "BAR", 20.0, 150.0, warnHigh = 130.0)
        val values = listOf(48.0, 88.0, 99.0, 108.0, 62.0, 126.0)
        val widgets = values.mapIndexed { i, _ -> (if (i < 4) coolant else oil).copy(parameterId = if (i < 4) "ecu.coolant_temp$i" else "ecu.oil_temp$i").let { if (i < 4) it.copy(min = 20.0, max = 120.0) else it } }
        picture("temperatures", DisplayPreset(1, "selected", 1, "選んだ項目", widgets), widgets.zip(values).associate { (w, v) -> w.parameterId to v })
    }

    /** The largest number of items, with the long names of a definition. */
    @Test fun twelveItemsWithLongNames() {
        val names = listOf("Fine Learning Knock Correction", "Primary Wastegate Duty Cycle", "Manifold Relative Pressure (Corrected)", "A/F Correction #1", "IAM", "Mass Airflow")
        val widgets = List(12) { DisplayWidget("ecu.x$it", names[it % names.size], if (it % 2 == 0) "degrees" else "%", "DIGITAL", -1e6, 1e6, decimals = 2) }
        picture("twelve-items", DisplayPreset(1, "selected", 1, "選んだ項目", widgets), widgets.associate { it.parameterId to -12.34 },
            peaks = widgets.associate { it.parameterId to ValuePeak(-12.34, 104.5) }, sync = SyncStatus(SyncPhase.BACKOFF, lastAckAtMs = now - 300_000))
        compose.onNodeWithText("送信待ち 41件", substring = true).assertIsDisplayed()
    }

    /** The app places the items itself; the same dials and bars have to work for few and for many of them. */
    @Test fun twoItems() = someItems("two-items", 2)
    @Test fun fiveItems() = someItems("five-items", 5)
    @Test fun nineItems() = someItems("nine-items", 9)

    private fun someItems(name: String, n: Int) {
        val all = (BuiltInDisplayPresets.resolve("monitor").widgets + BuiltInDisplayPresets.resolve("engine").widgets).distinctBy { it.parameterId }
        val values = mapOf("ecu.boost" to 64.0, "ecu.afr" to 12.1, "ecu.knock_correction" to -2.81, "ecu.iam" to 0.8125, "ecu.ignition_timing" to 24.5, "ecu.intake_air_temp" to 31.0,
            "ecu.engine_speed" to 4_250.0, "ecu.coolant_temp" to 88.0, "ecu.throttle" to 37.0, "ecu.maf" to 82.4)
        picture(name, DisplayPreset(1, "selected", 1, "選んだ項目", all.take(n)), values, peaks = values.mapValues { (_, v) -> ValuePeak(v - 8, v + 5) })
    }

    @Test fun engineWithSyntheticValues() {
        provenance = Provenance.SYNTHETIC
        val p = BuiltInDisplayPresets.resolve("engine")
        picture("engine-synthetic", p, p.widgets.associate { it.parameterId to (it.min + it.max) / 2 }, peaks = p.widgets.associate { it.parameterId to ValuePeak(it.min, it.max) })
        compose.onNodeWithText("合成データ").assertIsDisplayed()
    }

    @Test fun english() {
        Texts.use("en")
        picture("standard-en", "standard", mapOf("ecu.engine_speed" to 7_250.0, "ecu.boost" to -62.0, "ecu.coolant_temp" to 88.0,
            "ecu.iam" to 1.0, "ecu.knock_correction" to -2.81), staleId = "ecu.coolant_temp")
        for (text in listOf("Coolant", "Old 8.0s", "▲ High", "No value", "Stop", "OK ›")) compose.onNodeWithText(text).assertIsDisplayed()
    }
}
