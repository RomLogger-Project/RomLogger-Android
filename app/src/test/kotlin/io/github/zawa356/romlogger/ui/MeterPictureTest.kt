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
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** The meter of a head unit with invented values; the pictures go to build/meter-pictures (CI artifact). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp-land-mdpi")
class MeterPictureTest {
    @get:Rule val compose = createComposeRule()
    private val now = 1_700_000_000_000L

    private fun picture(name: String, preset: String, values: Map<String, Double>, staleId: String? = null) =
        picture(name, BuiltInDisplayPresets.resolve(preset), values, staleId)

    private fun picture(name: String, preset: DisplayPreset, values: Map<String, Double>, staleId: String? = null): Bitmap {
        val latest = values.mapValues { (id, v) ->
            LatestValue(ParamValue(id, v), ChannelKind.ECU, Provenance.SYNTHETIC, now - if (id == staleId) 8_000 else 100)
        }
        val state = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(
                loggerState = LoggerState.LOGGING, runId = "00000000-0000-4000-8000-000000000000", latest = latest, recentHz = 20.0,
                sources = ChannelKind.entries.associateWith { SourceState(SourceStatus.RUNNING) }, lastObservedAtMs = now - 100,
            ),
            SpoolStats(41, 1000, 0, null), SyncStatus(SyncPhase.IDLE, lastAckAtMs = now - 900), preset,
            "USB接続 / 自動開始", emptyList(), now, profileName = "Vehicle Monitor", runStartedAtMs = now - 65_000,
            vehicle = VehicleUi(mode = VehicleSourceMode.OPENPORT, linkLine = "読取中・連続"),
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            RomLoggerTheme { MeterScreen(state, onOpenSettings = {}) }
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
        picture("monitor", "monitor", mapOf("ecu.boost" to 64.0, "ecu.afr" to 14.7, "ecu.knock_correction" to 0.0, "ecu.iam" to 1.0,
            "ecu.ignition_timing" to 24.5, "ecu.intake_air_temp" to 31.0))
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
            assertTrue("$name $b", b.bottom - b.top >= 40.dp)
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

    /** rc.3 on the car: the needle crossed the value, and the scale ends stood away from the arc. */
    @Test fun theNeedleNeverReachesTheValueAndTheScaleStandsAtTheArc() {
        picture("standard", "standard", mapOf("ecu.engine_speed" to 3_120.0, "ecu.boost" to 20.0))
        val value = compose.onNodeWithText("3120").getUnclippedBoundsInRoot()
        val zero = compose.onNodeWithText("0").getUnclippedBoundsInRoot()
        val end = compose.onNodeWithText("8000").getUnclippedBoundsInRoot()
        val halfWidth = (value.right - value.left).value / 2f
        val centreX = (value.left + value.right).value / 2f
        // The gauge is as wide as its tile here (height is larger), so its side follows from the scale row.
        val side = (end.right - zero.left).value / GaugeGeometry.SCALE_WIDTH
        val corner = hypot(halfWidth, (value.bottom - value.top).value / 2f + side * 0.03f)
        assertTrue("value corner $corner, needle from ${side * GaugeGeometry.NEEDLE_FROM}", corner < side * GaugeGeometry.NEEDLE_FROM)
        assertTrue("scale ends are symmetric", abs((zero.left + end.right).value / 2f - centreX) < 2f)
        assertTrue("$zero", zero.bottom - value.bottom < (side * 0.5f).dp)
    }
}
