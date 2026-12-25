package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WarningLevel
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.Provenance
import kotlin.math.cos
import kotlin.math.sin

private const val START_ANGLE = 135f
private const val SWEEP = 270f
private val TileShape = RoundedCornerShape(8.dp)
/** Text height that the last line of a tile keeps where the tile allows it. */
private val SMALLEST_NOTE = 12.dp

/** Shown only for a current value: an old one says nothing about now. */
private fun alerts(display: WidgetDisplay) = display.freshness == Freshness.FRESH && display.warning != WarningLevel.NONE

private fun Modifier.tile(display: WidgetDisplay): Modifier = clip(TileShape).background(MeterColors.Panel)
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
 * Characters to keep room for, so that the size of a number does not change with its digits: those of the
 * scale's ends, or the longest value seen when the item has no scale.
 */
@Composable
private fun reservedChars(display: WidgetDisplay): Int {
    var seen by remember(display.parameterId, display.min, display.max) { mutableIntStateOf(0) }
    if (display.value == null) return display.text.length
    val decimals = display.text.substringAfter('.', "").length
    val ends = maxOf(GaugeValueFormatter.format(display.min, decimals).length, GaugeValueFormatter.format(display.max, decimals).length)
    val now = maxOf(display.text.length, if (ends <= MAX_SCALE_CHARS) ends else 4)
    if (now > seen) seen = now
    return maxOf(now, seen)
}
private const val MAX_SCALE_CHARS = 7

/** The number, with its unit to the right, as large as fits. */
@Composable
private fun ValueText(display: WidgetDisplay, modifier: Modifier, largest: Dp, align: Alignment, unit: Boolean) {
    BoxWithConstraints(modifier, contentAlignment = align) {
        val family = if (display.value == null) null else FontFamily.Monospace
        val template = if (display.value == null) display.text else "8".repeat(reservedChars(display))
        val shownUnit = display.unit.takeIf { unit && it.isNotEmpty() && display.value != null }
        val unitEms = shownUnit?.let { textEms(it) * UNIT_PART + 0.12f } ?: 0f
        val place = textSize(template, FontWeight.Bold, family)
        val fit = minOf(maxWidth / (place.width + unitEms) * SPARE, maxHeight / maxOf(place.height, LINE) * SPARE, largest)
        val size = if (display.value == null) minOf(fit, largest * 0.4f) else fit
        val density = LocalDensity.current
        Row {
            Text(display.text, Modifier.alignByBaseline(), color = valueColor(display), fontSize = size.fixedSp(density), lineHeight = (size * LINE).fixedSp(density),
                fontWeight = FontWeight.Bold, fontFamily = family, maxLines = 1, softWrap = false, style = ScaledText)
            if (shownUnit != null) {
                Text(shownUnit, Modifier.alignByBaseline().padding(start = size * 0.1f), color = MeterColors.GaugeText,
                    fontSize = (size * UNIT_PART).fixedSp(density), lineHeight = (size * UNIT_PART * LINE).fixedSp(density), maxLines = 1, softWrap = false, style = ScaledText)
            }
        }
    }
}
private const val UNIT_PART = 0.32f

/** Fractions of a gauge's square, shared by the drawing and the texts so that they never overlap. */
internal object GaugeGeometry {
    const val STROKE = 0.05f
    const val OUTER_RADIUS = 0.5f - STROKE / 2f
    /** The needle covers only the outer part of the dial; the texts have the inner circle for themselves. */
    const val NEEDLE_FROM = 0.37f
    const val NEEDLE_TO = 0.49f
    const val TICK_FROM = 0.41f
    const val TICK_TO = OUTER_RADIUS - STROKE / 2f
    /** The two scale ends stand below the ends of the arc, inside its open bottom. */
    const val SCALE_WIDTH = 0.56f
    const val TICKS = 10
}

/** A place inside the square of a round gauge, in fractions of its side. */
private fun Modifier.slot(side: Dp, top: Float, bottom: Float, width: Float) =
    offset(x = side * ((1f - width) / 2f), y = side * top).size(side * width, side * (bottom - top))

