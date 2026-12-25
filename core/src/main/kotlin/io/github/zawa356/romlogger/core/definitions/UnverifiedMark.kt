package io.github.zawa356.romlogger.core.definitions

import io.github.zawa356.romlogger.core.i18n.tr

/**
 * The marks at the end of the name of an item whose definition nobody compared with a vehicle (rc.7,
 * manufacturer sets). The name reaches the Server whole; a short label must not lose the mark.
 */
object UnverifiedMark {
    const val UNVERIFIED = "（実車未確認）"
    const val PREDICTED = "（予測・実車未確認）"
    private const val SHORT_UNVERIFIED = "未確認 "
    private const val SHORT_PREDICTED = "予測 "

    /** At most [max] characters; a mark moves to the front, where nothing cuts it off. Other names are only cut. */
    fun label(name: String, max: Int): String = when {
        name.endsWith(PREDICTED) -> tr(SHORT_PREDICTED) + tr(name.removeSuffix(PREDICTED))
        name.endsWith(UNVERIFIED) -> tr(SHORT_UNVERIFIED) + tr(name.removeSuffix(UNVERIFIED))
        else -> tr(name)
    }.take(max)

    /** The whole name for a list, in the language of the app. */
    fun shown(name: String): String {
        val mark = listOf(PREDICTED, UNVERIFIED).firstOrNull(name::endsWith) ?: return tr(name)
        return tr(name.removeSuffix(mark)) + tr(mark)
    }
}
