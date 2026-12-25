package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEvent
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.core.vehicle.faults.LatestFaults
import io.github.zawa356.romlogger.core.vehicle.faults.ObdCodeText
import io.github.zawa356.romlogger.core.vehicle.faults.ObdFaults
import io.github.zawa356.romlogger.vehicle.FaultUi
import io.github.zawa356.romlogger.vehicle.VehicleUi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun time(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ms))

/** Trouble codes: the latest reading, the button to read and, only with the owner's switch, the one to clear. */
@Composable
fun FaultSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks) {
    val faults = ui.faults
    var confirming by remember { mutableStateOf<Set<String>?>(null) }
    val idle = !logging && !ui.busy && !faults.working
    val latest = faults.latest
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!faults.readable) {
            Text(if (ui.mode.obd) tr("この方式では故障コードを読めません") else if (ui.definition == null) tr("定義XMLを読み込むと使えます") else tr("この定義XMLには故障コードがありません"), color = MeterColors.Caution)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = callbacks.onReadFaults, enabled = idle && faults.readable) { Text(tr("故障コードを読む")) }
            // Offered for what is on the screen; after a clear it has to be read again first.
            val codes = latest?.takeIf { it.clearedSince == null }?.read?.readout?.clearable.orEmpty()
            if (faults.riskyAllowed && faults.readable) {
                OutlinedButton(onClick = { confirming = codes }, enabled = idle && codes.isNotEmpty()) { Text(tr("消去…"), color = if (idle && codes.isNotEmpty()) MeterColors.Warn else MeterColors.Dim) }
            }
        }
        if (faults.working) Text(tr("ECU と通信中…"), color = MeterColors.Caution)
        else if (logging) Hint(tr("記録の開始時に自動で読みます。ボタンは記録を停止すると使えます。"))
        faults.message?.let { Text(it, color = MeterColors.Caution) }
        if (latest == null) {
            if (faults.readable && faults.message == null && !faults.working) Text(tr("まだ読んでいません"), color = MeterColors.GaugeText)
        } else {
            Latest(latest)
        }
        History(faults)
    }
    confirming?.let { codes ->
        ClearDialog(codes, ui.mode.obd, onDismiss = { confirming = null }, onClear = { confirming = null; callbacks.onClearFaults(codes) })
    }
}

@Composable
private fun Latest(latest: LatestFaults) {
    val r = latest.read.readout
    Text(tr("最後の読み取り: {0}", time(latest.read.atMs)) + if (latest.read.synthetic) tr("（合成）") else "", color = MeterColors.GaugeText, fontSize = 15.sp)
    latest.clearedSince?.let {
        Text((if (it.kind == FaultEventKind.CLEAR_ACCEPTED) tr("ECU が消去を受け付けました。") else tr("消去の結果を確認できませんでした。")) +
            tr("イグニッションをOFFにしてからONに戻し、もう一度読んでください。"), color = MeterColors.Caution)
        Text(tr("以下は消去の前に読んだ内容です。"), color = MeterColors.GaugeText, fontSize = 15.sp)
    }
    latest.clearedBefore?.let {
        val left = r.clearable.size
        Text(if (left == 0) tr("消去後の読み取りで、コードはありませんでした。") else tr("消去後も{0}件のコードがあります。", left),
            color = if (left == 0) MeterColors.Ok else MeterColors.Caution)
    }
    val obd = r.obd
    if (obd == null) {
        Codes(tr("現在の故障"), r.current, latest.new, MeterColors.Warn)
        Codes(tr("過去の記録"), r.stored, latest.new, MeterColors.Caution)
    } else Obd(obd, r.stored, latest.new)
}

