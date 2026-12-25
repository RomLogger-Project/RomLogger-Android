package io.github.zawa356.romlogger.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.j2534.product.MakerSet
import io.github.zawa356.romlogger.vehicle.BluetoothDeviceUi
import io.github.zawa356.romlogger.vehicle.ObdAdapterUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Invented device names. The pictures go to build/meter-pictures (CI artifact). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1280dp-h800dp-land-mdpi")
class AdapterSectionTest {
    @get:Rule val compose = createComposeRule()
    private val calls = mutableListOf<String>()
    private val callbacks = VehicleCallbacks(
        onSetSourceMode = { calls += "mode:$it" }, onCheckAdapter = { calls += "check" },
        onRequestBluetoothPermission = { calls += "permission" }, onScanBluetooth = { calls += "scan" },
        onSelectBluetoothDevice = { calls += "device:$it" }, onSetBluetoothLink = { calls += "link:$it" }, onSetMakerSet = { calls += "maker:$it" },
        definitionSources = { "# 定義の出典\n\n- test_source: https://example.invalid" })
    private val bluetooth = VehicleUi(mode = VehicleSourceMode.ELM327_BLUETOOTH, adapterLine = "接続できました（ELM327 v2.2）", adapterOk = true,
        obd = ObdAdapterUi(devices = listOf(BluetoothDeviceUi("bt1", "OBD TEST", true), BluetoothDeviceUi("bt2", "OBD TEST BLE", false)), selectedKey = "bt1",
            makerSets = listOf(MakerSet("a", "テスト社", "2005-2009", 12, 5), MakerSet("b", "例社", "ガソリン車", 3, 0))))
    private val ui = mutableStateOf(bluetooth)
    private val logging = mutableStateOf(false)
    private lateinit var view: View

    private fun show() = compose.setContent {
        view = LocalView.current
        RomLoggerTheme {
            AdapterSection(ui.value, logging.value, callbacks,
                Modifier.background(MeterColors.Background).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp))
        }
    }

    private fun picture(name: String) {
        compose.waitForIdle()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File("build/meter-pictures/$name.png").also { it.parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    /** Subaru over CAN reads the items of the owner's file, so the file can be loaded from the OBD modes too. */
    @Test fun theDefinitionFileIsOfferedOnlyForTheSetThatUsesIt() {
        val sets = bluetooth.obd.makerSets + MakerSet("c", "スバル", "SSM", 0, 0, fromDefinitionFile = true)
        ui.value = bluetooth.copy(obd = bluetooth.obd.copy(makerSets = sets, makerSetId = "a"))
        compose.setContent { RomLoggerTheme { VehicleSection(ui.value, false, callbacks, Modifier.verticalScroll(rememberScrollState())) } }
        compose.onNodeWithText("定義XMLを選択").assertDoesNotExist()
        ui.value = ui.value.copy(obd = ui.value.obd.copy(makerSetId = "c"))
        compose.onNodeWithText("スバル SSM（定義ファイルの項目）").assertExists()
        compose.onNodeWithText("定義XMLを選択").assertExists()
        compose.onNodeWithText("高速読み取り").assertDoesNotExist()
    }

    @Test fun bluetoothChoices() {
        show()
        picture("adapter-bluetooth")
        compose.onNodeWithText("OBD TEST（ペアリング済み）").assertIsSelected()
        compose.onNodeWithText("使わない").assertExists()
        compose.onNodeWithText("テスト社 2005-2009（17項目、うち推定5）").assertDoesNotExist()
        for (t in listOf("OBD TEST BLE", "BLE", "ほかのアダプターを探す", "アダプターを確認", "車種を選ぶ", "テスト社 2005-2009（17項目、うち推定5）", "OpenPort（CAN）")) click(t)
        assertEquals(listOf("device:bt2", "link:BLE", "scan", "check", "maker:a", "mode:OPENPORT_CAN"), calls)
        compose.onNodeWithText("例社 ガソリン車（3項目）").assertDoesNotExist()
        compose.onNodeWithText("メーカー別の項目は実車未確認です。").assertExists()
        compose.onNodeWithText("OpenPort（CAN）は、CAN通信の車だけで使ってください。").assertExists()
        click("定義の出典")
        compose.onNodeWithText("- test_source: https://example.invalid").assertExists()
        compose.onNodeWithText("閉じる").performClick()
        compose.onNodeWithText("- test_source: https://example.invalid").assertDoesNotExist()
    }

    @Test fun missingPermissionOffersOneButtonAndRecordingLocksEverything() {
        ui.value = bluetooth.copy(obd = bluetooth.obd.copy(devices = emptyList(), permissionMissing = true))
        show()
        compose.onNodeWithText("ほかのアダプターを探す").assertDoesNotExist()
        click("許可する")
        assertEquals(listOf("permission"), calls)
        ui.value = bluetooth; logging.value = true
        for (t in listOf("OpenPort（K-Line）", "OBD TEST BLE", "アダプターを確認", "車種を選ぶ")) compose.onNodeWithText(t).assertIsNotEnabled()
    }

    @Test fun openPortShowsNoneOfTheObdChoices() {
        ui.value = VehicleUi()
        show()
        picture("adapter-openport")
        compose.onNodeWithText("OpenPort（K-Line）").assertIsSelected()
        for (t in listOf("使うアダプター", "つなぎ方", "メーカー別の項目")) compose.onNodeWithText(t).assertDoesNotExist()
        ui.value = VehicleUi(mode = VehicleSourceMode.OPENPORT_CAN)
        compose.onNodeWithText("使うアダプター").assertDoesNotExist()
        compose.onNodeWithText("メーカー別の項目").assertExists()
    }
}
