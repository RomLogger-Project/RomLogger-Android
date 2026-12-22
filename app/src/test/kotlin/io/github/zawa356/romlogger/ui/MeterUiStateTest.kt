package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeterUiStateTest {
    private val preset = BuiltInDisplayPresets.resolve("standard")

    @Test fun emptySessionShowsNotReceivedAndNoSyntheticBadge() {
        val s = MeterUiStateBuilder.build(MeterUiStateBuilder.emptySnapshot(), null, null, BuiltInDisplayPresets.resolve("standard"), null, emptyList(), 0)
        assertTrue(s.widgets.all { it.freshness == Freshness.NOT_RECEIVED && it.text == "未取得" })
        assertFalse(s.anySynthetic)
        assertNull(s.sync.phase)
        assertNull(s.sync.pendingRecords)
        assertNull(s.runShortId)
    }

    @Test fun syntheticValueRaisesBadgeAndStatusFieldsAreMapped() {
        val snap = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = LoggerState.LOGGING,
            runId = "0123456789abcdef",
            latest = mapOf("ecu.engine_speed" to LatestValue(ParamValue("ecu.engine_speed", 900.0), ChannelKind.ECU, Provenance.SYNTHETIC, 990)),
            sources = mapOf(ChannelKind.IMU to SourceState(SourceStatus.UNSUPPORTED), ChannelKind.ECU to SourceState(SourceStatus.RUNNING)),
            lastObservedAtMs = 990,
        )
        val stats = SpoolStats(12, 1000, 3, 2, 0, null)
        val s = MeterUiStateBuilder.build(snap, stats, SyncStatus(SyncPhase.AUTH_FAILED, lastError = "401"), preset, "attached", listOf("n"), 1000)
        assertTrue(s.anySynthetic)
        assertEquals("01234567", s.runShortId)
        assertEquals(listOf(ChannelKind.ECU, ChannelKind.IMU), s.sources.map { it.channel })
        assertEquals(12L, s.sync.pendingRecords)
        assertEquals(2L, s.sync.quarantined)
        assertEquals("401", s.sync.authError)
        assertEquals(10L, s.lastObservedAgeMs)
        assertEquals("900", s.widgets.first { it.parameterId == "ecu.engine_speed" }.text)
    }

    @Test fun measuredOnlyHasNoSyntheticBadge() {
        val snap = MeterUiStateBuilder.emptySnapshot().copy(
            latest = mapOf("gnss.speed" to LatestValue(ParamValue("gnss.speed", 1.0), ChannelKind.GNSS, Provenance.MEASURED, 0)),
        )
        val s = MeterUiStateBuilder.build(snap, null, SyncStatus(SyncPhase.IDLE), BuiltInDisplayPresets.resolve("driving"), null, emptyList(), 0)
        assertFalse(s.anySynthetic)
        assertNull(s.sync.authError)
    }

    @Test fun holderEmitsInitialState() = runTest {
        val holder = MeterStateHolder(
            backgroundScope, MutableStateFlow(MeterUiStateBuilder.emptySnapshot()), MutableStateFlow(preset), clock = { 0L },
        )
        assertEquals("standard", holder.uiState.first().presetId)
    }

    /** The app wires these inputs as polled flows, which run only while they are collected. */
    @Test fun holderKeepsThePolledInputsRunning() = runTest {
        val holder = MeterStateHolder(
            backgroundScope, MutableStateFlow(MeterUiStateBuilder.emptySnapshot()), MutableStateFlow(preset),
            spoolStats = pollingStateFlow(backgroundScope, 20) { SpoolStats(12, 1000, 3, 0, 0, null) },
            measurement = pollingStateFlow(backgroundScope, 20) { listOf(MeasurementChip("表示変更を保留中（停車後に反映）", false)) },
            profileName = pollingStateFlow(backgroundScope, 20) { "標準" },
            runStartedAtMs = pollingStateFlow(backgroundScope, 20) { 1L },
            periodMs = 20,
        )
        val s = holder.uiState.first { it.measurement.isNotEmpty() && it.sync.pendingRecords != null && it.profileName != null }
        assertEquals("表示変更を保留中（停車後に反映）", s.measurement.single().text)
        assertEquals(12L, s.sync.pendingRecords)
        assertEquals("標準", s.profileName)
    }

    @Test fun cautionsAndLastAckAgeAreShown() {
        val s = MeterUiStateBuilder.build(
            MeterUiStateBuilder.emptySnapshot(), null, SyncStatus(SyncPhase.IDLE, lastAckAtMs = 4_000), preset,
            "USB許可待ち", emptyList(), 10_000, cautions = listOf("位置権限なし"),
        )
        assertEquals(listOf("位置権限なし"), s.cautions)
        assertEquals(6_000L, s.sync.lastAckAgeMs)
        assertEquals("USB許可待ち", s.usbAttach)
        val never = MeterUiStateBuilder.build(MeterUiStateBuilder.emptySnapshot(), null, null, preset, null, emptyList(), 0)
        assertNull(never.sync.lastAckAgeMs)
        assertTrue(never.cautions.isEmpty())
    }
}

