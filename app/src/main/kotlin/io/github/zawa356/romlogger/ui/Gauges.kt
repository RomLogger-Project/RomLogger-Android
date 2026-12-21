package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
 * Small provenance/freshness line shown under every value: 合成 / 実測 / 古い, and for a
 * missing value the reason ([missing], e.g. "欠測: ECU非対応"). A missing value is never 0.
 */
@Composable
fun ValueBadges(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        when (display.provenance) {
            Provenance.SYNTHETIC -> Text("合成", color = MeterColors.Synthetic, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Provenance.MEASURED -> Text("実測", color = MeterColors.Ok, fontSize = 12.sp)
            null -> Unit
        }
        val age = display.ageMs
        if (display.freshness == Freshness.STALE && age != null) {
            Text("古い ${GaugeValueFormatter.ageText(age)}", color = MeterColors.Caution, fontSize = 12.sp)
        }
        if (missing != null) Text(missing, color = MeterColors.Caution, fontSize = 12.sp, maxLines = 1)
    }
}

/**
 * Analog arc gauge (270°). Drawing objects are created in drawWithCache (rebuilt only on
 * size change); per-frame work is a few arcs and one line.
 */
@Composable
fun AnalogGauge(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    val fraction = display.fraction
    val warnHighFraction = display.warnHigh?.let { GaugeValueFormatter.fraction(it, display.min, display.max) }
    val warnLowFraction = display.warnLow?.let { GaugeValueFormatter.fraction(it, display.min, display.max) }
    val active = display.freshness == Freshness.FRESH
    val arcColor = if (!active) MeterColors.Dim else if (display.warning != WarningLevel.NONE) MeterColors.Warn else MeterColors.Value
    BoxWithConstraints(
        modifier
            .clip(TileShape)
            .background(MeterColors.Panel)
            .padding(8.dp)
            .drawWithCache {
                val strokeWidth = size.minDimension * 0.07f
                val diameter = size.minDimension - strokeWidth
                val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                val arcSize = Size(diameter, diameter)
                val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
                val center = Offset(size.width / 2f, size.height / 2f)
                val needleLen = diameter / 2f - strokeWidth
                onDrawBehind {
                    drawArc(MeterColors.Track, START_ANGLE, SWEEP, false, topLeft, arcSize, style = stroke)
                    if (warnHighFraction != null) {
                        drawArc(MeterColors.Warn.copy(alpha = 0.35f), START_ANGLE + SWEEP * warnHighFraction,
                            SWEEP * (1f - warnHighFraction), false, topLeft, arcSize, style = stroke)
                    }
                    if (warnLowFraction != null) {
                        drawArc(MeterColors.Warn.copy(alpha = 0.35f), START_ANGLE, SWEEP * warnLowFraction,
                            false, topLeft, arcSize, style = stroke)
                    }
                    if (fraction != null) {
                        drawArc(arcColor, START_ANGLE, SWEEP * fraction, false, topLeft, arcSize, style = stroke)
                        val rad = Math.toRadians((START_ANGLE + SWEEP * fraction).toDouble())
                        val tip = Offset(center.x + needleLen * cos(rad).toFloat(), center.y + needleLen * sin(rad).toFloat())
                        drawLine(arcColor, center, tip, strokeWidth = strokeWidth * 0.35f, cap = StrokeCap.Round)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val dim = minOf(maxWidth, maxHeight)
        val valueSize = fitTextSize(display.text, dim * 0.55f, dim * 0.2f, if (fraction == null) 28.dp else 72.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(dim * 0.06f))
            Text(display.label, color = MeterColors.Dim, fontSize = 16.sp, maxLines = 1)
            Text(
                display.text, color = valueColor(display), fontSize = valueSize,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false,
            )
            Text(display.unit, color = MeterColors.Dim, fontSize = 14.sp, maxLines = 1)
            ValueBadges(display, missing = missing)
        }
        // Scale ends in the open bottom of the 270° arc, so the needle position is readable.
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.72f), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(GaugeValueFormatter.format(display.min, 0), color = MeterColors.Dim, fontSize = 11.sp)
            Text(GaugeValueFormatter.format(display.max, 0), color = MeterColors.Dim, fontSize = 11.sp)
        }
    }
}

/** Large numeric tile (IAM, knock, coolant...). The value fills the tile (never overflows it). */
@Composable
fun DigitalTile(display: WidgetDisplay, modifier: Modifier = Modifier, missing: String? = null) {
    BoxWithConstraints(
        modifier.clip(TileShape).background(MeterColors.Panel).padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val unitWidth = if (display.unit.isEmpty()) 0.dp else (display.unit.length * 10 + 8).dp
        val valueSize = fitTextSize(
            display.text, maxWidth - unitWidth, (maxHeight - 40.dp) / 1.25f,
            if (display.value == null) 32.dp else 96.dp,
        )
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Text(display.label, color = MeterColors.Dim, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    display.text, color = valueColor(display), fontSize = valueSize,
                    fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false,
                )
                if (display.unit.isNotEmpty()) {
                    Text(" ${display.unit}", color = MeterColors.Dim, fontSize = 16.sp, maxLines = 1,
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
    val fill = valueColor(display).let { if (it == MeterColors.Text) MeterColors.Value else it }
    Column(
        modifier.clip(TileShape).background(MeterColors.Panel).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(display.label, color = MeterColors.Dim, fontSize = 14.sp, maxLines = 1, modifier = Modifier.weight(1f))
            Text(display.text, color = valueColor(display), fontSize = 24.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace, maxLines = 1)
            if (display.unit.isNotEmpty()) Text(" ${display.unit}", color = MeterColors.Dim, fontSize = 12.sp)
        }
        Box(
            Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(4.dp)).background(MeterColors.Track)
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
