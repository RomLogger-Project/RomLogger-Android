package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WarningLevel
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.Provenance

private val PANEL = Brush.verticalGradient(0f to Color(0xFF1A1F25), 0.12f to Color(0xFF12161A), 1f to Color(0xFF0A0C0E))
private val TileShape = RoundedCornerShape(8.dp)
/** Text height that the last line of a tile keeps where the tile allows it. */
private val SMALLEST_NOTE = 12.dp

/** Shown only for a current value: an old one says nothing about now. */
private fun alerts(display: WidgetDisplay) = display.freshness == Freshness.FRESH && display.warning != WarningLevel.NONE

private fun Modifier.tile(display: WidgetDisplay): Modifier = clip(TileShape)
    .background(PANEL)
    .then(if (alerts(display)) Modifier.border(3.dp, MeterColors.Alert, TileShape) else Modifier)

private class Note(val text: String, val color: Color)

/**
 * What is unusual about a value: outside its limits (as text, because every gauge is red already), old,
 * missing with the reason, or synthetic. A normal measured value has no note.
 */
private fun note(display: WidgetDisplay, missing: String?): Note? {
    val age = display.ageMs
    val synthetic = if (display.provenance == Provenance.SYNTHETIC) tr("合成") else null
    return when {
        missing != null -> Note(missing, MeterColors.Caution)
        display.freshness == Freshness.STALE && age != null ->
            Note(listOfNotNull(synthetic, tr("古い {0}", GaugeValueFormatter.ageText(age))).joinToString(" "), MeterColors.Caution)
        alerts(display) ->
            Note(listOfNotNull(synthetic, if (display.warning == WarningLevel.HIGH) tr("▲ 上限") else tr("▼ 下限")).joinToString(" "), MeterColors.Alert)
        synthetic != null -> Note(synthetic, MeterColors.Synthetic)
        else -> null
    }
}

private fun peakText(display: WidgetDisplay): String? {
    val low = display.peakLow ?: return null
    val high = display.peakHigh ?: return null
    return tr("最小 {0}  最大 {1}", low.text, high.text)
}

/**
 * A text as wide as the number may become, so that its size does not change with its digits: the longer end of
 * the scale, or the longest value seen when the item has no scale.
 */
@Composable
private fun widestValue(display: WidgetDisplay): String {
    var seen by remember(display.parameterId, display.min, display.max) { mutableStateOf("") }
    if (display.value == null) return display.text
    val decimals = display.text.substringAfter('.', "").length
    val end = listOf(display.min, display.max).map { GaugeValueFormatter.format(it, decimals) }.maxBy { it.length }
    val widest = listOf(seen, display.text, if (end.length <= MAX_SCALE_CHARS) end else "0000").maxBy { it.length }
    if (widest.length > seen.length) seen = widest
    return widest.map { if (it.isDigit()) '8' else it }.joinToString("")
}
private const val MAX_SCALE_CHARS = 7

/** The number, with its unit to the right, as large as fits. */
@Composable
private fun ValueText(display: WidgetDisplay, modifier: Modifier, largest: Dp, align: Alignment, unit: Boolean) {
    BoxWithConstraints(modifier, contentAlignment = align) {
        val style = if (display.value == null) ScaledText.copy(fontWeight = FontWeight.Medium) else MeterDigits
        val template = widestValue(display)
        val shownUnit = display.unit.takeIf { unit && it.isNotEmpty() && display.value != null }
        val unitEms = shownUnit?.let { textEms(it) * UNIT_PART + 0.12f } ?: 0f
        val place = textSize(template, style)
        val fit = minOf(maxWidth / (place.width + unitEms) * SPARE, maxHeight / maxOf(place.height, LINE) * SPARE, largest)
        val size = if (display.value == null) minOf(fit, largest * 0.4f) else fit
        val density = LocalDensity.current
        Row {
            Text(display.text, Modifier.alignByBaseline(), color = valueColor(display), fontSize = size.fixedSp(density), lineHeight = (size * LINE).fixedSp(density),
                maxLines = 1, softWrap = false, style = style)
            if (shownUnit != null) {
                Text(shownUnit, Modifier.alignByBaseline().padding(start = size * 0.1f), color = MeterColors.GaugeText,
                    fontSize = (size * UNIT_PART).fixedSp(density), lineHeight = (size * UNIT_PART * LINE).fixedSp(density), maxLines = 1, softWrap = false, style = ScaledText)
            }
        }
    }
}
private const val UNIT_PART = 0.32f

/** Colour of needle and bar: temperatures by their range, others red. A bar outside its limits is yellow; a dial shows them on its scale. */
private fun litColor(d: WidgetDisplay): Color {
    if (d.freshness != Freshness.FRESH) return MeterColors.Dim
    val v = d.value ?: return MeterColors.Dim
    HeatRange.of(d)?.let { return it.colorAt(v) }
    return if (alerts(d) && d.style != WidgetStyle.ANALOG) MeterColors.Alert else MeterColors.Gauge
}

/** A place inside the square of a round gauge, in fractions of its side. */
private fun Modifier.slot(side: Dp, top: Float, bottom: Float, width: Float) =
    offset(x = side * ((1f - width) / 2f), y = side * top).size(side * width, side * (bottom - top))

