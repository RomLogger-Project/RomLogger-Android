package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.diagnostics.ConnectionDiagnostics
import io.github.zawa356.romlogger.core.diagnostics.DiagStage
import io.github.zawa356.romlogger.core.diagnostics.DiagStatus
import io.github.zawa356.romlogger.core.diagnostics.DiagnosticsText
import io.github.zawa356.romlogger.core.diagnostics.LastRun
import io.github.zawa356.romlogger.core.diagnostics.RunSummaryText
import io.github.zawa356.romlogger.core.i18n.tr

internal val DIAGNOSTICS_TITLE: String get() = tr("接続診断・記録結果")

/** S8: everything the details screen shows (pure data, read by app/diagnostics/DiagnosticsSource). */
data class DiagnosticsUi(
    val connection: ConnectionDiagnostics,
    val recording: Boolean,
    /** Null while recording (the current run has no result yet) or not read yet. */
    val lastRun: LastRun?,
    val devicePending: Long?,
    /** Text offered for sharing; null while recording. */
    val shareText: String?,
)

/**
 * S8: connection stages with the next safe step, and the result of the last run. Display only: opening
 * or refreshing it changes nothing. The only action is sharing a text the user has previewed.
 */
@Composable
fun DiagnosticsScreen(
    ui: DiagnosticsUi?,
    onBack: () -> Unit,
    onShare: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Everything about the run; the meter shows only the most important message. */
    header: List<HeaderItem>? = null,
) {
    // The previewed text is what gets shared, also when the state behind the dialog moves on.
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    // Like the meter: the display stays on while recording.
    val view = LocalView.current
    val recording = ui?.recording == true
    DisposableEffect(view, recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }
    Column(modifier.fillMaxSize().background(MeterColors.Background).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(tr("← メーター"), fontSize = 16.sp) }
            Text(DIAGNOSTICS_TITLE, Modifier.weight(1f), color = MeterColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Button(onClick = { preview = ui?.shareText }, enabled = ui?.shareText != null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("診断テキストを確認"))
            }
        }
        if (ui == null) {
            Text(tr("読み込み中…"), color = MeterColors.Dim)
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                if (maxWidth >= maxHeight) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        ConnectionPart(ui, header, Modifier.weight(1.1f).fillMaxHeight().verticalScroll(rememberScrollState()))
                        LastRunPart(ui, Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()))
                    }
                } else {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        ConnectionPart(ui, header)
                        LastRunPart(ui)
                    }
                }
            }
        }
    }
    preview?.let { text ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(tr("共有する内容の確認")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr("下へスクロールして全文を確認してください。"), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(text, Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), fontSize = 13.sp)
                }
            },
            confirmButton = { TextButton(onClick = { preview = null; onShare(text) }) { Text(tr("共有先を選ぶ")) } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text(tr("閉じる")) } },
        )
    }
}

@Composable
private fun Heading(text: String) = Text(text, color = MeterColors.Value, fontSize = 16.sp, fontWeight = FontWeight.Bold)

@Composable
private fun ConnectionPart(ui: DiagnosticsUi, header: List<HeaderItem>?, modifier: Modifier = Modifier) {
    val d = ui.connection
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Heading(tr("現在の接続状況") + if (d.synthetic) tr("（合成データ）") else "")
        val blocked = d.firstBlocked
        Column(
            Modifier.fillMaxWidth().background(MeterColors.Panel, RoundedCornerShape(6.dp)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(DiagnosticsText.headline(d, ui.recording), color = blocked?.let { stageColor(it.status) } ?: MeterColors.Text,
                fontSize = 16.sp, fontWeight = FontWeight.Bold)
            blocked?.issue?.let { Text(tr("次の操作: {0}", DiagnosticsText.action(it)), color = MeterColors.Text, fontSize = 15.sp) }
        }
        for (s in d.stages) StageRow(s)
        Text(tr("Server未登録や圏外でも、記録は端末内に保存されます。"), color = MeterColors.Dim, fontSize = 13.sp)
        if (header != null) {
            Heading(tr("詳細"))
            for (c in header) {
                Text(c.text, color = c.color, fontSize = 14.sp, fontWeight = if (c.bold) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun StageRow(s: DiagStage) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(DiagnosticsText.stageLabel(s.id), Modifier.width(96.dp), color = MeterColors.Text, fontSize = 15.sp)
        Text(DiagnosticsText.statusLabel(s.status), Modifier.width(56.dp), color = stageColor(s.status), fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(s.issue?.let { DiagnosticsText.issueText(it) } ?: "", Modifier.weight(1f), color = MeterColors.Dim, fontSize = 14.sp)
    }
}

@Composable
private fun LastRunPart(ui: DiagnosticsUi, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Heading(tr("直近の記録の結果"))
        val run = ui.lastRun
        when {
            ui.recording -> Text(tr("記録中です。停止すると、この記録の結果を表示します。"), color = MeterColors.Text, fontSize = 15.sp)
            run == null -> Text(tr("読み込み中…"), color = MeterColors.Dim)
            else -> for ((label, value) in RunSummaryText.lines(run, ui.devicePending)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, Modifier.width(150.dp), color = MeterColors.Dim, fontSize = 14.sp)
                    Text(value, Modifier.weight(1f), color = MeterColors.Text, fontSize = 15.sp)
                }
            }
        }
    }
}

private fun stageColor(s: DiagStatus): Color = when (s) {
    DiagStatus.OK -> MeterColors.Ok
    DiagStatus.FAILED -> MeterColors.Warn
    DiagStatus.WAITING -> MeterColors.Caution
    DiagStatus.NOT_RUN -> MeterColors.Text
    DiagStatus.NOT_APPLICABLE -> MeterColors.Dim
}
