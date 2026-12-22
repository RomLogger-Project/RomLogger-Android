package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance

/**
 * Japanese label/value lines of the last run for the UI and the shared text. Built only from enums and
 * numbers, never from [RunSummary.runId]. Unknown is always 不明, never 0 or なし.
 */
object RunSummaryText {
    private const val UNKNOWN = "不明"

    fun lines(run: LastRun, devicePending: Long?): List<Pair<String, String>> = when (run) {
        LastRun.None -> listOf("直近の記録" to "まだありません")
        LastRun.Unavailable -> listOf("直近の記録" to "$UNKNOWN（読み取れませんでした）")
        is LastRun.Found -> summaryLines(run.summary)
    } + ("端末全体の未送信（全記録の合計）" to count(devicePending))

    private fun summaryLines(s: RunSummary): List<Pair<String, String>> = buildList {
        add("記録時間" to duration(s))
        add("終わり方" to when (s.end) {
            RunEnd.STOPPED -> "正常に停止"
            RunEnd.WRITE_FAILURE -> "端末への保存に失敗して終了"
            RunEnd.INTERRUPTED -> "途中で中断（停止の記録なし）"
            RunEnd.UNKNOWN -> "$UNKNOWN（停止の記録が端末に残っていません）"
        })
        if (s.channels.isEmpty()) add("記録件数" to UNKNOWN)
        if (s.channels.any { it.channel == ChannelKind.ECU }) add("ECUの到達段階" to when (s.ecuReach) {
            EcuReach.VALUES_STORED -> "値を記録"
            EcuReach.CONNECTED_NO_VALUE -> "応答あり、値の記録なし"
            EcuReach.NOT_CONNECTED -> "応答なし"
            null -> UNKNOWN
        })
        if (s.ecuIssues.isNotEmpty()) add("ECUのエラー" to s.ecuIssues.joinToString("、") { DiagnosticsText.issueText(it) })
        s.channels.forEach { add("${channel(it.channel)}の記録（${provenance(it.provenance)}）" to observations(it, s.partlyPurged)) }
        add("欠測" to tri(s.valuesMissing))
        add("切断" to disconnected(s.channels))
        add("取りこぼし" to when (s.dropped) {
            Tri.YES -> "あり（${s.droppedCount?.let { "${it}件" } ?: "件数$UNKNOWN"}）"
            else -> tri(s.dropped)
        })
        add("この記録の同期" to sync(s.sync))
    }

    private fun duration(s: RunSummary): String {
        val ms = s.durationMs ?: return UNKNOWN
        val sec = ms / 1000
        val text = when {
            sec >= 3600 -> "${sec / 3600}時間${sec / 60 % 60}分${sec % 60}秒"
            sec >= 60 -> "${sec / 60}分${sec % 60}秒"
            else -> "${sec}秒"
        }
        return if (s.end == RunEnd.INTERRUPTED) "$text（最後の記録まで）" else text
    }

    private fun observations(c: ChannelSummary, partlyPurged: Boolean): String {
        val n = c.observations
        return when {
            n == null && partlyPurged -> "$UNKNOWN（端末に残っていない記録があります）"
            n == null -> UNKNOWN
            n == 0L && c.neverRan == Tri.YES -> "0件（一度も取得できず）"
            else -> "${n}件"
        }
    }

    private fun disconnected(channels: List<ChannelSummary>): String {
        val yes = channels.filter { it.disconnected == Tri.YES }
        val unknown = channels.filter { it.disconnected == Tri.UNKNOWN }
        fun names(l: List<ChannelSummary>) = l.joinToString("・") { channel(it.channel) }
        return when {
            channels.isEmpty() || (yes.isEmpty() && unknown.size == channels.size) -> UNKNOWN
            yes.isNotEmpty() -> "あり（${names(yes)}）" + if (unknown.isEmpty()) "" else "、${names(unknown)}は$UNKNOWN"
            unknown.isNotEmpty() -> "${names(unknown)}は$UNKNOWN、ほかはなし"
            else -> "なし"
        }
    }

    private fun sync(c: RunSyncCounts): String =
        "送信済み ${count(c.acked)}／未送信 ${count(c.pending)}／端末内のみ ${count(c.localOnly)}" +
            (if (c.localOnly > 0) "（GNSS送信OFFなどで送らない記録）" else "") + "／隔離 ${count(c.quarantined)}"

    private fun count(n: Long?) = n?.let { "${it}件" } ?: UNKNOWN

    private fun tri(t: Tri) = when (t) {
        Tri.YES -> "あり"
        Tri.NO -> "なし"
        Tri.UNKNOWN -> UNKNOWN
    }

    private fun channel(c: ChannelKind) = when (c) {
        ChannelKind.ECU -> "ECU"
        ChannelKind.GNSS -> "GNSS"
        ChannelKind.IMU -> "IMU"
        ChannelKind.AGENT -> "アプリ"
    }

    private fun provenance(p: Provenance?) = when (p) {
        Provenance.SYNTHETIC -> "合成"
        Provenance.MEASURED -> "実測"
        null -> "合成/実測$UNKNOWN"
    }
}
