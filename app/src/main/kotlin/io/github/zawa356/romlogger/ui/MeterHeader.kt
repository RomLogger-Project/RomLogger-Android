package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import java.util.Locale

/** One line of the details screen. */
data class HeaderItem(val text: String, val color: Color, val bold: Boolean = false)

/** Everything there is to say about the run, for the details screen: problems first. The meter shows only [statusMessage]. */
internal fun headerItems(state: MeterUiState): List<HeaderItem> {
    val vehicle = state.vehicle
    val sync = state.sync
    val logging = state.loggerState == LoggerState.LOGGING || state.loggerState == LoggerState.STARTING
    fun caution(text: String) = HeaderItem(text, MeterColors.Caution, bold = true)
    fun failure(text: String) = HeaderItem(text, MeterColors.Warn, bold = true)
    fun detail(text: String) = HeaderItem(text, MeterColors.GaugeText)
    return buildList {
        state.writeFailure?.let { add(failure(tr("保存失敗: {0}", it))) }
        sync.authError?.let { add(failure(tr("認証エラー: {0}", it))) }
        if (vehicle != null && !logging && vehicle.startBlockers.isNotEmpty()) add(caution(tr("開始前に必要: ") + vehicle.startBlockers.joinToString(tr("・"))))
        vehicle?.message?.let { add(caution(it)) }
        for (c in state.cautions) add(caution(c))
        state.lastObservedAgeMs?.takeIf { it > NO_DATA_MS }?.let { add(caution(tr("最終受信から {0}", GaugeValueFormatter.ageText(it)))) }
        for (m in state.measurement) if (m.caution) add(caution(m.text))
        if (sync.quarantined > 0) add(HeaderItem(tr("隔離 {0}", sync.quarantined), MeterColors.Caution))
        if (state.dropCount > 0) add(HeaderItem(tr("欠落 {0}", state.dropCount), MeterColors.Caution))
        vehicle?.let { add(detail(tr("ECU接続: {0}", it.linkLine))) }
        for (s in state.sources) add(HeaderItem("${channelLabel(s.channel)}:${sourceLabel(s.status)}", sourceColor(s.status)))
        add(HeaderItem(syncLabel(sync.phase), syncColor(sync.phase)))
        add(detail(tr("未送信 {0}", sync.pendingRecords?.toString() ?: "?")))
        sync.lastAckAgeMs?.let { add(detail(tr("最終ACK {0}前", GaugeValueFormatter.ageText(it)))) }
        for (m in state.measurement) if (!m.caution) add(detail(m.text))
        state.recentHz?.let { add(detail(String.format(Locale.ROOT, "%.1fHz", it))) }
        state.profileName?.let { add(detail(tr("プロファイル: {0}", it))) }
        add(detail(tr("表示: {0}", state.presetName)))
        for (n in state.notes) add(detail(n))
        state.usbAttach?.let { add(detail(it)) }
        state.runShortId?.let { add(detail("run $it")) }
    }
}

private const val NO_DATA_MS = 5_000L
/** A short loss of the mobile network is not worth a warning: the records are kept and sent later. */
private const val NOT_SENT_MS = 60_000L

internal data class StatusMessage(val text: String, val color: Color)

/** The start of a message, short enough to be read at a glance; the details screen has the whole text. */
internal fun shortText(text: String): String {
    val end = listOf("（", "→", "。", " [", " (", ". ").map { text.indexOf(it) }.filter { it > 0 }.minOrNull() ?: text.length
    val first = text.take(end).trim()
    val colon = first.indexOf(": ")
    val width = first.length + first.count { it.code > 0xFF } // Japanese letters are twice as wide
    return if (width > 22 && colon > 0) first.take(colon) else first
}

