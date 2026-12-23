package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.AdapterSetting
import io.github.zawa356.romlogger.core.vehicle.AdapterSettingResult
import io.github.zawa356.romlogger.core.vehicle.DroppedRecords
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFacts
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFailure
import io.github.zawa356.romlogger.core.vehicle.LinkFault
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DiagnosticsShareTextTest {
    private val app = ShareAppInfo("0.1.0-daily", 100)

    private fun connection(status: DiagStatus = DiagStatus.OK, issue: DiagIssue? = null, synthetic: Boolean = true): ConnectionDiagnostics {
        val stages = DiagStageId.entries.map { DiagStage(it, status, issue) }
        return ConnectionDiagnostics(stages, stages.firstOrNull { status == DiagStatus.FAILED }, synthetic)
    }

    private fun assertAllowed(text: String) {
        val lines = text.lines()
        assertTrue(lines.size <= 28, "${lines.size} lines")
        val status = "(未実施|対象外|待機|完了|失敗)(（(${DiagIssue.entries.joinToString("|") { it.name }})）)?"
        val stage = "(USB検出|USB許可|アダプター|定義|ECU初回応答|記録|同期): $status"
        val ch = "(ECU|GNSS|IMU)(・(ECU|GNSS|IMU))*"
        val n = "([0-9]+件|不明)"
        val err = "(${DiagIssue.entries.joinToString("|") { Regex.escape(DiagnosticsText.issueText(it)) }})"
        val allowed = listOf(
            "RomLogger 診断メモ", "アプリ版: (不明|[0-9.]+(-rc\\.[0-9]+)?(-updatetest[0-9])?(-[a-z]+)?)（-?[0-9]+）", "現在の入力: (合成|実測)", "最初に確認する段階: (なし|$stage)",
            "\\[接続の段階\\]", "\\[直近の記録\\]", stage,
            "直前のECU通信エラー: (INIT|POLL) [A-Z_]+( (${LinkFault.entries.joinToString("|")}))?( partial=[0-9]+)?( (P1_MAX|P3_MIN|P4_MIN|DATA_BITS|PARITY)=(ok|err[0-9]*|noreply))* tx=[0-9]+ send=[0-9]+ms rx=[0-9]+ drop=(0|[0-9A-F]{2}x[0-9]+\\([0-9-]+\\)(,[0-9A-F]{2}x[0-9]+\\([0-9-]+\\))*)", "直近の記録: (まだありません|不明（読み取れませんでした）)",
            "記録時間: (不明|([0-9]+時間)?([0-9]+分)?[0-9]+秒(（最後の記録まで）)?)",
            "終わり方: (正常に停止|端末への保存に失敗して終了|途中で中断（停止の記録なし）|不明（停止の記録が端末に残っていません）)",
            "(ECU|GNSS|IMU)の記録（(合成|実測|合成/実測不明)）: $n(（一度も取得できず）|（端末に残っていない記録があります）)?", "記録件数: 不明",
            "ECUの到達段階: (値を記録|応答あり、値の記録なし|応答なし|不明)", "ECUのエラー: $err(、$err)*",
            "欠測: (あり|なし|不明)", "切断: (不明|なし|あり（$ch）(、${ch}は不明)?|${ch}は不明、ほかはなし)", "取りこぼし: (なし|不明|あり（([0-9]+件|件数不明)）)",
            "この記録の同期: 送信済み $n／未送信 $n／端末内のみ $n(（GNSS送信OFFなどで送らない記録）)?／隔離 $n",
            "端末全体の未送信（全記録の合計）: $n", "※位置、日時、車両や端末の識別子、接続先、計測値は含みません。",
        ).map(::Regex)
        lines.forEach { l -> assertTrue(allowed.any { it.matches(l) }, "not on the allow-list: $l") }
    }

    @Test fun plantedSecretsNeverAppear() {
        val secrets = listOf("35.6812", "139.7671", "https://secret.example/x", "tok_CANARY", "JF1BP5CANARY00001", "CanaryException",
            "canary-profile", "rec-canary", "run-canary", "seg-canary", "rev-canary", "dev-canary", "veh-canary", "1700000000123", "1700000012345", "fp-canary")
        val blob = secrets.joinToString(" ")
        val db = JdbcSqlDriver()
        SqliteSpool(db, Clock { 0 })
        db.execute("INSERT INTO runs VALUES ('run-canary',1700000000123,1700000012345,'dev-canary','veh-canary')")
        db.execute("INSERT INTO profile_revisions VALUES ('rev-canary','canary-profile',1,'fp-canary',?,1700000000123,NULL)",
            listOf("[{\"parameterId\":\"$blob\",\"name\":\"$blob\",\"unit\":\"$blob\",\"channel\":\"ECU\"},{\"channel\":\"$blob\"}]"))
        db.execute("INSERT INTO segments VALUES ('seg-canary','run-canary','rev-canary',1700000000123)")
        val junk = "\"channel\":\"ECU\",\"provenance\":\"MEASURED\",\"x\":\"$blob\""
        val events = listOf(
            "logging_start" to "{\"sources\":[{$junk},{\"channel\":\"$blob\",\"provenance\":\"$blob\"}],\"run_id\":\"$blob\"}",
            "source_state" to "{$junk,\"status\":\"RUNNING\",\"detail\":\"$blob\"}",
            "source_state" to "{$junk,\"status\":\"ERROR\",\"detail\":\"$blob\"}",
            "source_state" to "{\"channel\":\"$blob\",\"status\":\"$blob\"}",
            "values_missing" to "{\"missing\":{\"$blob\":\"$blob\"}}",
            "queue_drop" to "not json $blob",
            blob to blob,
            null to blob,
            "logging_stop" to "{\"drop_count\":\"$blob\"}",
        )
        events.forEachIndexed { i, (type, data) ->
            db.execute(
                "INSERT INTO records VALUES (?,'run-canary','seg-canary',?,?,?,'MEASURED',1700000000123,'rev-canary',?,?,?,'SENDABLE',?,1,1700000000123,?,1700000000123)",
                listOf("rec-canary-$i", i, if (type == null) "OBSERVATION" else "EVENT", if (type == null) "GNSS" else "AGENT", blob, type, data,
                    if (i % 2 == 0) "QUARANTINED" else "PENDING", blob),
            )
        }
        val run = RunSummaryReader(db).lastFinished(null)
        val s = assertIs<LastRun.Found>(run).summary
        assertEquals(Tri.YES, s.channels.first { it.channel == ChannelKind.ECU }.disconnected)
        assertEquals(Tri.YES, s.valuesMissing)
        for (version in listOf(blob, "https://a.b", "1.2.3\ntok_CANARY", "1.2.3-JF1", "0.1.0-daily")) {
            val text = DiagnosticsShareText.build(ShareAppInfo(version, 100), connection(DiagStatus.FAILED, DiagIssue.ECU_NO_RESPONSE), run, 7)
            assertAllowed(text)
            secrets.forEach { assertFalse(text.contains(it, ignoreCase = true), it) }
            assertFalse(Regex("[0-9]{8,}|[0-9]+\\.[0-9]{3,}|[0-9]{4}-[0-9]{2}|://").containsMatchIn(text))
            assertTrue(text.contains("アプリ版: " + (if (version == "0.1.0-daily") version else "不明") + "（100）"))
        }
        db.close()
    }

    @Test fun lastEcuLinkFailureIsSharedAsCountersOnly() {
        val failure = EcuLinkFailure(EcuLinkFailure.Phase.POLL, SsmErrorKind.TIMEOUT, 0, EcuLinkFacts(
            listOf(AdapterSetting(AdapterSetting.Name.P1_MAX, AdapterSettingResult.ACCEPTED),
                AdapterSetting(AdapterSetting.Name.P4_MIN, AdapterSettingResult.REFUSED, 15)),
            6, 36, 57, listOf(DroppedRecords(0x80, 6, 4, 4), DroppedRecords(0x10, 2, 4, 6))))
        val text = DiagnosticsShareText.build(app, connection(), LastRun.None, 0, failure)
        assertAllowed(text)
        assertTrue("直前のECU通信エラー: POLL TIMEOUT partial=0 P1_MAX=ok P4_MIN=err15 tx=6 send=36ms rx=57 drop=80x6(4),10x2(4-6)" in text.lines(), text)
        for (fault in LinkFault.entries) {
            val t = DiagnosticsShareText.build(app, connection(), LastRun.None, 0, failure.copy(kind = SsmErrorKind.TRANSPORT, partialBytes = null, fault = fault))
            assertAllowed(t)
            assertTrue("直前のECU通信エラー: POLL TRANSPORT ${fault.name} P1_MAX=ok" in t, t)
        }
        assertFalse("ECU通信エラー" in DiagnosticsShareText.build(app, connection(), LastRun.None, 0))
    }

    @Test fun versionNamesOfEveryBuildAreShownAndOthersAreNot() {
        fun shown(version: String) = DiagnosticsShareText.build(ShareAppInfo(version, 100), connection(), LastRun.None, 0)
            .also(::assertAllowed).lines()[1].removePrefix("アプリ版: ").removeSuffix("（100）")
        for (base in listOf("0.1.0", "0.1.0-rc.1", "12.3.4-rc.10", "0.1.0-rc.1-updatetest1", "0.1.0-updatetest2"))
            for (suffix in listOf("", "-debug", "-daily", "-fieldtest")) assertEquals(base + suffix, shown(base + suffix))
        for (bad in listOf("0.1.0-rc", "0.1.0-rc.0", "0.1.0-rc.01", "0.1.0-rc.1.2", "0.1.0-rc.12345", "0.1.0-rc.1-canary", "0.1.0-daily-rc.1", "0.1.0-rc.1\n", "local"))
            assertEquals("不明", shown(bad))
    }

    @Test fun everyCombinationIsOnTheAllowList() {
        for (issue in DiagIssue.entries) for (st in DiagStatus.entries)
            assertAllowed(DiagnosticsShareText.build(app, connection(st, issue, false), LastRun.None, null))
        assertAllowed(DiagnosticsShareText.build(app, connection(), LastRun.Unavailable, 3))
        for (end in RunEnd.entries) for (a in Tri.entries) for (b in Tri.entries) for (n in listOf(null, 0L, 12L)) for (p in Provenance.entries + null)
            assertAllowed(DiagnosticsShareText.build(app, connection(), LastRun.Found(summary(end, a, b, n, p)), n))
        for (reach in EcuReach.entries) assertAllowed(DiagnosticsShareText.build(app, connection(), LastRun.Found(
            summary(RunEnd.STOPPED, Tri.NO, Tri.NO, 0, null).copy(ecuReach = reach, ecuIssues = DiagIssue.entries)), 0))
    }

    private fun summary(end: RunEnd, a: Tri, b: Tri, n: Long?, p: Provenance?) = RunSummary(
        "run-secret", end, n?.times(400_000),
        listOf(ChannelSummary(ChannelKind.ECU, n, p, a, b), ChannelSummary(ChannelKind.GNSS, n, p, b, a), ChannelSummary(ChannelKind.IMU, n, p, a, a)),
        a, b, n, RunSyncCounts(1, n, 0, n ?: 0), n == null,
    )

    @Test fun sampleText() {
        val run = LastRun.Found(RunSummary(
            "run-secret", RunEnd.STOPPED, 312_000,
            listOf(ChannelSummary(ChannelKind.ECU, 1480, Provenance.SYNTHETIC, Tri.YES, Tri.NO),
                ChannelSummary(ChannelKind.GNSS, 310, Provenance.MEASURED, Tri.NO, Tri.NO), ChannelSummary(ChannelKind.IMU, 0, Provenance.MEASURED, Tri.NO, Tri.YES)),
            Tri.NO, Tri.NO, 0, RunSyncCounts(120, 1375, 0, 310), false,
        ))
        val text = DiagnosticsShareText.build(app, connection(), run, 245)
        println(text)
        assertAllowed(text)
        assertTrue(text.startsWith("RomLogger 診断メモ\nアプリ版: 0.1.0-daily（100）\n現在の入力: 合成\n"))
        assertTrue(text.contains("記録時間: 5分12秒") && text.contains("ECUの記録（合成）: 1480件") && text.contains("GNSSの記録（実測）: 310件"))
        assertTrue(text.contains("IMUの記録（実測）: 0件（一度も取得できず）") && text.contains("切断: あり（ECU）"))
    }

    @Test fun unknownIsNeverZero() {
        val lines = RunSummaryText.lines(LastRun.Found(summary(RunEnd.UNKNOWN, Tri.UNKNOWN, Tri.UNKNOWN, null, null)), null).toMap()
        assertEquals("不明", lines["記録時間"]); assertEquals("不明", lines["欠測"]); assertEquals("不明", lines["切断"])
        assertEquals("不明", lines["端末全体の未送信（全記録の合計）"])
        assertTrue(lines.getValue("この記録の同期").startsWith("送信済み 不明／"))
    }
}
