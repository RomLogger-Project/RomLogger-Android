package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionState
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionStatus
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.DefinitionUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * S6: actions of the read-only vehicle (ECU) feature. The integrator maps them to
 * [io.github.zawa356.romlogger.vehicle.VehicleFeature]; [onPickDefinition] opens the system
 * file picker (SAF), the picked file goes to `importDefinition`.
 */
data class VehicleCallbacks(
    val onPickDefinition: () -> Unit = {},
    val onFetchServerDefinition: () -> Unit = {},
    val onLoadSyntheticDefinition: () -> Unit = {},
    val onCheckAdapter: () -> Unit = {},
    val onAcknowledgeSafety: () -> Unit = {},
    val onSetSourceMode: (VehicleSourceMode) -> Unit = {},
    val onSetDebugMode: (Boolean) -> Unit = {},
    val onSetFastReads: (Boolean) -> Unit = {},
    val onReadFaults: () -> Unit = {},
    val onReadLearning: () -> Unit = {},
    /** ID of the reading and a name for the file. */
    val onSaveLearningCsv: (String, String) -> Unit = { _, _ -> },
    /** The codes the owner confirmed. */
    val onClearFaults: (Set<String>) -> Unit = {},
    val onSetRiskyAllowed: (Boolean) -> Unit = {},
    /** rc.7, [AdapterSection]: opens the system dialog for the Bluetooth permission. */
    val onRequestBluetoothPermission: () -> Unit = {},
    val onScanBluetooth: () -> Unit = {},
    val onSelectBluetoothDevice: (String) -> Unit = {},
    val onSetBluetoothLink: (BluetoothLinkChoice) -> Unit = {},
    val onSetMakerSet: (String?) -> Unit = {},
    /** Text behind "定義の出典". */
    val definitionSources: () -> String? = { null },
    /** Expected cycles per second of these ECU items; null when unknown. */
    val expectedHzOf: (List<String>) -> Double? = { null },
    /** Usual look of an item on the meter; null when the definition does not have it. */
    val widgetOf: (String) -> io.github.zawa356.romlogger.core.config.display.DisplayWidget? = { null },
)

/** The read-only conditions the owner confirms once before the first vehicle use. */
internal val SAFETY_CONDITIONS get() = listOf(
    tr("停車中に記録を開始する"),
    tr("他の診断機・ツールを同時に接続しない"),
    tr("読み取りのみ（ECUへの書込み・リセット・消去は行いません）"),
    tr("運転中は操作しない（表示を見るだけにする）"),
)

internal fun supportLabel(s: ParamSupportUi): String = when (s) {
    ParamSupportUi.CANDIDATE -> tr("読取候補（実ECU未確認）")
    ParamSupportUi.VERIFIED -> tr("実ECUで確認済み")
    ParamSupportUi.NOT_IN_DEFINITION -> tr("未取得: 定義にない")
    ParamSupportUi.CONVERSION_UNSUPPORTED -> tr("未取得: 変換式に未対応")
    ParamSupportUi.ECU_ID_MISMATCH -> tr("未取得: ECU ID不一致または未確認")
    ParamSupportUi.NOT_SUPPORTED_BY_ECU -> tr("未取得: ECUが非対応")
    ParamSupportUi.COMMUNICATION_FAILED -> tr("未取得: 通信失敗")
    ParamSupportUi.NO_USABLE_VALUE -> tr("未取得: 応答はあるが、使える値が入っていない")
}

internal fun supportReadable(s: ParamSupportUi): Boolean = s == ParamSupportUi.CANDIDATE || s == ParamSupportUi.VERIFIED

internal fun sourceModeLabel(m: VehicleSourceMode): String = when (m) {
    VehicleSourceMode.OPENPORT -> tr("実車（OpenPort・実測）")
    VehicleSourceMode.SYNTHETIC_SSM -> tr("合成SSM（試験用・合成データ）")
    VehicleSourceMode.ELM327_BLUETOOTH -> tr("Bluetooth（ELM327）")
    VehicleSourceMode.OPENPORT_CAN -> tr("OpenPort（CAN）")
}

/** One-line summary of the active definition (no addresses, no ROM IDs). */
internal fun definitionSummary(d: DefinitionUi): String =
    tr("読取可能 {0}/{1}項目", d.mappedParameters, d.totalParameters) + (d.version?.let { tr("、版 {0}", it) } ?: "")

