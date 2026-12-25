package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle

internal const val METER_GAUGES_TAG = "meter-gauges"
private val GAP = 6.dp

/** Rows and columns of one group of tiles. */
internal data class GridShape(val rows: Int, val cols: Int)

/** Places [n] round gauges in [width] x [height] so that the circles are as large as possible. */
internal fun analogShape(n: Int, width: Float, height: Float): GridShape =
    (1..n).map { rows -> GridShape(rows, (n + rows - 1) / rows) }.maxBy { minOf(height / it.rows, width / it.cols) }

/**
 * Places [n] number tiles in [width] x [height]: the arrangement with the largest text. A number needs about
 * 3.6 times its own height as width (five digits and a unit) and has a little less than half of its tile's height.
 */
internal fun tileShape(n: Int, width: Float, height: Float): GridShape =
    (1..n).map { cols -> GridShape((n + cols - 1) / cols, cols) }
        .maxBy { minOf(width / it.cols / 3.6f, height / it.rows * 0.44f) - 0.001f * (it.rows * it.cols - n) }

/** Part of the width that round gauges may take beside number tiles. */
private const val ANALOG_SHARE = 0.38f

@Composable
private fun Widget(d: WidgetDisplay, state: MeterUiState, modifier: Modifier) {
    val missing = missingReason(d, state.sources, state.loggerState)
    val tagged = modifier.testTag(d.parameterId)
    when (d.style) {
        WidgetStyle.ANALOG -> AnalogGauge(d, tagged, missing)
        WidgetStyle.DIGITAL -> DigitalTile(d, tagged, missing)
        WidgetStyle.BAR -> BarGauge(d, tagged, missing)
    }
}

/** The tiles of a last row that is not full share its width, so that no place stays empty. */
@Composable
private fun TileGrid(tiles: List<WidgetDisplay>, shape: GridShape, state: MeterUiState, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(GAP)) {
        for (row in tiles.chunked(shape.cols)) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                for (t in row) Widget(t, state, Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

/**
 * Meter: one status line, below it round gauges on the left and tiles on the right (portrait: gauges on
 * top). The arrangement follows from the number of items and the size of the screen. Every text is measured
 * and shrunk to its place, and the header height is fixed, so the gauges never move. No interaction is
 * needed while driving. Keeps the screen on while shown.
 */
@Composable
fun MeterScreen(
    state: MeterUiState,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onStart: () -> Unit = {},
    onStop: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    display: DisplayMenu? = null,
) {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val analogs = state.widgets.filter { it.style == WidgetStyle.ANALOG }
    val tiles = state.widgets.filter { it.style != WidgetStyle.ANALOG }
    Column(modifier.fillMaxSize().background(MeterColors.Background)) {
        StatusBar(state, onOpenSettings, onStart = onStart, onStop = onStop, onOpenDiagnostics = onOpenDiagnostics, display = display)
        BoxWithConstraints(Modifier.testTag(METER_GAUGES_TAG).weight(1f).fillMaxWidth().padding(start = GAP, end = GAP, bottom = GAP)) {
            val w = maxWidth.value
            val h = maxHeight.value
            if (w >= h) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    var left = w
                    if (analogs.isNotEmpty()) {
                        val room = if (tiles.isEmpty()) w else w * ANALOG_SHARE
                        val shape = analogShape(analogs.size, room, h)
                        // No wider than the circles need: the tiles get the rest.
                        val used = if (tiles.isEmpty()) w else minOf(room, h / shape.rows * shape.cols)
                        TileGrid(analogs, shape, state, Modifier.width(used.dp).fillMaxHeight())
                        left -= used + GAP.value
                    }
                    if (tiles.isNotEmpty()) TileGrid(tiles, tileShape(tiles.size, left, h), state, Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(GAP)) {
                    val top = if (tiles.isEmpty()) h else h * 0.42f
                    if (analogs.isNotEmpty()) TileGrid(analogs, analogShape(analogs.size, w, top), state, Modifier.height(top.dp).fillMaxWidth())
                    val rest = if (analogs.isEmpty()) h else h - top - GAP.value
                    if (tiles.isNotEmpty()) TileGrid(tiles, tileShape(tiles.size, w, rest), state, Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}
