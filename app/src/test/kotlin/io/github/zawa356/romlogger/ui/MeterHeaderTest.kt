package io.github.zawa356.romlogger.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import org.junit.Assert.assertNull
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
            compose.onNodeWithText("未送信 ${s.sync.pendingRecords}").assertIsDisplayed()
            compose.onNodeWithText("ECU接続: ${s.vehicle!!.linkLine}").assertIsDisplayed()
            headerItems(s).cautions.firstOrNull()?.let { compose.onNodeWithText(it.text).assertIsDisplayed() }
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
        assertTrue("$b", b.bottom - b.top >= 800.dp * 0.83f)
    }

    @Config(qualifiers = "w853dp-h480dp-land-hdpi")
    @Test fun itemsThatDoNotFitAreCounted() {
        val meter = state(writeFailure = "disk full", cautions = threeCautions, message = "ECU の読取を停止しました", drops = 12)
        compose.setContent { RomLoggerTheme { MeterScreen(meter, onOpenSettings = {}) } }
        compose.onNodeWithText("保存失敗: disk full").assertIsDisplayed()
        val counts = compose.onAllNodesWithText("ほか", substring = true).fetchSemanticsNodes()
            .map { n -> n.config[SemanticsProperties.Text].joinToString("") { it.text } }
        assertTrue("$counts", counts.isNotEmpty() && counts.all { Regex("ほか[1-9]\\d?件").matches(it) })
    }

    @Test fun fitLinesKeepsRoomForTheCountOnlyWhenNeeded() {
        assertEquals(FittedLines(listOf(0 to 0, 0 to 45, 1 to 0), null), fitLines(listOf(40, 55, 100), width = 100, lines = 2, gap = 5, moreWidth = 20))
        // The third item would fit alone, but not together with the count of the fourth.
        assertEquals(FittedLines(listOf(0 to 0, 0 to 35), 65), fitLines(listOf(30, 25, 30, 50), width = 100, lines = 1, gap = 5, moreWidth = 20))
        assertNull(fitLines(emptyList(), width = 100, lines = 1, gap = 5, moreWidth = 20).moreAt)
    }
}
