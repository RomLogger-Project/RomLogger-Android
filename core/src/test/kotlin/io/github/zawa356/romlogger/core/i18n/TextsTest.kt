package io.github.zawa356.romlogger.core.i18n

import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TextsTest {
    private val japanese = Regex("[ぁ-んァ-ヶ一-龠]")
    private val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
    private val place = Regex("""\{\d\}|%\.\df""")
    private val english = Texts.load("en")!!

    /** Texts that are never shown: they are recorded, sent, or written for developers. The presets are checked below. */
    private val notShown = setOf(
        "UnsupportedEcuSource.kt", "LiveEcuGate.kt", "VehicleAdapters.kt", "DisplayPresetValidator.kt", "RemotePresetPolicy.kt",
        "MeterPreviews.kt", "BuiltInDisplayPresets.kt", "DisplayPreset.kt",
    )

    private fun sources(): List<File> = listOf("src/main", "../app/src/main", "../app/src/product", "../j2534/src/main")
        .flatMap { File(it).walk().filter { f -> f.extension == "kt" }.toList() }.also { assertTrue("sources not found", it.size > 100) }

    private fun code(f: File) = f.readLines().filterNot { it.trimStart().let { l -> l.startsWith("*") || l.startsWith("/") } }

    @After fun back() = Texts.use("ja")

    @Test fun everyJapaneseTextHasAnEnglishOne() {
        val missing = sources().filter { it.name !in notShown }.flatMap { f ->
            // The meanings of the vocabulary are notes; its reasons are shown.
            code(f).filter { f.name != "ProductSsmVocabulary.kt" || "Resolution." in it }.flatMap { l -> literal.findAll(l.substringBefore(" // ")).map { it.groupValues[1] } }
                .filter { japanese.containsMatchIn(it) && it !in english && it.trim() !in english }.map { "${f.name}: $it" }
        } + (BuiltInDisplayPresets.all.flatMap { p -> p.widgets.map { it.label } + p.name } + SelectedItems.NAME + UnverifiedMark.UNVERIFIED + UnverifiedMark.PREDICTED)
            .filter { japanese.containsMatchIn(it) && it !in english }
        assertEquals("add these to en.json, and use tr(\"... {0}\", value) instead of a template", emptyList<String>(), missing)
    }

    @Test fun everyTranslationIsUsedAndKeepsItsPlaceholders() {
        val all = sources().joinToString("\n") { it.readText() }
        assertEquals(emptyList<String>(), english.keys.filter { "\"$it\"" !in all })
        for ((ja, en) in english) {
            assertEquals(ja, place.findAll(ja).map { it.value }.toSortedSet(), place.findAll(en).map { it.value }.toSortedSet())
            assertTrue("$ja -> $en", !japanese.containsMatchIn(en) && en.isNotBlank())
        }
    }

    /** A text kept in a constant would stay in the language in which the class was loaded. */
    @Test fun noTextIsTranslatedWhenAClassIsLoaded() {
        val constant = Regex("""(?m)^(?:(?:private |internal )?val \w+(?:: [^=\n(]+)? = [^\n]*(?:\n[ )][^\n]*)*|\s+[A-Z_]+\(tr\([^\n]*)""")
        assertEquals(emptyList<String>(), sources().flatMap { f -> constant.findAll(f.readText()).filter { "tr(\"" in it.value }.map { "${f.name}: ${it.value.take(80)}" } })
    }

    @Test fun aLanguageWithoutAFileGetsEnglishAndAnUnknownTextStays() {
        assertEquals("記録開始", tr("記録開始"))
        for (language in listOf("en", "fr")) { Texts.use(language); assertEquals("Start", tr("記録開始")) }
        assertEquals("ないもの 5", tr("ないもの {0}", 5))
        assertEquals("{1} rejected", tr("隔離 {0}", "{1}")) // a value is never read as a placeholder
        Texts.use("ja"); assertEquals("記録開始", tr("記録開始"))
    }

    @Test fun theMarkOfAnUnverifiedItemIsTranslatedWithItsName() {
        Texts.use("en")
        assertEquals("Oil temp (not tested on a car)", UnverifiedMark.shown("Oil temp" + UnverifiedMark.UNVERIFIED))
        assertEquals("Fuel level", UnverifiedMark.shown("燃料残量"))
        assertTrue(UnverifiedMark.label("Oil temp" + UnverifiedMark.PREDICTED, 40).startsWith("Pred. "))
    }
}
