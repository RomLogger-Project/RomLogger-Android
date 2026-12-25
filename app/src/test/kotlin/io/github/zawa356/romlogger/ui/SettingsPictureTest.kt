package io.github.zawa356.romlogger.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.sync.SyncPhase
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

/** Every page of the settings on a head unit with invented values; the pictures go to build/meter-pictures (CI artifact). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp-land-mdpi")
class SettingsPictureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun everyPage() {
        lateinit var view: View
        val vehicle = VehicleUi(
            mode = VehicleSourceMode.OPENPORT, adapterLine = "OpenPort 2.0 接続中", linkLine = "停止中", safetyAcknowledged = true,
            definition = DefinitionUi("synthetic-demo.xml", "370", "0123456789ab", 1_700_000_000_000L, 621, 600, 2, synthetic = false),
            params = listOf(VehicleParamUi("ecu.iam", "IAM", "", ecuSpecific = true, support = ParamSupportUi.CANDIDATE)),
        )
        compose.setContent {
            view = LocalView.current
            RomLoggerTheme {
                SettingsScreen(AppSettings(activeDisplayPresetId = "monitor", activeMeasurementProfileId = "vehicle_monitor"), true,
                    BuiltInDisplayPresets.all.map { it.presetId to it }, listOf("vehicle_basic", "vehicle_monitor", "engine"), LoggerState.STOPPED,
                    onSaveSettings = {}, onSaveToken = {}, onBack = {}, vehicle = vehicle,
                    runtime = RuntimeUi(usbAutoStart = true, remotePermissionAvailable = true),
                    sync = SyncUi(SyncPhase.IDLE, 0, 0, null, null, null, 900))
            }
        }
        for (page in SettingsPage.entries) {
            compose.onNodeWithText(page.label).performClick().assertIsSelected()
            compose.waitForIdle()
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { view.draw(Canvas(bitmap)) }
            File("build/meter-pictures/settings-${page.name.lowercase()}.png").also { it.parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