/** The one thing the driver needs to know: the most important problem, or that all is well. */
internal fun statusMessage(state: MeterUiState): StatusMessage {
    val sync = state.sync
    val vehicle = state.vehicle
    val logging = state.loggerState == LoggerState.LOGGING
    val starting = state.loggerState == LoggerState.STARTING
    fun failure(text: String) = StatusMessage(text, MeterColors.Warn)
    fun caution(text: String) = StatusMessage(text, MeterColors.Caution)
    if (state.writeFailure != null) return failure(tr("記録を保存できません"))
    if (sync.authError != null) return failure(tr("Serverに接続を拒否されました"))
    if (vehicle != null && !logging && !starting && vehicle.startBlockers.isNotEmpty()) {
        val more = vehicle.startBlockers.size - 1
        return caution(tr("開始前に必要: {0}", shortText(vehicle.startBlockers.first())) + if (more > 0) tr(" ほか{0}件", more) else "")
    }
    vehicle?.message?.let { return caution(shortText(it)) }
    if (logging) {
        when (val ecu = state.sources.firstOrNull { it.channel == ChannelKind.ECU }?.status) {
            null, SourceStatus.RUNNING -> Unit
            SourceStatus.IDLE, SourceStatus.CONNECTING -> return caution(vehicle?.let { ecuLine(it.linkLine) } ?: tr("ECU 接続中"))
            else -> return caution(vehicle?.let { ecuLine(it.linkLine) } ?: "ECU ${sourceLabel(ecu)}")
        }
        state.lastObservedAgeMs?.takeIf { it > NO_DATA_MS }?.let { return caution(tr("データが届いていません")) }
    }
    if (sync.phase == SyncPhase.INCOMPATIBLE || sync.phase == SyncPhase.ERROR) return caution(tr("Serverへ送信できません"))
    if (sync.phase == SyncPhase.BACKOFF && (sync.lastAckAgeMs ?: Long.MAX_VALUE) > NOT_SENT_MS) {
        return caution(tr("送信待ち {0}件", sync.pendingRecords ?: 0))
    }
    state.cautions.firstOrNull()?.let { return caution(shortText(it)) }
    if (sync.quarantined > 0) return caution(tr("送信できない記録 {0}件", sync.quarantined))
    if (state.dropCount > 0) return caution(tr("記録の欠落 {0}件", state.dropCount))
    return when {
        starting -> caution(tr("接続中"))
        logging -> StatusMessage(tr("正常"), MeterColors.Ok)
        state.loggerState == LoggerState.ERROR -> failure(tr("記録を続けられません"))
        else -> StatusMessage(tr("準備完了"), MeterColors.GaugeText)
    }
}

private fun ecuLine(line: String): String = shortText(line).let { if (it.startsWith("ECU")) it else "ECU $it" }

/** Display presets offered on the meter, and the action that clears the peaks. */
data class DisplayMenu(
    val choices: List<Pair<String, String>>,
    val selected: String,
    val onSelect: (String) -> Unit,
    val onClearPeaks: () -> Unit,
)

private val BAR_HEIGHT = 60.dp

@Composable
private fun BarText(text: String, color: Color, size: Dp, modifier: Modifier = Modifier, family: FontFamily? = null) {
    val density = LocalDensity.current
    Text(text, modifier, color = color, fontSize = size.fixedSp(density), lineHeight = (size * LINE).fixedSp(density),
        fontWeight = FontWeight.Bold, fontFamily = family, maxLines = 1, softWrap = false)
}

/** One-tap start/stop at a fixed place in the header. */
@Composable
fun StartStopButton(loggerState: LoggerState, onStart: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val running = loggerState == LoggerState.LOGGING || loggerState == LoggerState.STARTING
    Button(
        onClick = if (running) onStop else onStart,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) MeterColors.Track else MeterColors.Ok,
            contentColor = if (running) MeterColors.Text else Color.Black,
        ),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 18.dp),
        modifier = modifier.height(48.dp),
    ) { BarText(if (running) tr("記録停止") else tr("記録開始"), if (running) MeterColors.Text else Color.Black, 20.dp) }
}

