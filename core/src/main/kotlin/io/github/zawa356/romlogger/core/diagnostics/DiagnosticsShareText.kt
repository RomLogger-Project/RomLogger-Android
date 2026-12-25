package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.i18n.tr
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
            add(tr("RomLogger 診断メモ"))
            add(tr("アプリ版: {0}（{1}）", app.versionName.takeIf(VERSION::matches) ?: tr("不明"), app.versionCode))
            add(tr("現在の入力: {0}", if (connection.synthetic) tr("合成") else tr("実測")))
            add(tr("最初に確認する段階: {0}", connection.firstBlocked?.let(::stage) ?: tr("なし")))
            add(tr("[接続の段階]"))
            connection.stages.forEach { add(stage(it)) }
            lastEcuFailure?.let { add(tr("直前のECU通信エラー: {0}", it.summary())) }
            add(tr("[直近の記録]"))
            RunSummaryText.lines(lastRun, devicePending).forEach { (label, value) -> add("$label: $value") }
            add(tr("※位置、日時、車両や端末の識別子、接続先、計測値は含みません。"))
        }.joinToString("\n")

    private fun stage(s: DiagStage): String =
        "${label(s.id)}: ${label(s.status)}" + (s.issue?.let { tr("（{0}）", it.name) } ?: "")

    private fun label(id: DiagStageId) = when (id) {
        DiagStageId.USB_DETECTED -> tr("USB検出")
        DiagStageId.USB_PERMISSION -> tr("USB許可")
        DiagStageId.ADAPTER -> tr("アダプター")
        DiagStageId.DEFINITION -> tr("定義")
        DiagStageId.ECU_FIRST_RESPONSE -> tr("ECU初回応答")
        DiagStageId.RECORDING -> tr("記録")
        DiagStageId.SYNC -> tr("同期")
    }

    private fun label(status: DiagStatus) = when (status) {
        DiagStatus.NOT_RUN -> tr("未実施")
        DiagStatus.NOT_APPLICABLE -> tr("対象外")
        DiagStatus.WAITING -> tr("待機")
        DiagStatus.OK -> tr("完了")
        DiagStatus.FAILED -> tr("失敗")
    }
}
