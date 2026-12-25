package io.github.zawa356.romlogger.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.ValuePeak
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayWidget
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** No text of a gauge is cut, leaves its tile or covers another one, for every number of items, look and screen size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths
open class MeterLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val now = 1_700_000_000_000L
    private val names = listOf("BOOST", "Fine Learning Knock Correction", "ノック補正", "Manifold Relative Pressure (Corrected)", "IAM", "スロットル開度")
    private val looks = listOf(listOf("DIGITAL"), listOf("ANALOG"), listOf("BAR"), listOf("ANALOG", "DIGITAL", "BAR", "DIGITAL"))

    private fun state(n: Int, look: List<String>, old: Boolean): MeterUiState {
        val widgets = List(n) { DisplayWidget("ecu.x$it", names[it % names.size], if (it % 2 == 0) "g/rev" else "°C", look[it % look.size], -200.0, 8000.0, warnLow = -100.0, decimals = 2) }
        // The last item has no value; the others are below their limit, or old.
        val latest = widgets.dropLast(if (n > 1) 1 else 0).associate {
            it.parameterId to LatestValue(ParamValue(it.parameterId, -123.45), ChannelKind.ECU, Provenance.SYNTHETIC, now - if (old) 65_000 else 100)
        }
        return MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot().copy(loggerState = LoggerState.LOGGING, latest = latest, peaks = latest.mapValues { ValuePeak(-123.45, 7654.32) }),
            null, null, DisplayPreset(1, "x", 1, "x", widgets), null, emptyList(), now)
    }

    private fun texts(n: SemanticsNode): List<SemanticsNode> = (if (n.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null) listOf(n) else emptyList()) + n.children.flatMap(::texts)

    private fun everyArrangementIsReadable(smallest: Float) {
        var shown by mutableStateOf(state(1, looks[0], false))
        compose.setContent { RomLoggerTheme { MeterScreen(shown, onOpenSettings = {}) } }
        for (look in looks) for (n in 1..12) for (old in listOf(false, true)) {
            shown = state(n, look, old)
            compose.waitForIdle()
            for (w in shown.widgets) {
                val at = "${w.style} $n old=$old ${w.label}"
                val tile = compose.onNodeWithTag(w.parameterId, useUnmergedTree = true).fetchSemanticsNode()
                val boxes = texts(tile).map { t ->
                    val result = ArrayList<TextLayoutResult>().also { t.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it) }.single()
                    val text = result.layoutInput.text.text
val p = result.multiParagraph
                    assertTrue("$at: '$text' is cut: ${result.size} of ${p.maxIntrinsicWidth}x${p.height}",
                        p.maxIntrinsicWidth <= result.size.width + 1f && p.height <= result.size.height + 1f && !p.didExceedMaxLines && !text.contains('…'))
                    val size = with(result.layoutInput.density) { result.layoutInput.style.fontSize.toDp().value }
                    assertTrue("$at: '$text' is $size dp", text.isEmpty() || size >= smallest)
                    text to t.boundsInRoot
                }.filter { it.first.isNotEmpty() }
                val outer = tile.boundsInRoot
                for ((text, b) in boxes) assertTrue("$at: '$text' $b leaves $outer", b.left >= outer.left && b.right <= outer.right && b.top >= outer.top && b.bottom <= outer.bottom)
                for (i in boxes.indices) for (j in 0 until i) assertTrue("$at: '${boxes[i]}' covers '${boxes[j]}'", !covers(boxes[i].second, boxes[j].second))
            }
        }
    }

    /** Line boxes may touch; more than a pixel both ways is an overlap. */
    private fun covers(a: Rect, b: Rect) = a.intersect(b).let { it.width > 1.5f && it.height > 1.5f }

    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    @Test fun headUnit() = everyArrangementIsReadable(10f)

    @Config(qualifiers = "w1024dp-h600dp-land-mdpi")
    @Test fun smallerHeadUnit() = everyArrangementIsReadable(7f)

    @Config(qualifiers = "w853dp-h480dp-land-hdpi")
    @Test fun smallHeadUnit() = everyArrangementIsReadable(5f)

    @Test fun arrangementsGiveTheLargestText() {
        assertEquals(GridShape(1, 1), tileShape(1, 1280f, 734f))
        assertEquals(GridShape(2, 2), tileShape(4, 788f, 734f))
        assertEquals(GridShape(3, 4), tileShape(12, 1268f, 734f))
        assertEquals(GridShape(2, 1), analogShape(2, 482f, 734f))
        assertEquals(GridShape(1, 2), analogShape(2, 1268f, 734f))
    }

    @Test fun aLongNameIsSplitAtASpace() {
        assertEquals(listOf(listOf("A/F Sensor"), listOf("A/F", "Sensor")), lineChoices("A/F Sensor", 2))
        assertEquals(listOf(listOf("IAM")), lineChoices("IAM", 2))
        assertEquals(listOf(listOf("A/F Sensor")), lineChoices("A/F Sensor", 1))
    }
}

/** The English texts are longer in other places than the Japanese ones. */
class MeterLayoutEnglishTest : MeterLayoutTest() {
    @get:Rule val english = LanguageRule("en")
}