/** What the owner can do about the definition registered on the Server. */
internal fun serverDefinitionText(s: ServerDefinitionStatus, hasDefinition: Boolean): String = when (s.state) {
    ServerDefinitionState.UNCHECKED -> tr("Serverの定義XML: 未確認")
    ServerDefinitionState.NOT_PAIRED -> tr("ペアリングすると、Serverに登録した定義XMLを自動で取り込みます")
    ServerDefinitionState.CHECKING -> tr("Serverの定義XML: 確認中…")
    ServerDefinitionState.DOWNLOADING -> tr("Serverの定義XML: 取り込み中…")
    ServerDefinitionState.NOT_REGISTERED -> tr("Serverに定義XMLが登録されていません（PCのブラウザから登録できます）")
    ServerDefinitionState.UP_TO_DATE -> tr("Serverに登録された定義XMLを使用中")
    ServerDefinitionState.LOCAL_CHOICE_KEPT -> tr("この端末で選んだ定義XMLを使用中（Serverのものに戻すには「Serverから取り込む」）")
    ServerDefinitionState.REFUSED -> tr("Serverの定義XMLは使えません: {0}", s.detail ?: tr("形式が不正です"))
    ServerDefinitionState.UNSUPPORTED_BY_SERVER -> tr("このServerは定義XMLの配信に対応していません（「定義XMLを選択」を使ってください）")
    ServerDefinitionState.NOT_AUTHORIZED -> tr("Serverに接続を拒否されました。ペアリングをやり直してください")
    ServerDefinitionState.RETRYING -> (if (hasDefinition) tr("Serverの定義XMLを確認できませんでした。今の定義を使い続け、あとで自動的に再試行します")
        else tr("Serverの定義XMLを取り込めませんでした。あとで自動的に再試行します")) + (s.detail?.let { tr("（{0}）", it) } ?: "")
}

private val SERVER_DEFINITION_PROBLEMS = setOf(ServerDefinitionState.NOT_REGISTERED, ServerDefinitionState.REFUSED,
    ServerDefinitionState.UNSUPPORTED_BY_SERVER, ServerDefinitionState.NOT_AUTHORIZED, ServerDefinitionState.RETRYING)

private fun dateText(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ms))

/**
 * First-time safety acknowledgement: one card, one button. Shown only when the build has the
 * vehicle feature and the owner has not confirmed yet.
 */
@Composable
fun VehicleSafetyCard(callbacks: VehicleCallbacks, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().border(2.dp, MeterColors.Caution, RoundedCornerShape(8.dp))
            .background(MeterColors.Panel, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tr("実車で使う前の確認（初回のみ）"), color = MeterColors.Caution, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        for (c in SAFETY_CONDITIONS) Text(tr("・{0}", c), color = MeterColors.Text)
        Button(onClick = callbacks.onAcknowledgeSafety) { Text(tr("上記を確認しました")) }
    }
}

/**
 * Vehicle (ECU) settings: source mode, adapter check, definition XML management and the
 * parameter support list. Only composed when the build provides the vehicle feature.
 */
@Composable
fun VehicleSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks, modifier: Modifier = Modifier) {
    var showParams by remember { mutableStateOf(false) }
    val idle = !logging && !ui.busy
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (ui.debugMode) {
            Text(tr("取得元"), color = MeterColors.Text, fontWeight = FontWeight.Bold)
            for (m in listOf(VehicleSourceMode.OPENPORT, VehicleSourceMode.SYNTHETIC_SSM)) {
                Row(
                    Modifier.fillMaxWidth()
                        .selectable(selected = ui.mode == m, enabled = !logging, onClick = { callbacks.onSetSourceMode(m) }, role = Role.RadioButton)
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = ui.mode == m, onClick = null, enabled = !logging)
                    Text(sourceModeLabel(m), color = MeterColors.Text, modifier = Modifier.padding(start = 8.dp))
                }
            }
            if (logging) Text(tr("記録中は取得元を変更できません"), color = MeterColors.GaugeText, fontSize = 15.sp)
        }

        AdapterSection(ui, logging, callbacks)

        if (!ui.mode.obd) FastReads(ui, idle, callbacks)
        if (!ui.mode.obd || ui.obd.makerSets.any { it.id == ui.obd.makerSetId && it.fromDefinitionFile }) DefinitionSettings(ui, idle, callbacks)
        if (ui.busy) Text(tr("処理中…"), color = MeterColors.Caution)

        if (ui.startBlockers.isNotEmpty()) {
            Text(tr("記録開始の前に必要なこと"), color = MeterColors.Caution, fontWeight = FontWeight.Bold)
            for (b in ui.startBlockers) Text(tr("・{0}", b), color = MeterColors.Caution)
        }
        ui.message?.let { Text(it, color = MeterColors.Caution) }

        if (ui.params.isNotEmpty()) {
            val readable = ui.params.count { supportReadable(it.support) }
            TextButton(onClick = { showParams = !showParams }) {
                Text((if (showParams) "▼ " else "▶ ") + tr("項目の対応状況（読取可能 {0}/{1}）", readable, ui.params.size), fontSize = 16.sp)
            }
            if (showParams) {
                val shown = ui.params.filter { it.onThisEcu != false }
                for (p in shown.take(MAX_PARAM_ROWS)) VehicleParamRow(p)
                val more = ui.params.size - minOf(shown.size, MAX_PARAM_ROWS)
                if (more > 0) Text(tr("ほか{0}項目は「計測と表示」の「項目を選ぶ」で検索できます。", more), color = MeterColors.GaugeText, fontSize = 15.sp)
            }
        }
    }
}