/**
 * Analog arc gauge (270°), lit red on black with a white value. White marks stay on the arc at the largest
 * (thick) and the smallest (thin) value of the run. Drawing objects are created in drawWithCache (rebuilt
 * only on size change); per-frame work is a few arcs and lines.
 */
@Composable
fun AnalogGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    val fraction = display.fraction
    val warnHighFraction = display.warnHigh?.let { GaugeValueFormatter.fraction(it, display.min, display.max) }
    val warnLowFraction = display.warnLow?.let { GaugeValueFormatter.fraction(it, display.min, display.max) }
    val lit = if (display.freshness == Freshness.STALE) MeterColors.Dim else MeterColors.Gauge
    BoxWithConstraints(
        modifier
            .tile(display)
            .padding(8.dp)
            .drawWithCache {
                val side = size.minDimension
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = side * GaugeGeometry.OUTER_RADIUS
                val topLeft = Offset(center.x - radius, center.y - radius)
                val arcSize = Size(radius * 2f, radius * 2f)
                val stroke = Stroke(width = side * GaugeGeometry.STROKE, cap = StrokeCap.Butt)
                val limit = Stroke(width = side * GaugeGeometry.STROKE * 0.35f, cap = StrokeCap.Butt)
                fun at(part: Float, r: Float): Offset {
                    val rad = Math.toRadians((START_ANGLE + SWEEP * part).toDouble())
                    return Offset(center.x + side * r * cos(rad).toFloat(), center.y + side * r * sin(rad).toFloat())
                }
                val ticks = List(GaugeGeometry.TICKS + 1) { i ->
                    val part = i / GaugeGeometry.TICKS.toFloat()
                    val from = if (i % 5 == 0) GaugeGeometry.TICK_FROM else (GaugeGeometry.TICK_FROM + GaugeGeometry.TICK_TO) / 2f
                    at(part, from) to at(part, GaugeGeometry.TICK_TO)
                }
                onDrawBehind {
                    drawArc(MeterColors.GaugeTrack, START_ANGLE, SWEEP, false, topLeft, arcSize, style = stroke)
                    if (fraction != null) drawArc(lit.copy(alpha = 0.55f), START_ANGLE, SWEEP * fraction, false, topLeft, arcSize, style = stroke)
                    // Limits as a thin yellow line, visible on the unlit and the lit part.
                    if (warnHighFraction != null) {
                        drawArc(MeterColors.Alert, START_ANGLE + SWEEP * warnHighFraction,
                            SWEEP * (1f - warnHighFraction), false, topLeft, arcSize, style = limit)
                    }
                    if (warnLowFraction != null) {
                        drawArc(MeterColors.Alert, START_ANGLE, SWEEP * warnLowFraction, false, topLeft, arcSize, style = limit)
                    }
                    for ((from, to) in ticks) drawLine(MeterColors.GaugeScale, from, to, strokeWidth = side * 0.013f)
                    display.peakLow?.let {
                        drawLine(MeterColors.GaugeText, at(it.fraction, GaugeGeometry.TICK_FROM), at(it.fraction, 0.5f), strokeWidth = side * 0.012f)
                    }
                    display.peakHigh?.let {
                        drawLine(MeterColors.Text, at(it.fraction, GaugeGeometry.TICK_FROM), at(it.fraction, 0.5f), strokeWidth = side * 0.024f)
                    }
                    if (fraction != null) {
                        drawLine(lit, at(fraction, GaugeGeometry.NEEDLE_FROM), at(fraction, GaugeGeometry.NEEDLE_TO),
                            strokeWidth = side * 0.022f, cap = StrokeCap.Round)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val side = minOf(maxWidth, maxHeight)
        val note = note(display, missing)
        val peaks = peakText(display)
        Box(Modifier.size(side)) {
            FitText(display.label, MeterColors.Text, 56.dp, Modifier.slot(side, 0.17f, 0.31f, 0.50f), maxLines = 2, weight = FontWeight.Medium)
            ValueText(display, Modifier.slot(side, 0.31f, 0.57f, 0.68f), 140.dp, Alignment.Center, unit = false)
            FitText(display.unit, MeterColors.GaugeText, 28.dp, Modifier.slot(side, 0.57f, 0.65f, 0.4f))
            if (peaks != null) FitText(peaks, MeterColors.Text, 26.dp, Modifier.slot(side, 0.655f, 0.76f, 0.70f))
            if (note != null) FitText(note.text, note.color, 26.dp, Modifier.slot(side, 0.76f, 0.85f, 0.56f), weight = FontWeight.Bold)
            Row(Modifier.slot(side, 0.88f, 0.96f, GaugeGeometry.SCALE_WIDTH), horizontalArrangement = Arrangement.SpaceBetween) {
                val density = LocalDensity.current
                val ends = listOf(display.min, display.max).map { GaugeValueFormatter.format(it, 0) }
                val size = minOf(side * GaugeGeometry.SCALE_WIDTH * 0.45f / ends.maxOf { it.length }.coerceAtLeast(5) / 0.62f, side * 0.06f, 24.dp)
                for (e in ends) Text(e, color = MeterColors.GaugeText, fontSize = size.fixedSp(density), lineHeight = (size * LINE).fixedSp(density), maxLines = 1, softWrap = false, style = ScaledText)
            }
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

/** Horizontal bar; for ranges crossing zero the fill starts at zero. The peaks are marked on the bar. */
@Composable
fun BarGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    val fraction = display.fraction
    val origin = if (display.min < 0.0 && display.max > 0.0) {
        GaugeValueFormatter.fraction(0.0, display.min, display.max)
    } else 0f
    val fill = valueColor(display).let { if (it == MeterColors.Text) MeterColors.Gauge else it }
    BoxWithConstraints(modifier.tile(display).padding(horizontal = 12.dp, vertical = 6.dp)) {
        val h = maxHeight
        val w = maxWidth
        val footer = footerHeight(h)
        val bar = (h * 0.16f).coerceIn(6.dp, 36.dp)
        val gap = h * 0.05f
        val texts = h - footer - bar - gap * 2
        // Wide and low: name and value side by side; otherwise the name stands above the value.
        if (w >= texts * 3.2f) {
            FitText(display.label, MeterColors.Text, 44.dp, Modifier.size(w * 0.44f, texts), maxLines = 2, weight = FontWeight.Medium, align = Alignment.CenterStart)
            ValueText(display, Modifier.offset(x = w * 0.46f).size(w * 0.54f, texts), 120.dp, Alignment.CenterEnd, unit = true)
        } else {
            FitText(display.label, MeterColors.Text, 44.dp, Modifier.fillMaxWidth().height(texts * 0.38f), maxLines = 2, weight = FontWeight.Medium, align = Alignment.CenterStart)
            ValueText(display, Modifier.offset(y = texts * 0.38f).fillMaxWidth().height(texts * 0.62f), 140.dp, Alignment.CenterStart, unit = true)
        }
        Box(
            Modifier.offset(y = texts + gap).fillMaxWidth().height(bar).clip(RoundedCornerShape(4.dp)).background(MeterColors.GaugeTrack)
                .drawWithCache {
                    onDrawBehind {
                        if (fraction != null) {
                            val a = minOf(origin, fraction) * size.width
                            val b = maxOf(origin, fraction) * size.width
                            drawRect(fill, topLeft = Offset(a, 0f), size = Size(maxOf(b - a, 2f), size.height))
                        }
                        fun mark(at: Float, color: Color, width: Dp) =
                            drawRect(color, topLeft = Offset((at * size.width - width.toPx() / 2f).coerceIn(0f, size.width - width.toPx()), 0f), size = Size(width.toPx(), size.height))
                        display.peakLow?.let { mark(it.fraction, MeterColors.GaugeText, 2.dp) }
                        display.peakHigh?.let { mark(it.fraction, MeterColors.Text, 4.dp) }
                    }
                },
        )
        Footer(display, missing, footer)
    }
}
