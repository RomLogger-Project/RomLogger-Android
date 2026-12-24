package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WarningLevel
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.model.Provenance
import kotlin.math.cos
import kotlin.math.sin

private const val START_ANGLE = 135f
private const val SWEEP = 270f
/** Line height of one line of text, in font sizes. */
private const val LINE = 1.2f
/** Kept free next to the name of a tile, so that an alert does not move or shrink the name. */
private val ALERT_WIDTH = 74.dp
private val TileShape = RoundedCornerShape(8.dp)

/**
 * S6: largest font that fits [text] on one line in [maxWidth] x [maxHeight] (capped at [largest]),
 * so values stay big on a wide head unit and never overflow a small portrait tile.
 */
@Composable
internal fun fitTextSize(text: String, maxWidth: Dp, maxHeight: Dp, largest: Dp): TextUnit {
    val ems = text.sumOf { if (it.code < 128) 0.62 else 1.0 }.coerceAtLeast(2.0).toFloat()
    val size = minOf(maxWidth.value / ems, maxHeight.value, largest.value).coerceAtLeast(12f)
    return with(LocalDensity.current) { size.dp.toSp() }
}

/**
 * What a gauge shows, readable from the driver's seat: the name grows with its tile. The line is as high as
 * the letters (the theme's fixed line height is that of a paragraph).
 */
@Composable
private fun GaugeName(text: String, maxWidth: Dp, size: TextUnit) {
    Text(text, color = MeterColors.Text, fontSize = size, lineHeight = size * LINE, fontWeight = FontWeight.Medium,
        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = maxWidth))
}

@Composable
private fun TextUnit.asDp(): Dp = with(LocalDensity.current) { toDp() }

/**
 * Small provenance/freshness line shown under every value: 合成 / 実測 / 古い, and for a
 * missing value the reason ([missing], e.g. "欠測: ECU非対応"). A missing value is never 0.
 */
@Composable
fun ValueBadges(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        when (display.provenance) {
            Provenance.SYNTHETIC -> Text("合成", color = MeterColors.Synthetic, fontSize = 14.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold)
            Provenance.MEASURED -> Text("実測", color = MeterColors.Ok, fontSize = 14.sp, lineHeight = 17.sp)
            null -> Unit
        }
        val age = display.ageMs
        if (display.freshness == Freshness.STALE && age != null) {
            Text("古い ${GaugeValueFormatter.ageText(age)}", color = MeterColors.Caution, fontSize = 14.sp, lineHeight = 17.sp)
        }
        if (missing != null) Text(missing, color = MeterColors.Caution, fontSize = 14.sp, lineHeight = 17.sp, maxLines = 1)
    }
}

/** Shown only for a current value: an old one says nothing about now. */
private fun alerts(display: WidgetDisplay) = display.freshness == Freshness.FRESH && display.warning != WarningLevel.NONE

private fun Modifier.tile(display: WidgetDisplay): Modifier = clip(TileShape).background(MeterColors.Panel)
    .then(if (alerts(display)) Modifier.border(3.dp, MeterColors.Alert, TileShape) else Modifier)

/** Direction of a value outside its limits, as text: the colour alone is not enough on a red meter. */
@Composable
private fun AlertBadge(display: WidgetDisplay, modifier: Modifier = Modifier) {
    Text(
        if (display.warning == WarningLevel.HIGH) "▲ 上限" else "▼ 下限", color = Color.Black, fontSize = 15.sp, lineHeight = 18.sp,
        fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = modifier.background(MeterColors.Alert, RoundedCornerShape(3.dp)).padding(horizontal = 5.dp),
    )
}

/** Fractions of a gauge's square, shared by the drawing and the texts so that they never overlap. */
internal object GaugeGeometry {
    const val STROKE = 0.05f
    const val OUTER_RADIUS = 0.5f - STROKE / 2f
    /** The needle covers only the outer part of the dial; the value has the inner circle for itself. */
    const val NEEDLE_FROM = 0.33f
    const val NEEDLE_TO = 0.49f
    const val TICK_FROM = 0.40f
    const val TICK_TO = OUTER_RADIUS - STROKE / 2f
    const val VALUE_WIDTH = 0.56f
    const val VALUE_HEIGHT = 0.2f
    const val NAME_WIDTH = 0.5f
    const val NAME_HEIGHT = 0.1f
    const val UNIT_HEIGHT = 0.06f
    /** The two scale ends stand below the ends of the arc, inside its open bottom. */
    const val SCALE_WIDTH = 0.56f
    const val SCALE_BOTTOM = 0.04f
    const val TICKS = 10
}

