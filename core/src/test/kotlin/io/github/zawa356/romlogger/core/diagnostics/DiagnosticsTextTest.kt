package io.github.zawa356.romlogger.core.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsTextTest {
    private fun diagnostics(blocked: DiagStage?, recording: DiagStatus) = ConnectionDiagnostics(
        DiagStageId.entries.map { id ->
            blocked?.takeIf { it.id == id } ?: DiagStage(id, if (id == DiagStageId.RECORDING) recording else DiagStatus.OK)
        }, blocked, synthetic = false)

    @Test fun everyIssueHasAShortTextAndAnAction() {
        for (i in DiagIssue.entries) {
            val t = DiagnosticsText.issueText(i)
            val a = DiagnosticsText.action(i)
            assertTrue(t.isNotBlank() && t.length <= 32, "$i: $t (${t.length})")
            assertTrue(a.isNotBlank() && a.length <= 75, "$i: $a (${a.length})")
            assertFalse(t.contains(i.name) || a.contains(i.name))
        }
        assertEquals(DiagIssue.entries.size, DiagIssue.entries.map { DiagnosticsText.issueText(it) }.toSet().size, "texts are distinct")
    }

    @Test fun actionsNeverSuggestUnsafeSteps() {
        val unsafe = listOf("強制", "無視", "繰り返", "何度も", "書き込", "書込", "リセット", "消去", "ファームウェアを更新", "走行")
        for (i in DiagIssue.entries) {
            val a = DiagnosticsText.action(i).replace("プリセット", "")
            assertTrue(unsafe.none { it in a }, "$i: $a")
        }
    }

    @Test fun labels() {
        assertEquals(listOf("未実施", "対象外", "待機", "完了", "失敗"), DiagStatus.entries.map { DiagnosticsText.statusLabel(it) })
        val stages = DiagStageId.entries.map { DiagnosticsText.stageLabel(it) }
        assertEquals(stages.size, stages.toSet().size)
        assertTrue(stages.all { it.isNotBlank() && it.length <= 6 })
    }

    @Test fun headlines() {
        fun h(b: DiagStage?, rec: DiagStatus, running: Boolean) = DiagnosticsText.headline(diagnostics(b, rec), running)
        assertEquals("記録中です（端末内に保存しています）", h(null, DiagStatus.OK, true))
        assertEquals("準備完了。記録を開始できます",
            h(DiagStage(DiagStageId.RECORDING, DiagStatus.NOT_RUN, DiagIssue.READY_TO_START), DiagStatus.NOT_RUN, false))
        assertEquals("USB検出・失敗: OpenPortが接続されていません",
            h(DiagStage(DiagStageId.USB_DETECTED, DiagStatus.FAILED, DiagIssue.USB_NO_DEVICE), DiagStatus.NOT_RUN, false))
        assertEquals("記録中です（ECU以外）: ECUの応答が途絶えました",
            h(DiagStage(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.FAILED, DiagIssue.ECU_NO_RESPONSE), DiagStatus.OK, true))
        assertEquals("記録中です（同期のみ失敗）: Serverの認証に失敗しました",
            h(DiagStage(DiagStageId.SYNC, DiagStatus.FAILED, DiagIssue.SYNC_AUTH_FAILED), DiagStatus.OK, true))
    }
}
