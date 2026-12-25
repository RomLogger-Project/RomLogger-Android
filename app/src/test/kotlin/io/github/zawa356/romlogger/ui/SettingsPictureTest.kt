package io.github.zawa356.romlogger.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEvent
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.core.vehicle.faults.FaultHistory
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.core.vehicle.faults.FreezeFrame
import io.github.zawa356.romlogger.core.vehicle.faults.FreezeValue
import io.github.zawa356.romlogger.core.vehicle.faults.ObdFaults
import io.github.zawa356.romlogger.vehicle.DefinitionUi
import io.github.zawa356.romlogger.vehicle.FaultUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.core.i18n.tr
import org.junit.Assert.assertFalse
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
open class SettingsPictureTest {
    @get:Rule val compose = createComposeRule()

    protected open val prefix = "settings"
    protected open val pages: List<SettingsPage> = SettingsPage.entries
    protected open fun changed(ui: VehicleUi) = ui

    @Test fun everyPage() {
        lateinit var view: View
        val vehicle = VehicleUi(
            mode = VehicleSourceMode.OPENPORT, adapterLine = "OpenPort 2.0", linkLine = tr("停止中"), safetyAcknowledged = true,
            definition = DefinitionUi("synthetic-demo.xml", "370", "0123456789ab", 1_700_000_000_000L, 621, 600, 2, synthetic = false),
            params = listOf(VehicleParamUi("ecu.iam", "IAM", "", ecuSpecific = true, support = ParamSupportUi.CANDIDATE)),
            faults = FAULTS,
        ).let(::changed)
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
        for (page in pages) {
            compose.onNodeWithText(page.label).performClick().assertIsSelected()
            compose.waitForIdle()
            val label = ArrayList<TextLayoutResult>()
            compose.onNodeWithText(page.label, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(label) }
            assertFalse("${page.label} is cut", label.single().multiParagraph.didExceedMaxLines)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { view.draw(Canvas(bitmap)) }
            File("build/meter-pictures/$prefix-${page.name.lowercase()}.png").also { it.parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}

/** The trouble codes of an OBD-II car. */
class ObdFaultPictureTest : SettingsPictureTest() {
    override val prefix = "settings-obd"
    override val pages = listOf(SettingsPage.FAULTS)
    override fun changed(ui: VehicleUi) = ui.copy(mode = VehicleSourceMode.ELM327_BLUETOOTH, faults = OBD_FAULTS)
}

class ObdFaultPictureEnglishTest : SettingsPictureTest() {
    @get:Rule val english = LanguageRule("en")
    override val prefix = "settings-obd-en"
    override val pages = listOf(SettingsPage.FAULTS)
    override fun changed(ui: VehicleUi) = ui.copy(mode = VehicleSourceMode.ELM327_BLUETOOTH, faults = OBD_FAULTS)
}

/** Invented reading over OBD-II. */
internal val OBD_FAULTS: FaultUi = run {
    val readout = FaultReadout(emptyList(), listOf("P0301", "P0420"), obd = ObdFaults(listOf("P0171"), listOf("P0420"), lamp = true, incomplete = false,
        FreezeFrame("P0301", listOf(FreezeValue("エンジン回転数", 3000.0, "rpm"), FreezeValue("冷却水温", 85.0, "℃")))))
    val events = listOf(FaultEvent(1_700_000_000_000L, FaultEventKind.READ, "obd", false, readout))
    FaultUi(readable = true, latest = FaultHistory.latest(events), history = events, riskyAllowed = true)
}

/** Invented reading: a new code, one known before and a long name. */
internal val FAULTS: FaultUi = run {
    fun event(at: Long, kind: FaultEventKind, current: List<String>, stored: List<String>) = FaultEvent(at, kind, "e", false, FaultReadout(current, stored, 3))
    val old = "P0420 CATALYST SYSTEM EFFICIENCY BELOW THRESHOLD (BANK 1)"
    val new = "P0102 MAF SENSOR LOW INPUT"
    val events = listOf(event(1_700_000_000_000L, FaultEventKind.READ, emptyList(), listOf(old)), event(1_700_090_000_000L, FaultEventKind.READ, listOf(new), listOf(new, old)))
    FaultUi(readable = true, latest = FaultHistory.latest(events), history = events.asReversed(), riskyAllowed = true)
}

class SettingsPictureEnglishTest : SettingsPictureTest() {
    @get:Rule val english = LanguageRule("en")
    override val prefix = "settings-en"
}