/**
 * Analog arc gauge (270°), lit red on black with a white value. Drawing objects are created in
 * drawWithCache (rebuilt only on size change); per-frame work is a few arcs and lines.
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
                    if (fraction != null) {
                        drawLine(lit, at(fraction, GaugeGeometry.NEEDLE_FROM), at(fraction, GaugeGeometry.NEEDLE_TO),
                            strokeWidth = side * 0.022f, cap = StrokeCap.Round)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val dim = minOf(maxWidth, maxHeight)
        val valueSize = fitTextSize(display.text, dim * GaugeGeometry.VALUE_WIDTH, dim * GaugeGeometry.VALUE_HEIGHT, if (fraction == null) 28.dp else 96.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            GaugeName(display.label, dim * GaugeGeometry.NAME_WIDTH,
                fitTextSize(display.label, dim * GaugeGeometry.NAME_WIDTH, dim * GaugeGeometry.NAME_HEIGHT, 56.dp))
            Text(
                display.text, color = valueColor(display), fontSize = valueSize, lineHeight = valueSize * LINE,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false,
            )
            val unitSize = fitTextSize(display.unit, dim * GaugeGeometry.NAME_WIDTH, dim * GaugeGeometry.UNIT_HEIGHT, 28.dp)
            Text(display.unit, color = MeterColors.GaugeText, fontSize = unitSize, lineHeight = unitSize * LINE, maxLines = 1)
            // Its place is always kept: the value does not jump, and gauges side by side are level.
            if (alerts(display)) AlertBadge(display, Modifier.padding(vertical = 3.dp))
            else AlertBadge(display, Modifier.padding(vertical = 3.dp).alpha(0f).clearAndSetSemantics { })
            ValueBadges(display, missing = missing)
        }
        Box(Modifier.size(dim)) {
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = dim * GaugeGeometry.SCALE_BOTTOM).width(dim * GaugeGeometry.SCALE_WIDTH),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val scaleSize = fitTextSize("-00000", dim * GaugeGeometry.SCALE_WIDTH / 2f, dim * GaugeGeometry.UNIT_HEIGHT, 24.dp)
                Text(GaugeValueFormatter.format(display.min, 0), color = MeterColors.GaugeText, fontSize = scaleSize, maxLines = 1)
                Text(GaugeValueFormatter.format(display.max, 0), color = MeterColors.GaugeText, fontSize = scaleSize, maxLines = 1)
            }
        }
    }
}

/** Large numeric tile (IAM, knock, coolant...). The value fills the tile (never overflows it). */
@Composable
fun DigitalTile(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    BoxWithConstraints(
        modifier.tile(display).padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val nameWidth = maxWidth - ALERT_WIDTH
        val nameSize = fitTextSize(display.label, nameWidth, maxHeight * 0.22f, 44.dp)
        val unitSize = fitTextSize(display.unit, maxWidth * 0.35f, nameSize.asDp() * 0.7f, 28.dp)
        val unitWidth = if (display.unit.isEmpty()) 0.dp else unitSize.asDp() * (display.unit.length + 1) * 0.65f
        val valueSize = fitTextSize(
            display.text, maxWidth - unitWidth, (maxHeight - nameSize.asDp() * LINE - 20.dp) / 1.25f,
            if (display.value == null) 32.dp else 96.dp,
        )
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GaugeName(display.label, nameWidth, nameSize)
                if (alerts(display)) AlertBadge(display)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    display.text, color = valueColor(display), fontSize = valueSize, lineHeight = valueSize * LINE,
                    fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false,
                )
                if (display.unit.isNotEmpty()) {
                    Text(" ${display.unit}", color = MeterColors.GaugeText, fontSize = unitSize, lineHeight = unitSize * LINE, maxLines = 1,
                        modifier = Modifier.padding(bottom = 6.dp))
                }
            }
            ValueBadges(display, missing = missing)
        }
    }
}

/** Horizontal bar; for ranges crossing zero the fill starts at zero. */
@Composable
fun BarGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    val fraction = display.fraction
    val origin = if (display.min < 0.0 && display.max > 0.0) {
        GaugeValueFormatter.fraction(0.0, display.min, display.max)
    } else 0f
    val fill = valueColor(display).let { if (it == MeterColors.Text) MeterColors.Gauge else it }
    BoxWithConstraints(modifier.tile(display).padding(horizontal = 10.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        val nameWidth = maxWidth * 0.45f
        val nameSize = fitTextSize(display.label, nameWidth, maxHeight * 0.25f, 40.dp)
        val valueSize = fitTextSize(display.text, maxWidth * 0.35f, maxHeight * 0.32f, 56.dp)
        Column(verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.Bottom) {
                GaugeName(display.label, nameWidth, nameSize)
                Spacer(Modifier.weight(1f))
                if (alerts(display)) { AlertBadge(display); Spacer(Modifier.width(6.dp)) }
                Text(display.text, color = valueColor(display), fontSize = valueSize, lineHeight = valueSize * LINE, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, maxLines = 1)
                if (display.unit.isNotEmpty()) Text(" ${display.unit}", color = MeterColors.GaugeText, fontSize = 12.sp)
            }
            Box(
                Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(4.dp)).background(MeterColors.GaugeTrack)
                    .drawWithCache {
                        onDrawBehind {
                            if (fraction != null) {
                                val a = minOf(origin, fraction) * size.width
                                val b = maxOf(origin, fraction) * size.width
                                drawRect(fill, topLeft = Offset(a, 0f), size = Size(maxOf(b - a, 2f), size.height))
                            }
                        }
                    },
            )
            ValueBadges(display, missing = missing)
        }
    }
}
