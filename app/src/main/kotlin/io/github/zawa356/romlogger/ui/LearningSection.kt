package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.addon.LearningMissing
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesState
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReading
import io.github.zawa356.romlogger.core.vehicle.addon.LearningSent
import io.github.zawa356.romlogger.core.vehicle.addon.RangeText
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.learningMissingText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun stamp(pattern: String, ms: Long) = SimpleDateFormat(pattern, Locale.ROOT).format(Date(ms))
private fun time(ms: Long) = stamp("yyyy-MM-dd HH:mm", ms)
private fun number(v: Double) = if (v == 0.0) "0" else "%.2f".format(Locale.ROOT, v)

private class Cell(val text: String, val color: Color, val changed: Boolean = false)

/** Learned values of a vehicle with an add-on for them: one reading at a time, the newest first. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LearningSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks) {
    val learning = ui.learning
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = learning.readings.firstOrNull { it.id == chosen } ?: learning.readings.firstOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        learning.addonName?.let { Text(tr(it), color = MeterColors.GaugeText) }
        if (!learning.readable) Text(if (ui.definition == null) tr("定義XMLを読み込むと使えます") else tr("この定義XMLには学習値の項目がありません"), color = MeterColors.Caution)
        if (learning.registration == LearningRangesState.REFUSED) Text(tr("Web の登録内容を使えません。前に受け取った内容で読みます"), color = MeterColors.Caution)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { chosen = null; callbacks.onReadLearning() }, enabled = learning.readable && !logging && !ui.busy) { Text(tr("学習値を読む")) }
            if (shown != null) OutlinedButton(onClick = { callbacks.onSaveLearningCsv(shown.id, "learning-${stamp("yyyyMMdd-HHmm", shown.atMs)}.csv") }) { Text(tr("CSV に保存")) }
        }
        if (learning.working) Text(tr("ECU と通信中…"), color = MeterColors.Caution)
        else if (logging) Hint(tr("記録の開始時に自動で読みます。ボタンは記録を停止すると使えます。"))
        learning.message?.let { Text(it, color = MeterColors.Caution) }
        if (shown != null) Reading(shown, learning.changed[shown.id].orEmpty(), shown.id in learning.unconfirmed)
        else if (learning.readable && learning.message == null && !learning.working) Text(tr("まだ読んでいません"), color = MeterColors.GaugeText)
        if (learning.readings.size > 1) History(learning.readings, shown?.id) { chosen = it }
    }
}

@Composable
private fun Reading(r: LearningReading, changed: Set<Pair<Int, Int>>, unconfirmed: Boolean) {
    Text(tr("読み取り: {0}", time(r.atMs)) + if (r.synthetic) tr("（合成）") else "", color = MeterColors.GaugeText, fontSize = 15.sp)
    when {
        r.pending -> Text(tr("Server へ未送信"), color = MeterColors.GaugeText, fontSize = 15.sp)
        r.sent == LearningSent.REFUSED -> Text(tr("Server が受け付けませんでした"), color = MeterColors.Caution)
    }

    SectionTitle(tr("ノック学習（FLKC、度）"))
    val t = r.values.knock
    if (t == null) Missing(r.values.knockMissing)
    else {
        if (unconfirmed) Text(tr("番地は未確認です。値が正しくない可能性があります"), color = MeterColors.Caution)
        Table(tr("rpm＼負荷"), RangeText.decimals(t.load), RangeText.whole(t.rpm).mapIndexed { row, name ->
            name to t.values[row].mapIndexed { column, v ->
                Cell(number(v), if (v < 0) MeterColors.Caution else if (v > 0) MeterColors.Value else MeterColors.GaugeText, row to column in changed)
            }
        })
        if (changed.isNotEmpty()) Hint(tr("枠は前回から変わった値です。"))
    }

    SectionTitle(tr("空燃比学習（%）"))
    val af = r.values.airFuel
    if (af == null) Missing(r.values.airFuelMissing)
    else Table(if (af.airflow == null) "" else "g/s", af.airflow?.let(RangeText::decimals) ?: listOf("A", "B", "C", "D"),
        af.banks.map { b -> "#${b.bank}" to b.values.map { v -> Cell(v?.let(::number) ?: "—", if (v == null) MeterColors.Dim else MeterColors.Text) } })

    SectionTitle(tr("読み取り時の状態"))
    for (i in r.values.info) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(itemName(i.name), color = MeterColors.GaugeText, modifier = Modifier.weight(1f))
        Text(i.value?.let { number(it) + if (i.id == "E31") "" else " " + i.unit } ?: "—", color = MeterColors.Text)
    }
}

@Composable
private fun Missing(reason: LearningMissing?) = Text(learningMissingText(reason ?: LearningMissing.NO_ANSWER), color = MeterColors.Caution)

/** As wide as the screen; columns that do not fit scroll sideways beside the names of the rows. */
@Composable
private fun Table(corner: String, columns: List<String>, rows: List<Pair<String, List<Cell>>>) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val cell = maxOf(MIN_CELL, (maxWidth - ROW_NAME) / columns.size)
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().background(MeterColors.Panel, RoundedCornerShape(8.dp)).padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Name(corner, ROW_NAME)
            Row(Modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) { for (c in columns) Name(c.replace(" - ", " -\n"), cell) }
        }
        for ((name, cells) in rows) Row(verticalAlignment = Alignment.CenterVertically) {
            Name(name, ROW_NAME)
            Row(Modifier.horizontalScroll(scroll)) {
                for (c in cells) Text(c.text, color = c.color, fontSize = 15.sp, textAlign = TextAlign.Center, maxLines = 1,
                    modifier = Modifier.width(cell).padding(1.dp)
                        .then(if (c.changed) Modifier.border(1.5.dp, MeterColors.Alert, RoundedCornerShape(4.dp)) else Modifier).padding(vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun Name(text: String, width: Dp) =
    Text(text, color = MeterColors.GaugeText, fontSize = 13.sp, lineHeight = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.width(width))

private val ROW_NAME = 92.dp
private val MIN_CELL = 56.dp

@Composable
private fun History(readings: List<LearningReading>, shown: String?, choose: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text((if (open) "▼ " else "▶ ") + tr("履歴（{0}件）", readings.size), fontSize = 16.sp) }
    if (open) for (r in readings) Column(Modifier.fillMaxWidth().clickable { choose(r.id) }.padding(vertical = 6.dp)) {
        Text(time(r.atMs), color = if (r.id == shown) MeterColors.Value else MeterColors.Text)
        Text(r.values.knock?.let { tr("ノック学習の最小: {0}", number(it.lowest)) } ?: tr("ノック学習なし"), color = MeterColors.GaugeText, fontSize = 15.sp)
    }
}
