package io.github.zawa356.romlogger.core.i18n

import kotlinx.serialization.json.Json

/**
 * Languages of the app's own texts. The code holds the Japanese text, which is also the key; every other
 * language is one file `<language>.json` next to this class (Japanese text -> translation).
 *
 * Only for what is shown. Names and reasons that are stored or sent to the Server (item names, profile names,
 * wire reasons) stay as they are and are translated where they are displayed.
 */
object Texts {
    const val JAPANESE = "ja"
    /** Used for every device language without its own file. */
    const val DEFAULT = "en"

    @Volatile private var table: Map<String, String>? = null

    /** [language] is the ISO 639 code of the device or app language. */
    fun use(language: String) {
        table = if (language == JAPANESE) null else load(language) ?: load(DEFAULT)
    }

    internal fun load(language: String): Map<String, String>? =
        Texts::class.java.getResourceAsStream("$language.json")?.use { Json.decodeFromString<Map<String, String>>(it.readBytes().decodeToString()) }

    internal fun find(japanese: String): String = table?.get(japanese) ?: japanese
}

private val PLACE = Regex("""\{(\d)\}""")

/** [japanese] in the language in use, with {0}, {1}... replaced by [args]. A text without a translation stays Japanese. */
fun tr(japanese: String, vararg args: Any?): String {
    val text = Texts.find(japanese)
    return if (args.isEmpty()) text else PLACE.replace(text) { m -> args.getOrNull(m.groupValues[1].toInt()).toString() }
}
