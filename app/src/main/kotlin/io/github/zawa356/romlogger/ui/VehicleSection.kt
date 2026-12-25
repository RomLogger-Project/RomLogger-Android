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
    /** rc.7, [AdapterSection]: opens the system dialog for the Bluetooth permission. */
    val onRequestBluetoothPermission: () -> Unit = {},
    val onScanBluetooth: () -> Unit = {},
    val onSelectBluetoothDevice: (String) -> Unit = {},
    val onSetBluetoothLink: (BluetoothLinkChoice) -> Unit = {},
    val onSetMakerSet: (String?) -> Unit = {},
    /** Expected cycles per second of these ECU items; null when unknown. */
    val expectedHzOf: (List<String>) -> Double? = { null },
)

/** The read-only conditions the owner confirms once before the first vehicle use. */
internal val SAFETY_CONDITIONS = listOf(
    "停車中に記録を開始する",
    "他の診断機・ツールを同時に接続しない",
    "読み取りのみ（ECUへの書込み・リセット・消去は行いません）",
    "運転中は操作しない（表示を見るだけにする）",
)

internal fun supportLabel(s: ParamSupportUi): String = when (s) {
    ParamSupportUi.CANDIDATE -> "読取候補（実ECU未確認）"
    ParamSupportUi.VERIFIED -> "実ECUで確認済み"
    ParamSupportUi.NOT_IN_DEFINITION -> "未取得: 定義にない"
    ParamSupportUi.CONVERSION_UNSUPPORTED -> "未取得: 変換式に未対応"
    ParamSupportUi.ECU_ID_MISMATCH -> "未取得: ECU ID不一致または未確認"
    ParamSupportUi.NOT_SUPPORTED_BY_ECU -> "未取得: ECUが非対応"
    ParamSupportUi.COMMUNICATION_FAILED -> "未取得: 通信失敗"
    ParamSupportUi.NO_USABLE_VALUE -> "未取得: 応答はあるが、使える値が入っていない"
}

internal fun supportReadable(s: ParamSupportUi): Boolean = s == ParamSupportUi.CANDIDATE || s == ParamSupportUi.VERIFIED

internal fun sourceModeLabel(m: VehicleSourceMode): String = when (m) {
    VehicleSourceMode.OPENPORT -> "実車（OpenPort・実測）"
    VehicleSourceMode.SYNTHETIC_SSM -> "合成SSM（試験用・合成データ）"
    VehicleSourceMode.ELM327_BLUETOOTH -> "Bluetooth（ELM327）"
    VehicleSourceMode.OPENPORT_CAN -> "OpenPort（CAN）"
}

/** One-line summary of the active definition (no addresses, no ROM IDs). */
internal fun definitionSummary(d: DefinitionUi): String =
    "版 ${d.version ?: "不明"} / 指紋 ${d.fingerprintShort} / 読取可能 ${d.mappedParameters}/${d.totalParameters}項目" +
        (if (d.skippedEntries > 0) " / 読み飛ばし ${d.skippedEntries}件" else "")

