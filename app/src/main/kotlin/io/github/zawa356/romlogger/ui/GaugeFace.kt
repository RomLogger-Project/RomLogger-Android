package io.github.zawa356.romlogger.ui

import android.graphics.ComposeShader
import android.graphics.PorterDuff
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SweepGradientShader
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/** Fractions of a gauge's square, shared by the drawing and the texts so that they never overlap. */
internal object GaugeGeometry {
    /** Degrees from 12 o'clock, clockwise; the open part at the bottom belongs to the smallest and the largest value. */
    const val FIRST = -130f
    const val SWEEP = 260f
    const val RIM = 0.488f
    /** The band that carries the marks and is lit up to the value. */
    const val BAND_TO = 0.472f
    const val BAND_FROM = 0.420f
    const val MAJOR_FROM = 0.412f
    const val MIDDLE_FROM = 0.436f
    const val MINOR_FROM = 0.449f
    /** The middle belongs to the name, the value and the unit; needle and trail fade out before it. */
    const val MIDDLE = 0.272f
    /** The scale numbers stand between the middle and the marks. */
    const val NUMBERS_TO = 0.402f
    const val NUMBERS_ROOM = 0.122f
    const val NUMBER_SIZE = 0.070f
    const val NEEDLE_TIP = 0.474f

    fun angle(part: Float) = FIRST + SWEEP * part

    /** A point at [part] of the scale, [r] from the centre, in fractions of the side (0.5 = centre). */
    fun at(part: Float, r: Float): Offset {
        val rad = Math.toRadians(angle(part).toDouble())
        return Offset(0.5f + r * sin(rad).toFloat(), 0.5f - r * cos(rad).toFloat())
    }
}

/** The marks of a scale: a number every [step], and [minor] parts between two numbers. */
internal data class Scale(val min: Double, val max: Double, val step: Double, val minor: Int) {
    private fun multiples(of: Double) = (ceil(min / of - 1e-6).toLong()..floor(max / of + 1e-6).toLong()).map { it * of }
    fun part(v: Double) = ((v - min) / (max - min)).toFloat().coerceIn(0f, 1f)
    val numbers: List<Double> get() = multiples(step)
    /** Each mark with its rank: 0 at a number, 1 in the middle between two, 2 for the others. */
    val marks: List<Pair<Double, Int>> get() = multiples(step / minor).map { v ->
        val i = Math.round(v / (step / minor))
        v to if (i % minor == 0L) 0 else if (minor % 2 == 0 && i % (minor / 2) == 0L) 1 else 2
    }
    /** Thousands are written as on the tachometer of a car: 0 to 8 and "×1000"; the value itself keeps all digits. */
    val thousands: Boolean get() = maxOf(abs(min), abs(max)) >= 2000

    fun text(v: Double): String {
        val by = if (thousands) 1000.0 else 1.0
        return GaugeValueFormatter.format(v / by, (0..2).first { it == 2 || abs(step / by * 10.0.pow(it) - Math.round(step / by * 10.0.pow(it))) < 1e-6 })
    }

    companion object {
        /** Round steps with at most [most] intervals. */
        fun of(min: Double, max: Double, most: Int): Scale {
            val raw = (max - min) / most
            val ten = 10.0.pow(floor(log10(raw)))
            val (f, minor) = listOf(1.0 to 10, 2.0 to 10, 2.5 to 5, 5.0 to 10, 10.0 to 10).first { ten * it.first >= raw * (1 - 1e-9) }
            return Scale(min, max, ten * f, minor)
        }
    }
}

/** Where the lit part starts: at the item's neutral value if the scale has one, otherwise at the lower end. */
internal fun origin(d: WidgetDisplay): Float = when {
    d.unit == "AFR" && STOICHIOMETRIC in d.min..d.max -> GaugeValueFormatter.fraction(STOICHIOMETRIC, d.min, d.max) ?: 0f
    d.min < 0.0 && d.max > 0.0 && !isTemperature(d.unit) -> GaugeValueFormatter.fraction(0.0, d.min, d.max) ?: 0f
    else -> 0f
}
private const val STOICHIOMETRIC = 14.7

internal fun isTemperature(unit: String) = unit.trim() in setOf("C", "°C", "F", "°F")

private val LIMIT = Color(0xFFFF5A4E)
private val FINE = Color(0xFF79828D)
private val CUT = Color(0xFF0C0F13)
private val UNLIT = Color(0xFF2C333C)