/**
 * Round gauge with the number in its open middle: a thin arc of light from above, fine marks, and a needle of
 * which only the outer part is seen, with a trail of light behind it. Marks stay at the smallest and the largest
 * value of the run. Something unusual about the value takes their line.
 */
@Composable
fun AnalogGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    BoxWithConstraints(modifier.tile(display).padding(4.dp), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight)
        val note = note(display, missing)
        val peaks = peakText(display)
        Box(Modifier.size(side)) {
            DialFace(display.min, display.max, display.warnLow, display.warnHigh, Modifier.fillMaxSize())
            DialNeedle(display.fraction, origin(display), display.peakLow?.fraction, display.peakHigh?.fraction, litColor(display), Modifier.fillMaxSize())
            FitText(display.label, MeterColors.GaugeText, 44.dp, Modifier.slot(side, 0.255f, 0.377f, 0.42f), maxLines = 2, weight = FontWeight.Medium)
            // The empty parts of its line may lie under the name and the unit, its digits do not reach them.
            ValueText(display, Modifier.slot(side, 0.315f, 0.705f, 0.51f), 200.dp, Alignment.Center, unit = false)
            FitText(display.unit, MeterColors.GaugeText, 30.dp, Modifier.slot(side, 0.645f, 0.715f, 0.36f))
            val last = Modifier.slot(side, 0.838f, 0.925f, 0.50f)
            if (note != null) FitText(note.text, note.color, 30.dp, last, weight = FontWeight.Bold)
            else if (peaks != null) FitText(peaks, MeterColors.GaugeText, 28.dp, last)
        }
    }
}

/** The last line of a tile: what is unusual first, then the smallest and largest value. */
@Composable
private fun BoxScope.Footer(display: WidgetDisplay, missing: String?, height: Dp) {
    val note = note(display, missing)
    // On a very small tile the note has the line for itself.
    val peaks = if (note != null && height < SMALLEST_NOTE * LINE) null else peakText(display)
    Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val noteEms = note?.let { textEms(it.text, FontWeight.Bold) } ?: 0f
        val peakEms = peaks?.let { textEms(it) } ?: 0f
        // Side by side both have the same size: widths in proportion to their lengths.
        if (note != null) FitText(note.text, note.color, 26.dp, Modifier.weight(noteEms.coerceAtLeast(0.1f), fill = true).height(height),
            weight = FontWeight.Bold, align = Alignment.CenterStart)
        if (peaks != null) FitText(peaks, MeterColors.GaugeText, 26.dp, Modifier.weight(peakEms.coerceAtLeast(0.1f), fill = true).height(height),
            align = Alignment.CenterStart)
    }
}

/** Large numeric tile (IAM, knock, coolant...): name, value and one line with peaks, each in its own fixed part of the height. */
@Composable
fun DigitalTile(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    BoxWithConstraints(modifier.tile(display).padding(horizontal = 12.dp, vertical = 6.dp)) {
        val h = maxHeight
        val footer = footerHeight(h)
        val name = h * 0.27f
        FitText(display.label, MeterColors.Text, 44.dp, Modifier.fillMaxWidth().height(name), maxLines = 2, weight = FontWeight.Medium, align = Alignment.CenterStart)
        ValueText(display, Modifier.offset(y = name).fillMaxWidth().height(h - name - footer), 170.dp, Alignment.CenterStart, unit = true)
        Footer(display, missing, footer)
    }
}

/** Never left out: an old, missing or synthetic value must stay recognisable on the smallest tile. */
private fun footerHeight(tile: Dp): Dp = (tile * 0.17f).coerceIn(minOf(SMALLEST_NOTE * LINE, tile * 0.24f), 32.dp)

/** Name and number above a horizontal bar that starts at the neutral value of the item. The peaks are marked on the bar. */
@Composable
fun BarGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    BoxWithConstraints(modifier.tile(display).padding(horizontal = 12.dp, vertical = 6.dp)) {
        val h = maxHeight
        val w = maxWidth
        val footer = footerHeight(h)
        // Numbers on the scale where the tile has room for readable ones.
        val numbers = (h * 0.055f).coerceAtMost(26.dp).takeIf { it >= 14.dp && display.parameterId != "ecu.iam" } ?: 0.dp
        val bar = (h * 0.20f).coerceIn(8.dp, 44.dp) + numbers
        val gap = h * 0.04f
        val texts = h - footer - bar - gap * 2
        // Wide and low: name and value side by side; otherwise the name stands above the value.
        if (w >= texts * 3.2f) {
            FitText(display.label, MeterColors.Text, 44.dp, Modifier.size(w * 0.44f, texts), maxLines = 2, weight = FontWeight.Medium, align = Alignment.CenterStart)
            ValueText(display, Modifier.offset(x = w * 0.46f).size(w * 0.54f, texts), 120.dp, Alignment.CenterEnd, unit = true)
        } else {
            FitText(display.label, MeterColors.Text, 44.dp, Modifier.fillMaxWidth().height(texts * 0.38f), maxLines = 2, weight = FontWeight.Medium, align = Alignment.CenterStart)
            ValueText(display, Modifier.offset(y = texts * 0.38f).fillMaxWidth().height(texts * 0.62f), 140.dp, Alignment.CenterStart, unit = true)
        }
        ScaleBar(display, litColor(display), numbers, Modifier.offset(y = texts + gap).fillMaxWidth().height(bar))
        Footer(display, missing, footer)
    }
}
