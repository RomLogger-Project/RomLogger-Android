package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.R

/** Line height of one line of text, in font sizes. */
internal const val LINE = 1.2f
private const val REFERENCE_PX = 100f
/** Letters keep their proportions at every size; without it small ones are rounded to whole pixels and become wider than measured. */
internal val ScaledText = TextStyle(textMotion = TextMotion.Animated)
/** Barlow Semi Condensed (OFL, assets/licenses/Barlow-OFL.txt): upright, slender digits. [MeterDigits] gives them equal widths. */
internal val MeterNumbers = FontFamily(Font(R.font.barlow_semi_condensed_medium, FontWeight.Medium))
/** Style of every number on the meter: digits of equal width, so that a changing value does not jump sideways. */
internal val MeterDigits = TextStyle(fontFamily = MeterNumbers, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum", textMotion = TextMotion.Animated)
/** Room for rounding. */
internal const val SPARE = 0.97f

/** Measured width of [text] in font sizes (1 = as wide as the letters are high). */
@Composable
internal fun textEms(text: String, weight: FontWeight = FontWeight.Normal): Float = textSize(text, ScaledText.copy(fontWeight = weight)).width

/** Measured size of one line in font sizes. A line with a symbol of another font can be higher than [LINE]. */
@Composable
internal fun textSize(text: String, style: TextStyle): Size {
    val measurer = rememberTextMeasurer()
    // Physical pixels: the user's font scale must not push a meter text out of its place.
    val density = LocalDensity.current
    return remember(text, style, density) {
        val size = with(density) { REFERENCE_PX.toSp() }
        val line = with(density) { (REFERENCE_PX * LINE).toSp() }
        measurer.measure(text, style.copy(fontSize = size, lineHeight = line), softWrap = false, maxLines = 1)
            .size.let { Size(it.width / REFERENCE_PX, it.height / REFERENCE_PX) }
    }
}

/** Every way to put [text] on one or two lines; a name without a space is halved. */
internal fun lineChoices(text: String, maxLines: Int): List<List<String>> {
    val one = listOf(listOf(text))
    if (maxLines < 2) return one
    val spaces = text.indices.filter { text[it] == ' ' && it in 1 until text.lastIndex }
    return one + if (spaces.isNotEmpty()) spaces.map { listOf(text.substring(0, it), text.substring(it + 1)) }
        else if (text.length >= 6) listOf(listOf(text.take((text.length + 1) / 2), text.drop((text.length + 1) / 2)))
        else emptyList()
}

internal fun Dp.fixedSp(density: Density): TextUnit = with(density) { this@fixedSp.toSp() }

/** [text] as large as its place allows, never cut and never with "…": it is measured, wrapped to [maxLines] and shrunk. */
@Composable
internal fun FitText(
    text: String,
    color: Color,
    largest: Dp,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    weight: FontWeight = FontWeight.Normal,
    align: Alignment = Alignment.Center,
) {
    BoxWithConstraints(modifier, contentAlignment = align) {
        val width = maxWidth
        val height = maxHeight
        val sized = lineChoices(text, maxLines).map { lines ->
            val sizes = lines.map { textSize(it, ScaledText.copy(fontWeight = weight)) }
            lines to minOf(width / sizes.maxOf { it.width }.coerceAtLeast(0.1f) * SPARE, height / sizes.sumOf { maxOf(it.height, LINE).toDouble() }.toFloat() * SPARE, largest)
        }
        // One line unless two are clearly larger.
        val best = sized.maxBy { it.second }
        val (lines, size) = if (sized.first().second >= best.second * 0.92f) sized.first() else best
        val density = LocalDensity.current
        Text(lines.joinToString("\n"), color = color, fontSize = size.fixedSp(density), lineHeight = (size * LINE).fixedSp(density),
            fontWeight = weight, softWrap = false, maxLines = lines.size, style = ScaledText,
            textAlign = if (align == Alignment.CenterStart) TextAlign.Start else if (align == Alignment.CenterEnd) TextAlign.End else TextAlign.Center)
    }
}