/** Rim, dial, marks and numbers: drawn once and kept as a picture, because only the needle moves. */
@Composable
internal fun DialFace(min: Double, max: Double, warnLow: Double?, warnHigh: Double?, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    Spacer(modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithCache {
        val s = size.minDimension
        val centre = Offset(s / 2f, s / 2f)
        fun at(part: Float, r: Float) = GaugeGeometry.at(part, r).let { Offset(it.x * s, it.y * s) }
        // Small gauges have fewer marks: a mark needs about 3 dp, a number 9 dp of height.
        val dp = s / density
        val scale = Scale.of(min, max, if (dp >= 230) 8 else if (dp >= 150) 6 else 4)
        val minorGap = Math.toRadians(GaugeGeometry.SWEEP.toDouble()) * GaugeGeometry.BAND_TO * dp * scale.step / scale.minor / (max - min)
        val marks = scale.marks.filter { it.second < (if (minorGap >= 3.2) 3 else if (minorGap >= 1.2) 2 else 1) }
        val numbers = if (dp * GaugeGeometry.NUMBER_SIZE < 7f) emptyList() else {
            fun measured(v: Double, size: Float) = measurer.measure(scale.text(v), MeterDigits.copy(fontSize = (s * size).toSp()), softWrap = false, maxLines = 1)
            // How much of the room between marks and disc a number takes in the direction of the needle.
            fun depth(v: Double, width: Int, size: Float) = Math.toRadians(GaugeGeometry.angle(scale.part(v)).toDouble())
                .let { (abs(sin(it)) * width / s + abs(cos(it)) * size * 0.72).toFloat() }
            val full = GaugeGeometry.NUMBER_SIZE
            val size = full * minOf(1f, GaugeGeometry.NUMBERS_ROOM / scale.numbers.maxOf { depth(it, measured(it, full).size.width, full) })
            scale.numbers.map { v ->
                val text = measured(v, size)
                val c = at(scale.part(v), GaugeGeometry.NUMBERS_TO - maxOf(depth(v, text.size.width, size), 0.07f) / 2f)
                Triple(text, Offset(c.x - text.size.width / 2f, c.y - text.size.height / 2f), limitAt(v, warnLow, warnHigh))
            }
        }
        val factor = if (!scale.thousands || numbers.isEmpty()) null else measurer.measure("×1000", TextStyle(fontSize = (s * 0.048f).toSp(), textMotion = ScaledText.textMotion), softWrap = false, maxLines = 1)
        // A shallow bowl lit from above; its edge is a thin arc that runs out at the open bottom.
        val face = Brush.radialGradient(0f to Color(0xFF05070A), 0.60f to Color(0xFF0A0D12), 0.93f to Color(0xFF1A2028), 1f to Color(0xFF0C0F13), center = centre, radius = s * GaugeGeometry.RIM)
        val light = Brush.verticalGradient(0f to Color(0x24C4DCFF), 0.42f to Color.Transparent, startY = 0f, endY = s)
        val edge = Brush.verticalGradient(0f to Color(0xFFE9EEF4), 0.35f to Color(0xFF7D8792), 0.72f to Color(0xFF353C45), 0.86f to Color.Transparent, startY = 0f, endY = s)
        val groove = Brush.sweepGradient(0f to Color(0x1FB9CCE2), 0.14f to Color(0x06B9CCE2), 0.36f to Color(0x24B9CCE2), 0.52f to Color(0x06B9CCE2), 0.64f to Color(0x24B9CCE2), 0.86f to Color(0x06B9CCE2), 1f to Color(0x1FB9CCE2), center = centre)
        // The band is hollow: dark at its outer edge, a line of light at the inner one.
        val inner = GaugeGeometry.BAND_FROM / GaugeGeometry.BAND_TO
        fun band(edge: Color, inside: Color, outside: Color) = Brush.radialGradient(0f to edge, inner to edge, inner + 0.012f to inside, 1f to outside, center = centre, radius = s * GaugeGeometry.BAND_TO)
        val steel = band(Color(0xFF67717D), Color(0xFF333B45), Color(0xFF11151A))
        // Dimmer than the lit part, so that the range does not look like a value.
        val limit = band(Color(0xFFFF5A4E), Color(0xFF6A1A15), Color(0xFF35100D))
        val limits = listOfNotNull(warnHigh?.takeIf { it < max }?.let { scale.part(it) to 1f }, warnLow?.takeIf { it > min }?.let { 0f to scale.part(it) })
        onDrawBehind {
            drawCircle(face, s * GaugeGeometry.RIM, centre)
            // Fine turned grooves, as on a machined dial.
            for (i in 0 until GROOVES) drawCircle(groove, s * (GaugeGeometry.BAND_FROM - 0.008f - i * 0.0125f), centre, style = Stroke(maxOf(s * 0.0018f, 0.6f)))
            drawCircle(light, s * GaugeGeometry.RIM, centre)
            drawCircle(edge, s * GaugeGeometry.RIM, centre, style = Stroke(s * 0.006f))
            dialArc(steel, 0f, 1f)
            for ((from, to) in limits) dialArc(limit, from, to)
            for ((v, rank) in marks) {
                val from = when (rank) { 0 -> GaugeGeometry.MAJOR_FROM; 1 -> GaugeGeometry.MIDDLE_FROM; else -> GaugeGeometry.MINOR_FROM }
                val color = if (rank == 0) Color.White else if (rank == 1) MeterColors.GaugeText else FINE
                drawLine(color, at(scale.part(v), from), at(scale.part(v), GaugeGeometry.BAND_TO), strokeWidth = s * when (rank) { 0 -> 0.009f; 1 -> 0.0055f; else -> 0.0038f })
            }
            for ((text, topLeft, limit) in numbers) drawText(text, if (limit) LIMIT else MeterColors.Text, topLeft)
            factor?.let { drawText(it, MeterColors.GaugeText, Offset(centre.x - it.size.width / 2f, s * 0.80f - it.size.height / 2f)) }
        }
    })
}