/** What the owner can do about the definition registered on the Server. */
internal fun serverDefinitionText(s: ServerDefinitionStatus, hasDefinition: Boolean): String = when (s.state) {
    ServerDefinitionState.UNCHECKED -> "Serverの定義XML: 未確認"
    ServerDefinitionState.NOT_PAIRED -> "ペアリングすると、Serverに登録した定義XMLを自動で取り込みます"
    ServerDefinitionState.CHECKING -> "Serverの定義XML: 確認中…"
    ServerDefinitionState.DOWNLOADING -> "Serverの定義XML: 取り込み中…"
    ServerDefinitionState.NOT_REGISTERED -> "Serverに定義XMLが登録されていません（PCのブラウザから登録できます）"
    ServerDefinitionState.UP_TO_DATE -> "Serverに登録された定義XMLを使用中"
    ServerDefinitionState.LOCAL_CHOICE_KEPT -> "この端末で選んだ定義XMLを使用中（Serverのものに戻すには「Serverから取り込む」）"
    ServerDefinitionState.REFUSED -> "Serverの定義XMLは使えません: ${s.detail ?: "形式が不正です"}"
    ServerDefinitionState.UNSUPPORTED_BY_SERVER -> "このServerは定義XMLの配信に対応していません（「定義XMLを選択」を使ってください）"
    ServerDefinitionState.NOT_AUTHORIZED -> "Serverに接続を拒否されました。ペアリングをやり直してください"
    ServerDefinitionState.RETRYING -> (if (hasDefinition) "Serverの定義XMLを確認できませんでした。今の定義を使い続け、あとで自動的に再試行します"
        else "Serverの定義XMLを取り込めませんでした。あとで自動的に再試行します") + (s.detail?.let { "（$it）" } ?: "")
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
        Text("実車で使う前の確認（初回のみ）", color = MeterColors.Caution, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        for (c in SAFETY_CONDITIONS) Text("・$c", color = MeterColors.Text)
        Text("確認するまで実車（OpenPort）からの記録は開始できません。", color = MeterColors.Dim, fontSize = 13.sp)
        Button(onClick = callbacks.onAcknowledgeSafety) { Text("上記を確認しました") }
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
        Text(
            if (ui.safetyAcknowledged) "安全確認: 確認済み（読み取り専用）" else "安全確認: 未確認",
            color = if (ui.safetyAcknowledged) MeterColors.Ok else MeterColors.Caution,
        )
        if (ui.debugMode) {
            Text("取得元", color = MeterColors.Text, fontWeight = FontWeight.Bold)
            for (m in VehicleSourceMode.entries) {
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
            if (logging) Text("記録中は取得元を変更できません", color = MeterColors.Dim, fontSize = 13.sp)
        }

        AdapterSection(ui, logging, callbacks)
        Text("アダプター: ${ui.adapterLine}", color = if (ui.adapterOk) MeterColors.Ok else MeterColors.Caution)
        OutlinedButton(onClick = callbacks.onCheckAdapter, enabled = idle) { Text("アダプターを確認") }
        Text("アダプターの識別だけを行います（車両へは何も送信しません）。", color = MeterColors.Dim, fontSize = 13.sp)

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("高速読み取り", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.fastReads, onCheckedChange = callbacks.onSetFastReads, enabled = idle)
        }
        Text("1回の要求でECUに応答をくり返させ、連続した番地はまとめて読みます（読み取りのみ）。うまくいかないときは自動で1回ずつの要求に戻ります。" +
            "通常はONのままにしてください。周期を固定した計測では使いません。", color = MeterColors.Dim, fontSize = 13.sp)

        Text("定義XML", color = MeterColors.Text, fontWeight = FontWeight.Bold)
        val d = ui.definition
        if (d == null) {
            Text("定義: 未読込（ECU項目は取得できません）", color = MeterColors.Caution)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (d.synthetic) {
                    Text("合成", color = MeterColors.Background, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                        modifier = Modifier.background(MeterColors.Synthetic, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp))
                }
                Text("定義: ${d.fileLabel}", color = MeterColors.Text)
            }
            Text(definitionSummary(d), color = MeterColors.Dim, fontSize = 14.sp)
            Text("読込: ${dateText(d.importedAtMs)}", color = MeterColors.Dim, fontSize = 13.sp)
        }
        ui.definitionError?.let { Text("定義の読込に失敗しました（前の定義を使い続けます）: $it", color = MeterColors.Warn) }
        val server = ui.serverDefinition
        Text(serverDefinitionText(server, hasDefinition = d != null), color = if (server.state in SERVER_DEFINITION_PROBLEMS) MeterColors.Caution else MeterColors.Dim, fontSize = 14.sp)
        if (server.state != ServerDefinitionState.NOT_PAIRED) {
            val working = server.state == ServerDefinitionState.CHECKING || server.state == ServerDefinitionState.DOWNLOADING
            Button(onClick = callbacks.onFetchServerDefinition, enabled = idle && !working) { Text("Serverから取り込む") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = callbacks.onPickDefinition, enabled = idle) { Text("定義XMLを選択") }
            if (ui.debugMode) OutlinedButton(onClick = callbacks.onLoadSyntheticDefinition, enabled = idle) { Text("合成デモ定義を読込（合成）") }
        }
        Text("選択した定義XMLは検証してから端末内に保存します。" +
            if (ui.debugMode) "合成デモ定義は試験用で、値はすべて合成として扱います。" else "",
            color = MeterColors.Dim, fontSize = 13.sp)
        if (ui.busy) Text("処理中…", color = MeterColors.Caution)

        if (ui.startBlockers.isNotEmpty()) {
            Text("記録開始の前に必要なこと", color = MeterColors.Caution, fontWeight = FontWeight.Bold)
            for (b in ui.startBlockers) Text("・$b", color = MeterColors.Caution)
        }
        ui.message?.let { Text(it, color = MeterColors.Caution) }

        if (ui.params.isNotEmpty()) {
            val readable = ui.params.count { supportReadable(it.support) }
            TextButton(onClick = { showParams = !showParams }) {
                Text((if (showParams) "▼ " else "▶ ") + "項目の対応状況（読取可能 $readable/${ui.params.size}）", fontSize = 16.sp)
            }
            if (showParams) {
                val shown = ui.params.filter { it.onThisEcu != false }
                for (p in shown.take(MAX_PARAM_ROWS)) VehicleParamRow(p)
                val more = ui.params.size - minOf(shown.size, MAX_PARAM_ROWS)
                if (more > 0) Text("ほか${more}項目は、計測プリセットの「項目を選ぶ」で検索できます。", color = MeterColors.Dim, fontSize = 13.sp)
            }
        }
    }
}

/** The list is composed at once inside the scrolling settings; a definition has about 500 items. */
private const val MAX_PARAM_ROWS = 120

/** Developer switch for the demo input; the product shows nothing synthetic while it is OFF. */
@Composable
fun DebugModeSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("デバッグモード", color = MeterColors.Text, modifier = Modifier.weight(1f))
        Switch(checked = ui.debugMode, onCheckedChange = callbacks.onSetDebugMode, enabled = !logging && !ui.busy)
    }
    Text(
        "開発・試験用です。ONにすると、車両の設定に合成データの取得元とデモ定義が表示されます。" +
            "デモ定義を読み込むと、読み込み済みの定義XMLは置き換わります。OFFにすると取得元は実車に戻り、デモ定義は使いません。",
        color = MeterColors.Dim, fontSize = 13.sp,
    )
}

internal fun paramKindLabel(p: VehicleParamUi): String = p.kindLabel ?: if (p.ecuSpecific) "ECU固有" else "標準"

@Composable
private fun VehicleParamRow(p: VehicleParamUi) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(paramKindLabel(p), color = MeterColors.Dim, fontSize = 12.sp,
                modifier = Modifier.border(1.dp, MeterColors.Dim, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp))
            Text(p.name + (if (p.unit.isNotEmpty()) " (${p.unit})" else ""), color = MeterColors.Text)
        }
        Text(supportLabel(p.support) + (p.detail?.let { " - $it" } ?: ""),
            color = if (supportReadable(p.support)) MeterColors.Ok else MeterColors.Caution, fontSize = 13.sp)
    }
}
