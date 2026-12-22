package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.vehicle.EcuLinkFailure

/** App build facts of the shared text. [versionName] is printed only when it looks like a version. */
data class ShareAppInfo(val versionName: String, val versionCode: Int)

/**
 * Short text the user previews and shares explicitly (S8-B). Allow-list by construction: every line is made of
 * fixed Japanese labels, enum names, integers and durations. The only strings that reach this object are the
 * app version, which must match [VERSION], and [RunSummary.runId], which is never read.
 */
object DiagnosticsShareText {
    /** X.Y.Z or X.Y.Z-rc.N, then the CI update-test and build type suffixes (app/build.gradle.kts). */
    private val VERSION = Regex(
        "[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(-rc\\.[1-9][0-9]{0,3})?(-updatetest[0-9])?(-(debug|daily|fieldtest))?",
    )

    fun build(
        app: ShareAppInfo, connection: ConnectionDiagnostics, lastRun: LastRun, devicePending: Long?,
        lastEcuFailure: EcuLinkFailure? = null,
    ): String =
        buildList {
            add("RomLogger 診断メモ")
            add("アプリ版: ${app.versionName.takeIf(VERSION::matches) ?: "不明"}（${app.versionCode}）")
            add("現在の入力: ${if (connection.synthetic) "合成" else "実測"}")
            add("最初に確認する段階: ${connection.firstBlocked?.let(::stage) ?: "なし"}")
            add("[接続の段階]")
            connection.stages.forEach { add(stage(it)) }
            lastEcuFailure?.let { add("直前のECU通信エラー: ${it.summary()}") }
            add("[直近の記録]")
            RunSummaryText.lines(lastRun, devicePending).forEach { (label, value) -> add("$label: $value") }
            add("※位置、日時、車両や端末の識別子、接続先、計測値は含みません。")
        }.joinToString("\n")

    private fun stage(s: DiagStage): String =
        "${label(s.id)}: ${label(s.status)}" + (s.issue?.let { "（${it.name}）" } ?: "")

    private fun label(id: DiagStageId) = when (id) {
        DiagStageId.USB_DETECTED -> "USB検出"
        DiagStageId.USB_PERMISSION -> "USB許可"
        DiagStageId.ADAPTER -> "アダプター"
        DiagStageId.DEFINITION -> "定義"
        DiagStageId.ECU_FIRST_RESPONSE -> "ECU初回応答"
        DiagStageId.RECORDING -> "記録"
        DiagStageId.SYNC -> "同期"
    }

    private fun label(status: DiagStatus) = when (status) {
        DiagStatus.NOT_RUN -> "未実施"
        DiagStatus.NOT_APPLICABLE -> "対象外"
        DiagStatus.WAITING -> "待機"
        DiagStatus.OK -> "完了"
        DiagStatus.FAILED -> "失敗"
    }
}
