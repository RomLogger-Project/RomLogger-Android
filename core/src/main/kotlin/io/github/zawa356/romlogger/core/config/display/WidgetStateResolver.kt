package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.ValuePeak
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.i18n.tr
import java.util.Locale
import kotlin.math.roundToLong

enum class Freshness { NOT_RECEIVED, FRESH, STALE }

enum class WarningLevel { NONE, LOW, HIGH }

/**
 * Display-ready state of one widget. Pure data, cheap to compare (used for
 * distinctUntilChanged in the UI).
 */
data class WidgetDisplay(
    val parameterId: String,
    val label: String,
    val unit: String,
    val style: WidgetStyle,
    val freshness: Freshness,
    /** "未取得" when not received; never "0" for a missing value. */
    val text: String,
    /** Displayed-unit value, null when not received. */
    val value: Double?,
    /** Position within min..max clamped to 0..1, null when not received. */
    val fraction: Float?,
    val warning: WarningLevel,
    /** Null when not received (unknown provenance is never shown as measured). */
    val provenance: Provenance?,
    /** Age of the shown value in ms, null when not received. */
    val ageMs: Long?,
    val min: Double,
    val max: Double,
    val warnLow: Double?,
    val warnHigh: Double?,
    /** Smallest and largest value of this run; null before the first value. */
    val peakLow: PeakDisplay? = null,
    val peakHigh: PeakDisplay? = null,
)

data class PeakDisplay(val text: String, val fraction: Float)

object GaugeValueFormatter {
    const val NOT_RECEIVED_TEXT = "未取得"

    /** Fixed-decimals formatting, locale-independent, avoids "-0". */
    fun format(value: Double, decimals: Int): String {
        val d = decimals.coerceIn(0, DisplayPresetValidator.MAX_DECIMALS)
        val s = String.format(Locale.ROOT, "%.${d}f", value)
        // "-0", "-0.00" -> drop the sign
        return if (s.startsWith("-") && s.drop(1).all { it == '0' || it == '.' }) s.drop(1) else s
    }

    fun fraction(value: Double, min: Double, max: Double): Float =
        ((value - min) / (max - min)).coerceIn(0.0, 1.0).toFloat()

    /** "1.2s" / "12s" / "3min" age text for stale badges. */
    fun ageText(ageMs: Long): String {
        val a = ageMs.coerceAtLeast(0)
        return when {
            a < 10_000 -> String.format(Locale.ROOT, "%.1fs", a / 1000.0)
            a < 60_000 -> "${a / 1000}s"
            else -> "${(a / 60_000.0).roundToLong()}min"
        }
    }
}

object WidgetStateResolver {
    /**
     * @param latest latest value for [widget].parameterId, or null if never received in this run.
     * @param nowMs current wall clock (epoch ms). Future timestamps (clock skew) count as age 0.
     */
    fun resolve(widget: DisplayWidget, latest: LatestValue?, nowMs: Long, peak: ValuePeak? = null): WidgetDisplay {
        val style = widget.widgetStyle ?: WidgetStyle.DIGITAL
        if (latest == null) {
            return WidgetDisplay(
                parameterId = widget.parameterId, label = tr(widget.label), unit = widget.unit, style = style,
                freshness = Freshness.NOT_RECEIVED, text = tr(GaugeValueFormatter.NOT_RECEIVED_TEXT),
                value = null, fraction = null, warning = WarningLevel.NONE, provenance = null, ageMs = null,
                min = widget.min, max = widget.max, warnLow = widget.warnLow, warnHigh = widget.warnHigh,
            )
        }
        val v = latest.value.value * widget.scale
        val age = (nowMs - latest.capturedAtMs).coerceAtLeast(0)
        val freshness = if (age > widget.staleAfterMs) Freshness.STALE else Freshness.FRESH
        // A negative scale swaps the two.
        val ends = peak?.let { listOf(it.min * widget.scale, it.max * widget.scale).sorted() }
        fun end(x: Double) = PeakDisplay(GaugeValueFormatter.format(x, widget.decimals), GaugeValueFormatter.fraction(x, widget.min, widget.max))
        val lo = widget.warnLow
        val hi = widget.warnHigh
        val warning = when {
            hi != null && v >= hi -> WarningLevel.HIGH
            lo != null && v <= lo -> WarningLevel.LOW
            else -> WarningLevel.NONE
        }
        return WidgetDisplay(
            parameterId = widget.parameterId, label = tr(widget.label), unit = widget.unit, style = style,
            freshness = freshness, text = GaugeValueFormatter.format(v, widget.decimals), value = v,
            fraction = GaugeValueFormatter.fraction(v, widget.min, widget.max), warning = warning,
            provenance = latest.provenance, ageMs = age,
            min = widget.min, max = widget.max, warnLow = lo, warnHigh = hi,
            peakLow = ends?.let { end(it.first()) }, peakHigh = ends?.let { end(it.last()) },
        )
    }

    fun resolveAll(preset: DisplayPreset, latest: Map<String, LatestValue>, nowMs: Long, peaks: Map<String, ValuePeak> = emptyMap()): List<WidgetDisplay> =
        preset.widgets.map { resolve(it, latest[it.parameterId], nowMs, peaks[it.parameterId]) }
}
