package io.github.zawa356.romlogger.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus

/** SYNTHETIC preview values only (no real vehicle data). */
internal object SyntheticPreviewData {
    private const val NOW = 1_000_000L

    fun state(presetId: String = "standard"): MeterUiState {
        fun lv(id: String, v: Double, ch: ChannelKind = ChannelKind.ECU, age: Long = 100) =
            id to LatestValue(ParamValue(id, v), ch, Provenance.SYNTHETIC, NOW - age)
        val snapshot = MeterUiStateBuilder.emptySnapshot().copy(
            loggerState = LoggerState.LOGGING,
            runId = "00000000-0000-4000-8000-000000000000",
            latest = mapOf(
                lv("ecu.engine_speed", 3250.0), lv("ecu.boost", 85.0), lv("ecu.coolant_temp", 88.0),
                lv("ecu.iam", 1.0), lv("ecu.knock_correction", -1.4, age = 4_000),
                lv("ecu.throttle", 42.0), lv("imu.accel_x", -2.1, ChannelKind.IMU),
            ),
            sources = mapOf(
                ChannelKind.ECU to SourceState(SourceStatus.RUNNING),
                ChannelKind.GNSS to SourceState(SourceStatus.PERMISSION_DENIED),
                ChannelKind.IMU to SourceState(SourceStatus.RUNNING),
            ),
            lastObservedAtMs = NOW - 100,
            recentHz = 9.8,
        )
        return MeterUiStateBuilder.build(
            snapshot, null, SyncStatus(SyncPhase.BACKOFF), BuiltInDisplayPresets.resolve(presetId),
            usbAttach = null, notes = listOf("模擬入力"), nowMs = NOW,
        )
    }
}

@Preview(widthDp = 960, heightDp = 540, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun MeterStandardPreview() {
    RomLoggerTheme { MeterScreen(SyntheticPreviewData.state("standard"), onOpenSettings = {}) }
}

@Preview(widthDp = 960, heightDp = 540, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun MeterEnginePreview() {
    RomLoggerTheme { MeterScreen(SyntheticPreviewData.state("engine"), onOpenSettings = {}) }
}
