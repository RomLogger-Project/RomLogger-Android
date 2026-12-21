package io.github.zawa356.romlogger.field

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.BuildConfig
import io.github.zawa356.romlogger.RomLoggerApplication
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits

/**
 * S4-B field vehicle test screen (fieldTest build only; launcher of the field APK).
 * Intent extras are ignored: the screen always opens disarmed and every start needs the
 * owner's on-screen confirmation. Leaving the screen for good (finish) stops the session.
 */
class FieldTestActivity : ComponentActivity() {
    private lateinit var controller: FieldTestController

    private val detach = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) controller.onUsbDetached()
        }
    }

    private val pickDefinition = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.loadDefinition(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = FieldTestController.get((application as RomLoggerApplication).graph)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ContextCompat.registerReceiver(this, detach, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    FieldScreen(controller, onPick = { pickDefinition.launch(arrayOf("text/xml", "application/xml", "*/*")) },
                        // Internal start of the standard screen (not exported in this build) for settings/enrollment.
                        onOpenSettings = { startActivity(Intent(this, io.github.zawa356.romlogger.MainActivity::class.java)) })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.refreshServerState()
    }

    /** Review P2-3: no background vehicle reads without the screen (Home / screen off stops the session). */
    override fun onStop() {
        if (!isChangingConfigurations && controller.state.value.running) controller.stop("画面が非表示になったため停止しました")
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(detach) }
        if (isFinishing) controller.stop("画面を閉じたため停止しました")
        super.onDestroy()
    }
}

@Composable
private fun FieldScreen(c: FieldTestController, onPick: () -> Unit, onOpenSettings: () -> Unit) {
    val s by c.state.collectAsState()
    var filter by remember { mutableStateOf("") }
    // Fixed header (banner, start/stop, state, values) so the controls stay visible on a
    // small landscape head unit; setup sections scroll below.
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(BANNER, color = Color.White, fontWeight = FontWeight.Bold,
            modifier = Modifier.fillMaxWidth().background(Color(0xFFB00020)).padding(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = c::start, enabled = s.canStart) { Text("実車読み取りを開始") }
            Button(onClick = { c.stop("手動で停止しました") }, enabled = s.running) { Text("停止") }
            Text("状態: ${s.sourceLine}", style = MaterialTheme.typography.bodySmall)
        }
        s.message?.let { Text(it, color = Color(0xFFB00020)) }
        s.values.forEach { v ->
            Text(if (v.value != null) "${v.name}: ${"%.2f".format(v.value)} ${v.unit}" else "${v.name}: 欠測（${v.missingReason}）",
                style = MaterialTheme.typography.titleMedium)
        }
        HorizontalDivider()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("build ${BuildConfig.VERSION_NAME} / ${BuildConfig.SOURCE_SHA.take(12)} — " +
                if (s.serverConfigured) "Server 登録済み（送信あり）" else "Server 未登録（ローカル記録のみ）",
                style = MaterialTheme.typography.bodySmall)


            Text("1. アダプター", fontWeight = FontWeight.Bold)
            Button(onClick = c::checkAdapter, enabled = !s.running && !s.busy) { Text("アダプター確認") }
            Text(s.adapterLine)

            Text("2. 定義ファイルと項目（最大 ${FieldVehicleLimits.MAX_PARAMETERS} 項目。標準項目に名称・単位で一意に対応した SSM パラメータのみ）", fontWeight = FontWeight.Bold)
            Button(onClick = onPick, enabled = !s.running && !s.busy) { Text("定義XMLを選択") }
            Text(s.definitionLine)
            if (s.params.isNotEmpty()) {
                OutlinedTextField(filter, { filter = it }, label = { Text("項目を検索（ID または名称）") }, singleLine = true,
                    enabled = !s.running, modifier = Modifier.fillMaxWidth())
                val shown = s.params.filter { filter.isBlank() || it.id.contains(filter, true) || it.name.contains(filter, true) }.take(40)
                shown.forEach { p ->
                    CheckRow("${p.name} [${p.unit}]  ← ${p.source}", p.id in s.selected, !s.running) { c.toggleParam(p.id) }
                }
                Text("選択中: ${s.selected.joinToString().ifEmpty { "なし" }}")
            }

            Text("3. 確認（毎回必要）", fontWeight = FontWeight.Bold)
            CheckRow("停車中（P レンジ／パーキングブレーキ）", s.stationaryParked, !s.running) { c.setChecks(stationary = !s.stationaryParked) }
            CheckRow("所有者が立ち会っている", s.ownerPresent, !s.running) { c.setChecks(owner = !s.ownerPresent) }
            CheckRow("他の診断ツールを同時に接続していない", s.noOtherTool, !s.running) { c.setChecks(noTool = !s.noOtherTool) }
            CheckRow("表示されたアダプターが対象と一致する", s.adapterMatches, !s.running && s.firmware != null) { c.setChecks(adapter = !s.adapterMatches) }

            Text("4. 遠隔計測変更（任意・記録中のみ・この記録だけ最大 60 分）", fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { c.setRemoteTest(true) }, enabled = s.running && s.serverConfigured && s.basicReadOk && s.remoteRemainingMs == null) { Text("遠隔試験を開始") }
                Button(onClick = { c.setRemoteTest(false) }, enabled = s.remoteRemainingMs != null) { Text("遠隔試験を終了") }
                Text(s.remoteRemainingMs?.let { "遠隔試験中 残り ${it / 60_000} 分" } ?: "遠隔試験 OFF", style = MaterialTheme.typography.bodySmall)
            }
            if (s.running && !s.basicReadOk) Text("基本読取で値を受信してから開始できます", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onOpenSettings, enabled = !s.running) { Text("設定・Server 登録を開く") }
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = enabled)
        Text(label)
    }
}

const val BANNER = "実車試験版（読み取り専用・実車未検証）"