/** Only the K-Line path uses this. */
@Composable
private fun FastReads(ui: VehicleUi, idle: Boolean, callbacks: VehicleCallbacks) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("高速読み取り"), color = MeterColors.Text, modifier = Modifier.weight(1f))
        Switch(checked = ui.fastReads, onCheckedChange = callbacks.onSetFastReads, enabled = idle)
    }
    Hint(tr("通常はONのままにしてください。"))
}

@Composable
private fun DefinitionSettings(ui: VehicleUi, idle: Boolean, callbacks: VehicleCallbacks) {
    SectionTitle(tr("定義XML"))
    val d = ui.definition
    if (d == null) {
        Text(tr("定義: 未読込（ECU項目は取得できません）"), color = MeterColors.Caution)
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (d.synthetic) {
                Text(tr("合成"), color = MeterColors.Background, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                    modifier = Modifier.background(MeterColors.Synthetic, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp))
            }
            Text(tr("定義: {0}", d.fileLabel), color = MeterColors.Text)
        }
        Text(definitionSummary(d), color = MeterColors.GaugeText, fontSize = 15.sp)
        Text(tr("読込: {0}", dateText(d.importedAtMs)), color = MeterColors.GaugeText, fontSize = 15.sp)
    }
    ui.definitionError?.let { Text(tr("定義の読込に失敗しました（前の定義を使い続けます）: {0}", it), color = MeterColors.Warn) }
    val server = ui.serverDefinition
    Text(serverDefinitionText(server, hasDefinition = d != null), color = if (server.state in SERVER_DEFINITION_PROBLEMS) MeterColors.Caution else MeterColors.GaugeText, fontSize = 15.sp)
    if (server.state != ServerDefinitionState.NOT_PAIRED) {
        val working = server.state == ServerDefinitionState.CHECKING || server.state == ServerDefinitionState.DOWNLOADING
        Button(onClick = callbacks.onFetchServerDefinition, enabled = idle && !working) { Text(tr("Serverから取り込む")) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = callbacks.onPickDefinition, enabled = idle) { Text(tr("定義XMLを選択")) }
        if (ui.debugMode) OutlinedButton(onClick = callbacks.onLoadSyntheticDefinition, enabled = idle) { Text(tr("合成デモ定義を読込（合成）")) }
    }
}

/** The list is composed at once inside the scrolling settings; a definition has about 500 items. */
private const val MAX_PARAM_ROWS = 120

/** Developer switch for the demo input; the product shows nothing synthetic while it is OFF. */
@Composable
fun DebugModeSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("デバッグモード"), color = MeterColors.Text, modifier = Modifier.weight(1f))
        Switch(checked = ui.debugMode, onCheckedChange = callbacks.onSetDebugMode, enabled = !logging && !ui.busy)
    }
    Hint(tr("合成データで動作を試します。デモ定義を読み込むと、今の定義XMLと置き換わります。"))
}

internal fun paramKindLabel(p: VehicleParamUi): String = p.kindLabel ?: if (p.ecuSpecific) tr("ECU固有") else tr("標準")

@Composable
private fun VehicleParamRow(p: VehicleParamUi) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(paramKindLabel(p), color = MeterColors.Dim, fontSize = 12.sp,
                modifier = Modifier.border(1.dp, MeterColors.Dim, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp))
            Text(itemName(p.name) + (if (p.unit.isNotEmpty()) " (${p.unit})" else ""), color = MeterColors.Text)
        }
        Text(supportLabel(p.support) + (p.detail?.let { " - $it" } ?: ""),
            color = if (supportReadable(p.support)) MeterColors.Ok else MeterColors.Caution, fontSize = 13.sp)
    }
}
