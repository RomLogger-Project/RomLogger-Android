package io.github.zawa356.romlogger.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The gauges must not move when a value gets longer or a message appears (rc.3 on the car: 32 px jumps). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths
class MeterHeaderTest {
    @get:Rule val compose = createComposeRule()
    private val now = 1_700_000_000_000L

    private fun state(
        logger: LoggerState = LoggerState.LOGGING,
        pending: Long = 0,
        phase: SyncPhase = SyncPhase.IDLE,
        cautions: List<String> = emptyList(),
        link: String = "読取中",
        message: String? = null,
        blockers: List<String> = emptyList(),
        usb: String? = "USB接続",
        elapsedMs: Long = 5_000,
        observedAgeMs: Long = 100,
        ackAgeMs: Long = 900,
        drops: Long = 0,
        writeFailure: String? = null,
    ) = MeterUiStateBuilder.build(
        MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = logger, runId = "00000000-0000-4000-8000-000000000000", recentHz = 1.9,
            sources = ChannelKind.entries.associateWith { SourceState(SourceStatus.RUNNING) },
            lastObservedAtMs = now - observedAgeMs, dropCount = drops, writeFailure = writeFailure,
        ),
        SpoolStats(pending, 1000, 0, null), SyncStatus(phase, lastAckAtMs = now - ackAgeMs), BuiltInDisplayPresets.resolve("standard"),
        usb, emptyList(), now, cautions = cautions, measurement = listOf(MeasurementChip("計測: 端末設定", false)),
        profileName = "Vehicle First Check", runStartedAtMs = now - elapsedMs,
        vehicle = VehicleUi(mode = VehicleSourceMode.OPENPORT, linkLine = link, message = message, startBlockers = blockers),
    )

    private val threeCautions = listOf("位置権限なし: GNSS未記録（ECU/IMUは継続）", "通知権限なし: 記録中の通知を表示できません", "電池の最適化が有効です")
    private val states = listOf(
        state(),
        state(pending = 99),
        state(pending = 4321, phase = SyncPhase.SENDING),
        state(pending = 1_234_567, phase = SyncPhase.BACKOFF, elapsedMs = 40_000_000, ackAgeMs = 3_600_000),
        state(usb = "USB接続（OpenPort） / 自動開始"),
        state(cautions = threeCautions, message = "ECU の読取を停止しました（GNSS/IMU の記録は継続）。再開は記録を停止してから開始し直してください"),
        state(link = "ECU 再接続待ち: ECU stopped responding (TIMEOUT) [read]", observedAgeMs = 65_000, drops = 12),
        state(writeFailure = "disk full", cautions = threeCautions),
        state(logger = LoggerState.STOPPED, blockers = listOf("定義ファイルが読み込まれていません", "OpenPort が接続されていません", "車両読取の安全確認（初回のみ）")),
        state(logger = LoggerState.ERROR),
    )

    private fun assertGaugesNeverMove() {
        var shown by mutableStateOf(states.first())
        compose.setContent { RomLoggerTheme { MeterScreen(shown, onOpenSettings = {}) } }
        val bounds = ArrayList<DpRect>()
        for (s in states) {
            shown = s
            compose.waitForIdle()
            bounds += compose.onNodeWithTag(METER_GAUGES_TAG).getUnclippedBoundsInRoot()
            compose.onNodeWithText(loggerLabel(s.loggerState)).assertIsDisplayed()
            val message = statusMessage(s).text + " ›" // may stand on two lines
            compose.onNode(SemanticsMatcher(message) { n ->
                n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.filterNot(Char::isWhitespace) == message.filterNot(Char::isWhitespace) }
            }).assertIsDisplayed()
        }
        assertEquals(List(states.size) { bounds.first() }, bounds)
    }

    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    @Test fun gaugesNeverMoveOnTheHeadUnit() = assertGaugesNeverMove()

    @Config(qualifiers = "w853dp-h480dp-land-hdpi")
    @Test fun gaugesNeverMoveOnASmallerHeadUnit() = assertGaugesNeverMove()

    @Config(qualifiers = "w411dp-h891dp-port-xxhdpi")
    @Test fun gaugesNeverMoveOnAPhone() = assertGaugesNeverMove()

    /** rc.3 on the car: three rows of status took the room of the meter. */
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    @Test fun theGaugesKeepMostOfTheHeadUnit() {
        compose.setContent { RomLoggerTheme { MeterScreen(state(cautions = threeCautions), onOpenSettings = {}) } }
        val b = compose.onNodeWithTag(METER_GAUGES_TAG).getUnclippedBoundsInRoot()
        assertTrue("$b", b.bottom - b.top >= 800.dp * 0.9f)
    }

    @Test fun theMostImportantProblemIsToldInFewWords() {
        fun text(s: MeterUiState) = statusMessage(s).text
        assertEquals("正常", text(state()))
        assertEquals("準備完了", text(state(logger = LoggerState.STOPPED)))
        assertEquals("記録を保存できません", text(state(writeFailure = "disk full", cautions = threeCautions, drops = 3)))
        assertEquals("位置権限なし", text(state(cautions = threeCautions)))
        assertEquals("ECU の読取を停止しました", text(states[5]))
        assertEquals("開始前に必要: 定義ファイルが読み込まれていません ほか2件", text(states[8]))
        // Records wait on the device during a short loss of the network: nothing to tell yet.
        assertEquals("正常", text(state(pending = 40, phase = SyncPhase.BACKOFF, ackAgeMs = 20_000)))
        assertEquals("送信待ち 900件", text(state(pending = 900, phase = SyncPhase.BACKOFF, ackAgeMs = 120_000)))
        assertEquals("データが届いていません", text(state(observedAgeMs = 65_000)))
    }

    @Test fun messagesAreCutAtTheirFirstClause() {
        assertEquals("ECU 待機中", shortText("ECU 待機中（エンジン始動後に自動で読取）"))
        assertEquals("ECU 再接続待ち", shortText("ECU 再接続待ち: ECU stopped responding (TIMEOUT) [read]"))
        assertEquals("位置: おおよそのみ", shortText("位置: おおよそのみ→GNSS未記録（正確な位置の許可が必要）"))
    }
}