private fun limitAt(v: Double, low: Double?, high: Double?) = (high != null && v >= high - 1e-9) || (low != null && v <= low + 1e-9)

private fun DrawScope.dialArc(brush: Brush, from: Float, to: Float) {
    val s = size.minDimension
    val r = (GaugeGeometry.BAND_FROM + GaugeGeometry.BAND_TO) / 2f
    val width = GaugeGeometry.BAND_TO - GaugeGeometry.BAND_FROM
    drawArc(brush, GaugeGeometry.angle(from) - 90f, GaugeGeometry.SWEEP * (to - from), false, Offset(s * (0.5f - r), s * (0.5f - r)), Size(s * r * 2f, s * r * 2f),
        style = Stroke(s * width, cap = StrokeCap.Butt))
}

private const val GROOVES = 13

/** What moves: the lit arc from [origin] to [fraction], the trail of light, the marks of the smallest and largest value, and the needle. */
@Composable
internal fun DialNeedle(fraction: Float?, origin: Float, low: Float?, high: Float?, lit: Color, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val s = size.minDimension
        val centre = Offset(s / 2f, s / 2f)
        fun needle(width: Float) = Path().apply { // points to 12 o'clock
            val x = s * width / 2f
            moveTo(centre.x - x, centre.y - s * GaugeGeometry.MIDDLE); lineTo(centre.x - x * 0.25f, centre.y - s * GaugeGeometry.NEEDLE_TIP)
            lineTo(centre.x + x * 0.25f, centre.y - s * GaugeGeometry.NEEDLE_TIP); lineTo(centre.x + x, centre.y - s * GaugeGeometry.MIDDLE); close()
        }
        fun outwards(c: Color) = Brush.verticalGradient(0f to c, 0.45f to c, 1f to c.copy(alpha = 0f), startY = centre.y - s * GaugeGeometry.NEEDLE_TIP, endY = centre.y - s * GaugeGeometry.MIDDLE)
        val body = needle(0.017f)
        val bodyColor = outwards(lerpTo(lit, Color.White, 0.25f))
        val glow = listOf(0.036f to 0.22f, 0.064f to 0.13f, 0.100f to 0.07f).map { (w, a) -> needle(w) to outwards(lit.copy(alpha = a)) }
        val peak = Path().apply {
            moveTo(centre.x, centre.y - s * 0.470f); lineTo(centre.x - s * 0.014f, centre.y - s * 0.497f); lineTo(centre.x + s * 0.014f, centre.y - s * 0.497f); close()
        }
        val from = minOf(origin, fraction ?: origin)
        val to = maxOf(origin, fraction ?: origin)
        val part = GaugeGeometry.SWEEP * (to - from) / 360f
        val rising = (fraction ?: origin) >= origin
        fun along(alpha: Float, faint: Float) = listOf(0f to lit.copy(alpha = if (rising) faint else alpha), part to lit.copy(alpha = if (rising) alpha else faint), 1f to lit.copy(alpha = if (rising) alpha else faint))
        val shown = part > 0.002f
        // The trail gets fainter towards the middle and has no inner edge.
        val outer = GaugeGeometry.BAND_FROM
        val trail = if (!shown) null else ShaderBrush(ComposeShader(
            along(0.34f, 0f).let { c -> SweepGradientShader(centre, c.map { it.second }, c.map { it.first }) },
            RadialGradientShader(centre, s * outer, listOf(Color.Transparent, Color.Black.copy(alpha = 0.25f), Color.Black), listOf(GaugeGeometry.MIDDLE / outer, 0.80f, 1f)),
            PorterDuff.Mode.DST_IN))
        val arc = if (!shown) null else Brush.sweepGradient(*along(0.95f, 0.24f).toTypedArray(), center = centre)
        // Light on the face around the tip of the needle.
        val spot = Offset(centre.x, centre.y - s * 0.37f)
        val spotLight = Brush.radialGradient(0f to lit.copy(alpha = 0.30f), 0.5f to lit.copy(alpha = 0.10f), 1f to lit.copy(alpha = 0f), center = spot, radius = s * 0.115f)
        onDrawBehind {
            if (fraction != null) rotate(GaugeGeometry.angle(fraction), centre) { drawCircle(spotLight, s * 0.115f, spot) }
            if (to > from) rotate(GaugeGeometry.angle(from) - 90f, centre) {
                fun ring(brush: Brush?, r: Float, width: Float) {
                    if (brush != null) drawArc(brush, 0f, part * 360f, false, Offset(s * (0.5f - r), s * (0.5f - r)), Size(s * r * 2f, s * r * 2f), style = Stroke(width))
                }
                ring(trail, (GaugeGeometry.MIDDLE + outer) / 2f, s * (outer - GaugeGeometry.MIDDLE))
                ring(arc, (GaugeGeometry.BAND_FROM + GaugeGeometry.BAND_TO) / 2f, s * (GaugeGeometry.BAND_TO - GaugeGeometry.BAND_FROM))
            }
            low?.let { rotate(GaugeGeometry.angle(it), centre) { drawPath(peak, MeterColors.GaugeText) } }
            high?.let { rotate(GaugeGeometry.angle(it), centre) { drawPath(peak, Color.White) } }
            if (fraction != null) rotate(GaugeGeometry.angle(fraction), centre) {
                for ((path, brush) in glow) drawPath(path, brush)
                drawPath(body, bodyColor)
            }
        }
    })
}