@Composable
private fun DisplayButton(name: String, menu: DisplayMenu, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.height(48.dp).clip(RoundedCornerShape(8.dp)).background(MeterColors.Track)
                .clickable(onClickLabel = tr("表示を切り替える")) { open = true }.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FitText(name, MeterColors.Text, 20.dp, Modifier.weight(1f, fill = false).width(104.dp).fillMaxHeight(), maxLines = 2, weight = FontWeight.Bold)
            BarText("▾", MeterColors.Text, 20.dp)
        }
        DropdownMenu(open, onDismissRequest = { open = false }, containerColor = MeterColors.Track) {
            for ((id, label) in menu.choices) {
                DropdownMenuItem(
                    text = { BarText(label, if (id == menu.selected) MeterColors.Value else MeterColors.Text, 22.dp) },
                    onClick = { open = false; if (id != menu.selected) menu.onSelect(id) },
                    modifier = Modifier.height(56.dp),
                )
            }
            HorizontalDivider(color = MeterColors.Dim)
            DropdownMenuItem(text = { BarText(tr("最大・最小をリセット"), MeterColors.Text, 20.dp) }, onClick = { open = false; menu.onClearPeaks() },
                modifier = Modifier.height(56.dp))
        }
    }
}

/**
 * One line above the gauges, readable from the driver's seat: recording with its time, and one message.
 * Everything else is on the details screen, one tap on the message away. Its height never changes, so the
 * gauges cannot move.
 */
@Composable
fun StatusBar(
    state: MeterUiState,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onStart: () -> Unit = {},
    onStop: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    display: DisplayMenu? = null,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val settings = @Composable {
            Box(Modifier.height(48.dp).clip(RoundedCornerShape(8.dp)).background(MeterColors.Track).clickable(onClick = onOpenSettings)
                .padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { BarText(tr("設定"), MeterColors.Text, 20.dp) }
        }
        val barModifier = Modifier.fillMaxWidth().height(BAR_HEIGHT).padding(horizontal = 6.dp)
        if (maxWidth < 700.dp) {
            Column {
                Row(barModifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    RunPart(state)
                    if (!showsSynthetic(state)) MessagePart(state, onOpenDiagnostics, Modifier.weight(1f))
                }
                // Debug mode only: the mark of synthetic data leaves no room for the message beside the time.
                if (showsSynthetic(state)) Row(barModifier, verticalAlignment = Alignment.CenterVertically) { MessagePart(state, onOpenDiagnostics, Modifier.weight(1f)) }
                Row(barModifier, Arrangement.spacedBy(8.dp, Alignment.End), Alignment.CenterVertically) {
                    display?.let { DisplayButton(state.presetName, it, Modifier.weight(1f, fill = false)) }
                    StartStopButton(state.loggerState, onStart, onStop)
                    settings()
                }
            }
        } else {
            Row(barModifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                RunPart(state)
                MessagePart(state, onOpenDiagnostics, Modifier.weight(1f).padding(start = 8.dp))
                display?.let { DisplayButton(state.presetName, it) }
                StartStopButton(state.loggerState, onStart, onStop)
                settings()
            }
        }
    }
}

@Composable
private fun RunPart(state: MeterUiState) {
    BarText(loggerLabel(state.loggerState), loggerColor(state.loggerState), 26.dp)
    state.runElapsedMs?.let { BarText(elapsedText(it), MeterColors.Text, 26.dp) }
}

private fun showsSynthetic(state: MeterUiState) = state.anySynthetic || state.vehicle?.mode == VehicleSourceMode.SYNTHETIC_SSM

/** Only this part opens the details; a stray tap on a gauge never hides the gauges. */
@Composable
private fun MessagePart(state: MeterUiState, onOpenDiagnostics: () -> Unit, modifier: Modifier) {
    val message = statusMessage(state)
    Row(modifier.fillMaxHeight().clickable(onClick = onOpenDiagnostics).semantics { contentDescription = OPEN_DIAGNOSTICS },
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (showsSynthetic(state)) {
            BarText(tr("合成データ"), Color.Black, 20.dp, Modifier.background(MeterColors.Synthetic, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp))
        }
        Column(Modifier.weight(1f)) {
            state.vehicleName?.let { FitText(it, MeterColors.Text, 18.dp, Modifier.fillMaxWidth().height(22.dp), weight = FontWeight.Bold, align = Alignment.CenterStart) }
            val height = if (state.vehicleName == null) 52.dp else 32.dp
            FitText(message.text + " ›", message.color, 26.dp, Modifier.fillMaxWidth().height(height), maxLines = 2, weight = FontWeight.Bold, align = Alignment.CenterStart)
        }
    }
}

internal val OPEN_DIAGNOSTICS: String get() = tr("{0}を開く", DIAGNOSTICS_TITLE)
