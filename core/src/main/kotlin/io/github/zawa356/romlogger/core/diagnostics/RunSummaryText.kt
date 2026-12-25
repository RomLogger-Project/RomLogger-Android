package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance

/**
 * Japanese label/value lines of the last run for the UI and the shared text. Built only from enums and
 * numbers, never from [RunSummary.runId]. Unknown is always 不明, never 0 or なし.
 */
object RunSummaryText {
    private val UNKNOWN: String get() = tr("不明")

    fun lines(run: LastRun, devicePending: Long?): List<Pair<String, String>> = when (run) {
        LastRun.None -> listOf(tr("直近の記録") to tr("まだありません"))
        LastRun.Unavailable -> listOf(tr("直近の記録") to tr("{0}（読み取れませんでした）", UNKNOWN))
        is LastRun.Found -> summaryLines(run.summary)
    } + (tr("端末全体の未送信（全記録の合計）") to count(devicePending))

    private fun summaryLines(s: RunSummary): List<Pair<String, String>> = buildList {
        add(tr("記録時間") to duration(s))
        add(tr("終わり方") to when (s.end) {
            RunEnd.STOPPED -> tr("正常に停止")
            RunEnd.WRITE_FAILURE -> tr("端末への保存に失敗して終了")
            RunEnd.INTERRUPTED -> tr("途中で中断（停止の記録なし）")
            RunEnd.UNKNOWN -> tr("{0}（停止の記録が端末に残っていません）", UNKNOWN)
        })
        if (s.channels.isEmpty()) add(tr("記録件数") to UNKNOWN)
        if (s.channels.any { it.channel == ChannelKind.ECU }) add(tr("ECUの到達段階") to when (s.ecuReach) {
            EcuReach.VALUES_STORED -> tr("値を記録")
            EcuReach.CONNECTED_NO_VALUE -> tr("応答あり、値の記録なし")
            EcuReach.NOT_CONNECTED -> tr("応答なし")
            null -> UNKNOWN
        })
        if (s.ecuIssues.isNotEmpty()) add(tr("ECUのエラー") to s.ecuIssues.joinToString(tr("、")) { DiagnosticsText.issueText(it) })
        s.channels.forEach { add(tr("{0}の記録（{1}）", channel(it.channel), provenance(it.provenance)) to observations(it, s.partlyPurged)) }
        add(tr("欠測") to tri(s.valuesMissing))
        add(tr("切断") to disconnected(s.channels))
        add(tr("取りこぼし") to when (s.dropped) {
            Tri.YES -> tr("あり（{0}）", s.droppedCount?.let { tr("{0}件", it) } ?: tr("件数{0}", UNKNOWN))
            else -> tri(s.dropped)
        })
        add(tr("この記録の同期") to sync(s.sync))
    }

    private fun duration(s: RunSummary): String {
        val ms = s.durationMs ?: return UNKNOWN
        val sec = ms / 1000
        val text = when {
            sec >= 3600 -> tr("{0}時間{1}分{2}秒", sec / 3600, sec / 60 % 60, sec % 60)
            sec >= 60 -> tr("{0}分{1}秒", sec / 60, sec % 60)
            else -> tr("{0}秒", sec)
        }
        return if (s.end == RunEnd.INTERRUPTED) tr("{0}（最後の記録まで）", text) else text
    }

    private fun observations(c: ChannelSummary, partlyPurged: Boolean): String {
        val n = c.observations
        return when {
            n == null && partlyPurged -> tr("{0}（端末に残っていない記録があります）", UNKNOWN)
            n == null -> UNKNOWN
            n == 0L && c.neverRan == Tri.YES -> tr("0件（一度も取得できず）")
            else -> tr("{0}件", n)
        }
    }

    private fun disconnected(channels: List<ChannelSummary>): String {
        val yes = channels.filter { it.disconnected == Tri.YES }
        val unknown = channels.filter { it.disconnected == Tri.UNKNOWN }
        fun names(l: List<ChannelSummary>) = l.joinToString(tr("・")) { channel(it.channel) }
        return when {
            channels.isEmpty() || (yes.isEmpty() && unknown.size == channels.size) -> UNKNOWN
            yes.isNotEmpty() -> tr("あり（{0}）", names(yes)) + if (unknown.isEmpty()) "" else tr("、{0}は{1}", names(unknown), UNKNOWN)
            unknown.isNotEmpty() -> tr("{0}は{1}、ほかはなし", names(unknown), UNKNOWN)
            else -> tr("なし")
        }
    }

    private fun sync(c: RunSyncCounts): String =
        tr("送信済み {0}／未送信 {1}／端末内のみ {2}", count(c.acked), count(c.pending), count(c.localOnly)) +
            (if (c.localOnly > 0) tr("（GNSS送信OFFなどで送らない記録）") else "") + tr("／隔離 {0}", count(c.quarantined))

    private fun count(n: Long?) = n?.let { tr("{0}件", it) } ?: UNKNOWN

    private fun tri(t: Tri) = when (t) {
        Tri.YES -> tr("あり")
        Tri.NO -> tr("なし")
        Tri.UNKNOWN -> UNKNOWN
    }

    private fun channel(c: ChannelKind) = when (c) {
        ChannelKind.ECU -> "ECU"
        ChannelKind.GNSS -> "GNSS"
        ChannelKind.IMU -> "IMU"
        ChannelKind.AGENT -> tr("アプリ")
    }

    private fun provenance(p: Provenance?) = when (p) {
        Provenance.SYNTHETIC -> tr("合成")
        Provenance.MEASURED -> tr("実測")
        null -> tr("合成/実測{0}", UNKNOWN)
    }
}