@Composable
private fun Obd(obd: ObdFaults, confirmed: List<String>, new: Set<String>) {
    obd.lamp?.let { on -> Text(if (on) tr("エンジン警告灯: 点灯") else tr("エンジン警告灯: 消灯"), color = if (on) MeterColors.Warn else MeterColors.Text) }
    if (obd.incomplete) Text(tr("読み取れなかったコードがあります。"), color = MeterColors.Caution)
    Codes(tr("確定した故障"), confirmed, new, MeterColors.Warn)
    obd.freezeFrame?.takeIf { it.values.isNotEmpty() }?.let { f ->
        Column(Modifier.fillMaxWidth().background(MeterColors.Panel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(tr("{0} が記録されたとき", f.code), color = MeterColors.GaugeText, fontSize = 15.sp)
            for (v in f.values) Row(Modifier.fillMaxWidth()) {
                Text(itemName(v.name), color = MeterColors.Text, modifier = Modifier.weight(1f))
                Text("%.1f".format(Locale.ROOT, v.value).removeSuffix(".0") + " " + v.unit, color = MeterColors.Text)
            }
        }
    }
    val pending = obd.pending
    if (pending != null) Codes(tr("仮の故障（未確定）"), pending, new, MeterColors.Caution)
    else { SectionTitle(tr("仮の故障（未確定）")); Text(tr("この車では読めませんでした"), color = MeterColors.GaugeText) }
    obd.permanent?.takeIf { it.isNotEmpty() }?.let { Codes(tr("消去できない記録"), it, new, MeterColors.Caution) }
}

@Composable
private fun Codes(title: String, codes: List<String>, new: Set<String>, color: androidx.compose.ui.graphics.Color) {
    SectionTitle(title)
    if (codes.isEmpty()) Text(tr("なし"), color = MeterColors.Text)
    for (c in codes) {
        Row(Modifier.fillMaxWidth().background(MeterColors.Panel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.substringBefore(' '), color = color, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(c.substringAfter(' ', "").ifEmpty { ObdCodeText.area(c) }, color = MeterColors.Text, modifier = Modifier.weight(1f))
            if (c in new) Text(tr("新規"), color = MeterColors.Background, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                modifier = Modifier.background(MeterColors.Caution, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }
}

@Composable
private fun History(faults: FaultUi) {
    if (faults.history.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text((if (open) "▼ " else "▶ ") + tr("履歴（{0}件）", faults.history.size), fontSize = 16.sp) }
    if (open) for (e in faults.history) HistoryRow(e)
}

@Composable
private fun HistoryRow(e: FaultEvent) {
    val what = when (e.kind) {
        FaultEventKind.READ -> tr("読み取り")
        FaultEventKind.CLEAR_ACCEPTED -> tr("消去")
        FaultEventKind.CLEAR_UNKNOWN -> tr("消去（結果不明）")
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(tr("{0} {1}", time(e.atMs), what), color = if (e.kind.isClear) MeterColors.Caution else MeterColors.Text)
        Text(codesLine(e.readout), color = MeterColors.GaugeText, fontSize = 15.sp)
    }
}

private fun codesLine(r: FaultReadout): String {
    fun line(codes: List<String>) = codes.joinToString(", ") { it.substringBefore(' ') }.ifEmpty { tr("なし") }
    val obd = r.obd ?: return tr("現在: {0} / 過去: {1}", line(r.current), line(r.stored))
    return tr("確定: {0} / 仮: {1}", line(r.stored), obd.pending?.let(::line) ?: tr("不明"))
}

/** Names every code that goes away; only a long press clears. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClearDialog(codes: Set<String>, obd: Boolean, onDismiss: () -> Unit, onClear: () -> Unit) {
    var tapped by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("故障コードを消去しますか？")) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (c in codes.sorted()) Text(c, fontWeight = FontWeight.Bold)
                Text(tr("・燃料補正などの学習値も消えます。しばらく走りの感じが変わることがあります。"))
                if (obd) Text(tr("・排出ガス関係の自己診断の進み具合も消えます。"))
                Text(tr("・故障は直りません。原因が残っていれば、また記録されます。"))
                Text(tr("・停車してエンジンを止め、イグニッションはONのままにしてください。"))
                if (tapped) Text(tr("実行するには長押ししてください"), color = MeterColors.Caution)
            }
        },
        confirmButton = {
            Box(Modifier.clip(RoundedCornerShape(24.dp)).background(MeterColors.Warn)
                .combinedClickable(role = Role.Button, onClick = { tapped = true }, onLongClick = onClear).padding(horizontal = 20.dp, vertical = 12.dp)) {
                Text(tr("消去する（長押し）"), color = MeterColors.Background, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("やめる")) } },
    )
}

/** The owner's switch for operations that change something in the car. Turning it on asks once more. */
@Composable
fun RiskySection(ui: VehicleUi, callbacks: VehicleCallbacks) {
    var asking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("危険な操作を許可"), color = MeterColors.Text, modifier = Modifier.weight(1f))
        Switch(checked = ui.faults.riskyAllowed, onCheckedChange = { if (it) asking = true else callbacks.onSetRiskyAllowed(false) })
    }
    Hint(tr("故障コードの消去が使えるようになります。"))
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(tr("危険な操作を許可しますか？")) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("・読み取り専用の例外として、故障コードと学習値を ECU から消去できるようになります。"))
                Text(tr("・消去のたびに確認します。AI や Server からは実行できません。"))
                Text(tr("・オフにするまで有効です。"))
            }
        },
        confirmButton = { TextButton(onClick = { asking = false; callbacks.onSetRiskyAllowed(true) }) { Text(tr("許可する")) } },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(tr("やめる")) } },
    )
}
