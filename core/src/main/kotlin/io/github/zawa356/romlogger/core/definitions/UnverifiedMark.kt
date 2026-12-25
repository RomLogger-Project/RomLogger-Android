package io.github.zawa356.romlogger.core.definitions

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
        name.endsWith(PREDICTED) -> SHORT_PREDICTED + name.removeSuffix(PREDICTED)
        name.endsWith(UNVERIFIED) -> SHORT_UNVERIFIED + name.removeSuffix(UNVERIFIED)
        else -> name
    }.take(max)
}
