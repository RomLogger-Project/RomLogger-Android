package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import java.util.Locale

/** One item of the header. [reserve]: longest usual text; its width is kept so that a changing value moves nothing. */
data class HeaderChip(
    val text: String,
    val color: Color,
    val background: Color = MeterColors.Panel,
    val bold: Boolean = false,
    val reserve: String? = null,
)

/** Header items by place, each list in order of importance (the end is cut first when space runs out). */
data class HeaderItems(
    /** What must always be readable: recording, elapsed time, unsent, sync, synthetic data, ECU link. */
    val main: List<HeaderChip>,
    /** Problems. What does not fit is counted in the header and listed in full on the details screen. */
    val cautions: List<HeaderChip>,
    /** Everything else; also listed in full on the details screen. */
    val details: List<HeaderChip>,
)

internal fun headerItems(state: MeterUiState): HeaderItems {
    val vehicle = state.vehicle
    val sync = state.sync
    val logging = state.loggerState == LoggerState.LOGGING || state.loggerState == LoggerState.STARTING
    fun caution(text: String) = HeaderChip(text, MeterColors.Caution, bold = true)
    fun failure(text: String) = HeaderChip(text, MeterColors.Warn, bold = true)
    fun detail(text: String, reserve: String? = null) = HeaderChip(text, MeterColors.Dim, reserve = reserve)
    return HeaderItems(
        main = buildList {
            add(HeaderChip(loggerLabel(state.loggerState), loggerColor(state.loggerState), bold = true, reserve = "記録エラー"))
            if (state.anySynthetic) add(HeaderChip("SYNTHETIC / 合成データ", Color.Black, MeterColors.Synthetic, bold = true))
            if (vehicle?.mode == VehicleSourceMode.SYNTHETIC_SSM) add(HeaderChip("合成SSM", Color.Black, MeterColors.Synthetic, bold = true))
            state.runElapsedMs?.let { add(HeaderChip("経過 ${elapsedText(it)}", MeterColors.Text, bold = true, reserve = "経過 0:00:00")) }
            add(HeaderChip("未送信 ${sync.pendingRecords?.toString() ?: "?"}", MeterColors.Text, reserve = "未送信 00000"))
            add(HeaderChip(syncLabel(sync.phase), syncColor(sync.phase), reserve = "同期:再試行待ち"))
            // Last: its text has no fixed length.
            vehicle?.let { add(HeaderChip("ECU接続: ${it.linkLine}", MeterColors.Text)) }
        },
        cautions = buildList {
            state.writeFailure?.let { add(failure("保存失敗: $it")) }
            sync.authError?.let { add(failure("認証エラー: $it")) }
            if (vehicle != null && !logging && vehicle.startBlockers.isNotEmpty()) {
                add(caution("開始前に必要: " + vehicle.startBlockers.joinToString("・")))
            }
            vehicle?.message?.let { add(caution(it)) }
            for (c in state.cautions) add(caution(c))
            state.lastObservedAgeMs?.takeIf { it > 5_000 }?.let { add(caution("最終受信から ${GaugeValueFormatter.ageText(it)}")) }
            for (m in state.measurement) if (m.caution) add(caution(m.text))
            if (sync.quarantined > 0) add(HeaderChip("隔離 ${sync.quarantined}", MeterColors.Caution))
            if (state.dropCount > 0) add(HeaderChip("欠落 ${state.dropCount}", MeterColors.Caution))
        },
        details = buildList {
            for (s in state.sources) {
                add(HeaderChip("${channelLabel(s.channel)}:${sourceLabel(s.status)}", sourceColor(s.status), reserve = "${channelLabel(s.channel)}:権限なし"))
            }
            for (m in state.measurement) if (!m.caution) add(detail(m.text))
            state.recentHz?.let { add(detail(String.format(Locale.ROOT, "%.1fHz", it), reserve = "000.0Hz")) }
            state.profileName?.let { add(detail("プロファイル: $it")) }
            add(detail("表示: ${state.presetName}"))
            for (n in state.notes) add(detail(n))
            state.usbAttach?.let { add(detail(it)) }
            sync.lastAckAgeMs?.let { add(detail("最終ACK ${GaugeValueFormatter.ageText(it)}前", reserve = "最終ACK 00.0s前")) }
            state.runShortId?.let { add(detail("run $it")) }
        },
    )
}

/** Where each item goes: `line to x`. Items after [positions] do not fit. */
internal data class FittedLines(val positions: List<Pair<Int, Int>>, val moreAt: Int?)

/**
 * Fills [lines] lines of [width] from left to right, in order. When not everything fits, the last
 * line keeps [moreWidth] free for the "ほかN件" mark at [FittedLines.moreAt].
 */