private fun Path.shifted(x: Float, y: Float) = Path().also { it.addPath(this, Offset(x, y)) }
private fun lerpTo(a: Color, b: Color, t: Float) = Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

/**
 * Slender bar that gets brighter towards the value, above a line that shows the ranges of the item and a fine
 * scale. The ignition advance multiplier has 16 steps, the resolution of the ECU, instead of a scale.
 */
@Composable
internal fun ScaleBar(d: WidgetDisplay, color: Color, numbers: Dp, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val from = origin(d)
    val fraction = d.fraction
    val steps = d.parameterId == "ecu.iam"
    val heat = HeatRange.of(d)
    Spacer(modifier.drawWithCache {
        val w = size.width
        val dp = w / density
        val h = size.height - if (steps) 0f else numbers.toPx()
        val bar = h * if (steps) 0.66f else 0.40f
        val top = h * if (steps) 0.17f else 0.19f
        val round = CornerRadius(minOf(bar / 2f, 3f * density))
        val scale = Scale.of(d.min, d.max, if (dp >= 260) 6 else 4)
        val gap = dp * scale.step / scale.minor / (d.max - d.min)
        val marks = if (steps) emptyList() else scale.marks.filter { it.second < (if (gap >= 3.2) 3 else if (gap >= 1.2) 2 else 1) }
        val labels = if (steps || numbers <= 0.dp) emptyList() else {
            val style = MeterDigits.copy(fontSize = (numbers / 1.15f).toSp())
            scale.numbers.map { v ->
                val text = measurer.measure(scale.text(v), style, softWrap = false, maxLines = 1)
                Triple(text, Offset((scale.part(v) * w - text.size.width / 2f).coerceIn(0f, w - text.size.width), h + (numbers.toPx() - text.size.height) / 2f), limitAt(v, d.warnLow, d.warnHigh))
            }
        }
        val groove = Brush.verticalGradient(0f to Color(0xFF0B0E12), 1f to Color(0xFF262C34), startY = top, endY = top + bar)
        val line = top + bar + h * 0.07f
        val lineWidth = h * if (heat != null) 0.10f else 0.055f
        val ranges = heat?.parts(d.min, d.max) ?: buildList {
            add(Triple(d.min, d.max, UNLIT))
            d.warnLow?.takeIf { it > d.min }?.let { add(Triple(d.min, it, LIMIT)) }
            d.warnHigh?.takeIf { it < d.max }?.let { add(Triple(it, d.max, LIMIT)) }
        }
        val a = minOf(from, fraction ?: from) * w
        val b = maxOf(from, fraction ?: from) * w
        val rising = (fraction ?: from) >= from
        val fill = Brush.horizontalGradient(0f to color.copy(alpha = if (rising) 0.35f else 1f), 1f to color.copy(alpha = if (rising) 1f else 0.35f), startX = a, endX = maxOf(b, a + 1f))
        val tip = lerpTo(color, Color.White, 0.55f)
        val peak = Path().apply { moveTo(0f, top - density); lineTo(-top * 0.62f, 0f); lineTo(top * 0.62f, 0f); close() }
        onDrawBehind {
            if (steps) {
                val space = w * 0.010f
                val one = (w - space * 15) / 16
                val on = fraction?.let { Math.round(it * 16) } ?: 0
                for (i in 0 until 16) {
                    val at = Offset(i * (one + space), top)
                    if (i < on) drawRoundRect(color.copy(alpha = 0.40f + 0.60f * i / 15f), at, Size(one, bar), CornerRadius(1.5f * density))
                    else drawRoundRect(groove, at, Size(one, bar), CornerRadius(1.5f * density))
                }
                return@onDrawBehind
            }
            drawRoundRect(groove, Offset(0f, top), Size(w, bar), round)
            if (fraction != null) {
                if (from == 0f) drawRoundRect(fill, Offset(0f, top), Size(maxOf(b, 2f), bar), round) else drawRect(fill, Offset(a, top), Size(maxOf(b - a, 2f), bar))
            }
            // Cut at the numbers of the scale.
            for ((v, rank) in marks) if (rank == 0 && v > d.min && v < d.max && (from == 0f || abs(scale.part(v) - from) > 0.002f)) {
                drawRect(CUT, Offset(scale.part(v) * w - density * 0.75f, top), Size(1.5f * density, bar))
            }
            if (fraction != null) {
                // The value itself: a bright edge like the needle of the round gauges.
                val x = (fraction * w).coerceIn(1.5f * density, w - 1.5f * density)
                drawRect(color.copy(alpha = 0.25f), Offset(x - 5f * density, top), Size(10f * density, bar))
                drawRect(tip, Offset(x - 1.5f * density, top - bar * 0.14f), Size(3f * density, bar * 1.28f))
            }
            if (from > 0f) drawRect(MeterColors.GaugeText, Offset(from * w - density * 0.75f, top), Size(1.5f * density, line + lineWidth - top))
            for ((start, end, c) in ranges) {
                val x = scale.part(start) * w
                drawRect(c.copy(alpha = if (heat == null) 1f else 0.85f), Offset(x, line), Size(scale.part(end) * w - x - if (heat != null && end < d.max) density else 0f, lineWidth))
            }
            for ((v, rank) in marks) {
                val x = (scale.part(v) * w).coerceIn(density, w - density)
                val y = line + lineWidth + density
                drawLine(if (rank == 0) MeterColors.GaugeText else FINE, Offset(x, y), Offset(x, y + (h - y) * when (rank) { 0 -> 1f; 1 -> 0.7f; else -> 0.45f }), strokeWidth = density * if (rank == 0) 1.6f else 1f)
            }
            for ((text, topLeft, limit) in labels) drawText(text, if (limit && d.warnHigh != null) LIMIT else MeterColors.GaugeText, topLeft)
            for ((p, c) in listOf(d.peakLow to MeterColors.GaugeText, d.peakHigh to Color.White)) if (p != null) {
                drawPath(peak.shifted((p.fraction * w).coerceIn(top * 0.62f, w - top * 0.62f), 0f), c)
            }
        }
    })
}
