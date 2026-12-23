package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle

internal const val METER_GAUGES_TAG = "meter-gauges"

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
 * their tile and never overflow. The header height is fixed, so the gauges never move. No
 * interaction is needed while driving; the header keeps start/stop and 設定 at fixed places.
 * Keeps the screen on while shown.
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
        BoxWithConstraints(Modifier.testTag(METER_GAUGES_TAG).weight(1f).fillMaxWidth().padding(6.dp)) {
            val landscape = maxWidth >= maxHeight
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (analogs.isNotEmpty()) {
                        // The width limits a round gauge: two side by side get more of it.
                        val analogWeight = if (tiles.isEmpty()) 1f else if (analogs.size > 1) 1.6f else 1.2f
                        Row(Modifier.weight(analogWeight).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
    }
}