internal fun fitLines(itemWidths: List<Int>, width: Int, lines: Int, gap: Int, moreWidth: Int): FittedLines {
    fun fill(lastLineWidth: Int): Pair<List<Pair<Int, Int>>, Int> {
        val out = ArrayList<Pair<Int, Int>>()
        var line = 0
        var x = 0
        for (w in itemWidths) {
            while (x > 0 && x + w > (if (line == lines - 1) lastLineWidth else width) && line < lines - 1) { line++; x = 0 }
            if (x + w > (if (line == lines - 1) lastLineWidth else width)) break
            out += line to x
            x += w + gap
        }
        return out to if (line == lines - 1) x else 0
    }
    val all = fill(width)
    if (all.first.size == itemWidths.size) return FittedLines(all.first, null)
    val (positions, end) = fill((width - moreWidth - gap).coerceAtLeast(0))
    return FittedLines(positions, end)
}

@Composable
private fun ChipText(chip: HeaderChip) {
    // The hidden text keeps the width of the longest usual value.
    Box(Modifier.background(chip.background, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp)) {
        val weight = if (chip.bold) FontWeight.Bold else FontWeight.Normal
        chip.reserve?.let {
            Text(it, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = weight, maxLines = 1, modifier = Modifier.alpha(0f).clearAndSetSemantics { })
        }
        Text(chip.text, color = chip.color, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Chips on exactly [lines] lines. The height depends on [lines] and the font size only, never on the content. */
@Composable
private fun ChipLines(chips: List<HeaderChip>, lines: Int, modifier: Modifier = Modifier, moreColor: Color = MeterColors.Dim) {
    SubcomposeLayout(modifier.fillMaxWidth().clipToBounds()) { constraints ->
        val width = constraints.maxWidth
        val gap = 6.dp.roundToPx()
        val lineHeight = 24.sp.roundToPx()
        val moreWidth = subcompose("reserve") { // measured only, never shown or read out
            Box(Modifier.clearAndSetSemantics { }) { ChipText(HeaderChip("ほか00件", moreColor, bold = true)) }
        }.single().measure(Constraints()).width
        val itemMax = if (chips.size > 1) (width - moreWidth - gap).coerceAtLeast(0) else width
        val items = chips.mapIndexed { i, chip -> subcompose(i) { ChipText(chip) }.single().measure(Constraints(maxWidth = itemMax)) }
        val fitted = fitLines(items.map { it.width }, width, lines, gap, moreWidth)
        val more = fitted.moreAt?.let {
            subcompose("more") { ChipText(HeaderChip("ほか${chips.size - fitted.positions.size}件", moreColor, bold = true)) }.single().measure(Constraints())
        }
        layout(width, lineHeight * lines) {
            fitted.positions.forEachIndexed { i, (line, x) -> items[i].placeRelative(x, line * lineHeight + (lineHeight - items[i].height) / 2) }
            more?.placeRelative(fitted.moreAt, (lines - 1) * lineHeight + (lineHeight - more.height) / 2)
        }
    }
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
 * Status strip above the gauges. Its height never changes while the screen size and font size stay
 * the same: every group has a fixed number of lines, so a longer value or a new message cannot move
 * the gauges. What does not fit is counted ("ほかN件") and listed in full on the details screen.
 * The only controls are start/stop, 設定 and the details.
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
    val items = headerItems(state)
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
        val narrow = maxWidth < 600.dp
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (narrow) DetailsButton(onOpenDiagnostics, Modifier.weight(1f)) else ChipLines(items.main, lines = 2, Modifier.weight(1f))
                StartStopButton(state.loggerState, onStart, onStop)
                TextButton(onClick = onOpenSettings) { Text("設定", color = MeterColors.Text, fontSize = 18.sp, maxLines = 1) }
            }
            if (narrow) {
                ChipLines(items.main, lines = 3)
                ChipLines(items.cautions, lines = 2, moreColor = MeterColors.Caution)
                ChipLines(items.details, lines = 1)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    DetailsButton(onOpenDiagnostics)
                    Column(Modifier.weight(1f)) {
                        ChipLines(items.cautions, lines = 1, moreColor = MeterColors.Caution)
                        ChipLines(items.details, lines = 1)
                    }
                }
            }
        }
    }
}

/** S8: only this chip opens the details; a stray tap elsewhere never hides the gauges. */
@Composable
private fun DetailsButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.heightIn(min = 48.dp).clickable(onClick = onClick), contentAlignment = Alignment.CenterStart) {
        ChipText(HeaderChip("$DIAGNOSTICS_TITLE ›", MeterColors.Value, bold = true))
    }
}
