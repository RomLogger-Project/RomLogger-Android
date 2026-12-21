package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import java.util.Locale

@Composable
private fun Chip(text: String, color: Color, background: Color = MeterColors.Panel, bold: Boolean = false) {
    Text(
        text,
        color = color,
        fontSize = 13.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1,
        modifier = Modifier
            .background(background, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** Top status line: logger/run, sources, SYNTHETIC badge, sync, notes. Read-only. */
@Composable
fun StatusBar(state: MeterUiState, onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.anySynthetic) {
                Chip("SYNTHETIC / 合成データ", Color.Black, MeterColors.Synthetic, bold = true)
            }
            Chip(loggerLabel(state.loggerState), loggerColor(state.loggerState), bold = true)
            for (m in state.measurement) Chip(m.text, if (m.caution) MeterColors.Caution else MeterColors.Dim, bold = m.caution)
            state.runShortId?.let { Chip("run $it", MeterColors.Dim) }
            for (s in state.sources) {
                Chip("${channelLabel(s.channel)}:${sourceLabel(s.status)}", sourceColor(s.status))
            }
            state.recentHz?.let { Chip(String.format(Locale.ROOT, "%.1fHz", it), MeterColors.Dim) }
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
            Chip(state.presetName, MeterColors.Dim)
        }
        TextButton(onClick = onOpenSettings) { Text("設定", color = MeterColors.Text, fontSize = 16.sp) }
    }
}

@Composable
private fun Widget(d: WidgetDisplay, modifier: Modifier) {
    when (d.style) {
        WidgetStyle.ANALOG -> AnalogGauge(d, modifier)
        WidgetStyle.DIGITAL -> DigitalTile(d, modifier)
        WidgetStyle.BAR -> BarGauge(d, modifier)
    }
}

/**
 * Landscape meter. Analog gauges (rpm/boost) take the left part; numeric and bar tiles
 * fill a grid on the right. No interaction is needed while driving; the only control is
 * the settings button in the status bar. Keeps the screen on while shown.
 */
@Composable
fun MeterScreen(state: MeterUiState, onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val analogs = state.widgets.filter { it.style == WidgetStyle.ANALOG }
    val tiles = state.widgets.filter { it.style != WidgetStyle.ANALOG }
    Column(modifier.fillMaxSize().background(MeterColors.Background)) {
        StatusBar(state, onOpenSettings)
        Row(
            Modifier.weight(1f).fillMaxWidth().padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (analogs.isNotEmpty()) {
                Row(Modifier.weight(if (tiles.isEmpty()) 1f else 1.2f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (a in analogs) Widget(a, Modifier.weight(1f).fillMaxHeight())
                }
            }
            if (tiles.isNotEmpty()) {
                val cols = if (analogs.isEmpty()) 3 else 2
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (row in tiles.chunked(cols)) {
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (t in row) Widget(t, Modifier.weight(1f).fillMaxHeight())
                            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                        }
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
