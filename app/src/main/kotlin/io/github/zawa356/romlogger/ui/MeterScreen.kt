package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.text.style.TextOverflow
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import java.util.Locale

@Composable
private fun Chip(text: String, color: Color, background: Color = MeterColors.Panel, bold: Boolean = false, modifier: Modifier = Modifier) {
    Text(
        text,
        color = color,
        fontSize = 13.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1,
        modifier = modifier
            .background(background, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** S6: one-tap start/stop at a fixed place in the header (never scrolled away). */
@Composable
fun StartStopButton(loggerState: LoggerState, onStart: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val running = loggerState == LoggerState.LOGGING || loggerState == LoggerState.STARTING
    Button(
        onClick = if (running) onStop else onStart,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) MeterColors.Warn else MeterColors.Ok,
            contentColor = Color.Black,
        ),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Text(if (running) "記録停止" else "記録開始", fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/**
 * Status strip (fixed header, wraps instead of scrolling so every item stays visible):
 * logger state, elapsed time, profile, rate, ECU/GNSS/IMU links, vehicle link, sync and
 * unsent records, remote apply result, cautions. The only controls are start/stop and 設定.
 */
@Composable
fun StatusBar(
    state: MeterUiState,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onStart: () -> Unit = {},
    onStop: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
) {
    // S8: the whole strip opens the details; pointerInput keeps every chip a separate text for accessibility.
    val open by rememberUpdatedState(onOpenDiagnostics)
    val tapStrip = Modifier.pointerInput(Unit) { detectTapGestures { open() } }
    val vehicle = state.vehicle
    val logging = state.loggerState == LoggerState.LOGGING || state.loggerState == LoggerState.STARTING
    Column(modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                Modifier.weight(1f).then(tapStrip),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (state.anySynthetic) {
                    Chip("SYNTHETIC / 合成データ", Color.Black, MeterColors.Synthetic, bold = true)
                }
                Chip(loggerLabel(state.loggerState), loggerColor(state.loggerState), bold = true)
                state.runElapsedMs?.let { Chip("経過 ${elapsedText(it)}", MeterColors.Text, bold = true) }
                state.profileName?.let { Chip("プロファイル: $it", MeterColors.Text) }
                state.recentHz?.let { Chip(String.format(Locale.ROOT, "%.1fHz", it), MeterColors.Dim) }
                for (s in state.sources) {
                    Chip("${channelLabel(s.channel)}:${sourceLabel(s.status)}", sourceColor(s.status))
                }
            }
            if (vehicle != null && !logging && vehicle.startBlockers.isNotEmpty()) {
                Text(
                    "開始前に必要: " + vehicle.startBlockers.joinToString("・"),
                    color = MeterColors.Caution, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 6.dp),
                )
            }
            StartStopButton(state.loggerState, onStart, onStop)
            TextButton(onClick = onOpenSettings) { Text("設定", color = MeterColors.Text, fontSize = 18.sp) }
        }
        FlowRow(
            Modifier.fillMaxWidth().then(tapStrip),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Chip("$DIAGNOSTICS_TITLE ›", MeterColors.Value, bold = true, modifier = Modifier.clickable(onClick = onOpenDiagnostics))
            if (vehicle != null) {
                if (vehicle.mode == VehicleSourceMode.SYNTHETIC_SSM) Chip("合成SSM", Color.Black, MeterColors.Synthetic, bold = true)
                Chip("ECU接続: ${vehicle.linkLine}", MeterColors.Text)
                vehicle.message?.let { Chip(it, MeterColors.Caution, bold = true) }
            }
            for (m in state.measurement) Chip(m.text, if (m.caution) MeterColors.Caution else MeterColors.Dim, bold = m.caution)
            state.runShortId?.let { Chip("run $it", MeterColors.Dim) }
            if (state.dropCount > 0) Chip("欠落 ${state.dropCount}", MeterColors.Caution)
            state.writeFailure?.let { Chip("保存失敗: $it", MeterColors.Warn, bold = true) }
            val sync = state.sync
            Chip(syncLabel(sync.phase), syncColor(sync.phase))
            Chip("未送信 ${sync.pendingRecords?.toString() ?: "?"}", MeterColors.Dim)
            if (sync.quarantined > 0) Chip("隔離 ${sync.quarantined}", MeterColors.Caution)
            sync.authError?.let { Chip("認証エラー: $it", MeterColors.Warn, bold = true) }
            sync.lastAckAgeMs?.let { Chip("最終ACK ${GaugeValueFormatter.ageText(it)}前", MeterColors.Dim) }
            state.usbAttach?.let { Chip(it, MeterColors.Dim) }
            for (c in state.cautions) Chip(c, MeterColors.Caution, bold = true)
            for (n in state.notes) Chip(n, MeterColors.Dim)
            Chip("表示: ${state.presetName}", MeterColors.Dim)
        }
    }
}

@Composable
private fun Widget(d: WidgetDisplay, state: MeterUiState, modifier: Modifier) {
    val missing = missingReason(d, state.sources, state.loggerState)
    when (d.style) {
        WidgetStyle.ANALOG -> AnalogGauge(d, modifier, missing)
        WidgetStyle.DIGITAL -> DigitalTile(d, modifier, missing)
        WidgetStyle.BAR -> BarGauge(d, modifier, missing)
    }
}

@Composable
private fun TileGrid(tiles: List<WidgetDisplay>, cols: Int, state: MeterUiState, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in tiles.chunked(cols)) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (t in row) Widget(t, state, Modifier.weight(1f).fillMaxHeight())
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * Meter. Landscape (head unit, e.g. 1280x720): analog gauges (rpm/boost) on the left, large
 * numeric tiles in a grid on the right. Portrait: gauges on top, tiles below. Values scale to
 * their tile and never overflow. No interaction is needed while driving; the header keeps
 * start/stop and 設定 at fixed places. Keeps the screen on while shown.
 */
@Composable
fun MeterScreen(
    state: MeterUiState,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onStart: () -> Unit = {},
    onStop: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
) {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val analogs = state.widgets.filter { it.style == WidgetStyle.ANALOG }
    val tiles = state.widgets.filter { it.style != WidgetStyle.ANALOG }
    Column(modifier.fillMaxSize().background(MeterColors.Background)) {
        StatusBar(state, onOpenSettings, onStart = onStart, onStop = onStop, onOpenDiagnostics = onOpenDiagnostics)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(6.dp)) {
            val landscape = maxWidth >= maxHeight
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (analogs.isNotEmpty()) {
                        Row(Modifier.weight(if (tiles.isEmpty()) 1f else 1.2f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (a in analogs) Widget(a, state, Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                    if (tiles.isNotEmpty()) {
                        TileGrid(tiles, if (analogs.isEmpty()) 3 else 2, state, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (analogs.isNotEmpty()) {
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (a in analogs) Widget(a, state, Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                    if (tiles.isNotEmpty()) {
                        TileGrid(tiles, 2, state, Modifier.weight(if (analogs.isEmpty()) 1f else 1.4f).fillMaxWidth())
                    }
                }
            }
        }
        state.lastObservedAgeMs?.let {
            if (it > 5_000) {
                Text(
                    "最終受信から ${GaugeValueFormatter.ageText(it)}",
                    color = MeterColors.Caution, fontSize = 13.sp, modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
                )
            }
        }
    }
}