class SettingsFormTest {
    private fun input(url: String = "", dev: String = "", veh: String = "", days: String = "7") =
        SettingsFormInput(url, dev, veh, days, "engine", "standard")

    @Test fun validInputUpdatesSettings() {
        val r = SettingsForm.validate(
            input("https://example.invalid:8443/", "11111111-2222-4333-8444-555555555555", "", "30"), AppSettings(),
        ) as SettingsFormResult.Valid
        assertEquals("https://example.invalid:8443", r.settings.serverBaseUrl)
        assertEquals("11111111-2222-4333-8444-555555555555", r.settings.deviceId)
        assertNull(r.settings.vehicleId)
        assertEquals(30, r.settings.ackedRetentionDays)
        assertEquals("engine", r.settings.activeDisplayPresetId)
    }

    @Test fun emptyUrlMeansLocalOnly() {
        val r = SettingsForm.validate(input(), AppSettings(serverBaseUrl = "https://x.invalid")) as SettingsFormResult.Valid
        assertNull(r.settings.serverBaseUrl)
    }

    @Test fun rejectsHttpPathBadIdsAndDays() {
        for (bad in listOf("http://example.invalid", "https://example.invalid/api", "example.invalid", "https://user@host")) {
            assertTrue(bad, SettingsForm.validate(input(url = bad), AppSettings()) is SettingsFormResult.Invalid)
        }
        val r = SettingsForm.validate(input(dev = "abc", veh = "xyz", days = "0"), AppSettings()) as SettingsFormResult.Invalid
        assertEquals(3, r.errors.size)
        assertTrue(SettingsForm.validate(input(days = "x"), AppSettings()) is SettingsFormResult.Invalid)
    }

    @Test fun tokenRules() {
        assertTrue(SettingsForm.tokenError("") != null)
        assertTrue(SettingsForm.tokenError("a b") != null)
        assertNull(SettingsForm.tokenError("dummy-token-for-tests"))
    }


    @Test fun s6ElapsedOnlyWhileLoggingAndMissingReasons() {
        val preset = BuiltInDisplayPresets.resolve("standard")
        val snap = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = LoggerState.LOGGING, runId = "r",
            sources = mapOf(ChannelKind.ECU to SourceState(SourceStatus.ERROR), ChannelKind.GNSS to SourceState(SourceStatus.CONNECTING)),
        )
        val s = MeterUiStateBuilder.build(snap, null, null, preset, null, emptyList(), 10_000, profileName = "Standard", runStartedAtMs = 4_000)
        assertEquals(6_000L, s.runElapsedMs)
        assertEquals("Standard", s.profileName)
        assertNull(s.vehicle)
        val stopped = MeterUiStateBuilder.build(snap.copy(loggerState = LoggerState.STOPPED), null, null, preset, null, emptyList(), 10_000, runStartedAtMs = 4_000)
        assertNull(stopped.runElapsedMs)
        val rpm = s.widgets.first { it.parameterId == "ecu.engine_speed" }
        assertEquals("欠測: ECUエラー", missingReason(rpm, s.sources, s.loggerState))
        assertEquals("01:05", elapsedText(65_000))
        assertEquals("1:00:01", elapsedText(3_601_000))
        assertNull(channelOf("agent.x"))
    }
}
