package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.config.display.WidgetStateResolver
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncStatus

data class SourceChip(val channel: ChannelKind, val status: SourceStatus, val detail: String?)

data class SyncUi(
    /** Null when no sync runner is wired (shown as 未構成). */
    val phase: SyncPhase?,
    /** Null when spool stats are unknown. */
    val pendingRecords: Long?,
    val quarantined: Long,
    /** Non-null only in AUTH_FAILED; never contains the token. */
    val authError: String?,
    val lastError: String?,
    val lastAckAtMs: Long?,
    /** Age of the last ACK at build time; null when never acknowledged. */
    val lastAckAgeMs: Long? = null,
)

/** Everything the meter screen renders. Built by [MeterUiStateBuilder]; pure data. */
data class MeterUiState(
    val loggerState: LoggerState,
    /** First 8 chars of the run ID, null before a run exists. */
    val runShortId: String?,
    val presetId: String,
    val presetName: String,
    val widgets: List<WidgetDisplay>,
    val sources: List<SourceChip>,
    /** True when any shown widget value, or any latest value in the session, is SYNTHETIC. */
    val anySynthetic: Boolean,
    val recentHz: Double?,
    val dropCount: Long,
    val writeFailure: String?,
    val lastObservedAgeMs: Long?,
    val sync: SyncUi,
    val usbAttach: String?,
    val notes: List<String>,
    /** Runtime problems that reduce what is recorded (e.g. no location permission). */
    val cautions: List<String> = emptyList(),
    /** S5: measurement configuration in effect, last remote request, missing/stale counts. */
    val measurement: List<MeasurementChip> = emptyList(),
)

object MeterUiStateBuilder {
    fun emptySnapshot(): SessionSnapshot = SessionSnapshot(
        loggerState = LoggerState.NOT_STARTED, runId = null, segmentId = null, profileRevisionId = null,
        latest = emptyMap(), sources = emptyMap(), lastObservedAtMs = null, recentHz = null,
        dropCount = 0, writeFailure = null,
    )

    fun build(
        snapshot: SessionSnapshot,
        spoolStats: SpoolStats?,
        syncStatus: SyncStatus?,
        preset: DisplayPreset,
        usbAttach: String?,
        notes: List<String>,
        nowMs: Long,
        cautions: List<String> = emptyList(),
        measurement: List<MeasurementChip> = emptyList(),
    ): MeterUiState {
        val widgets = WidgetStateResolver.resolveAll(preset, snapshot.latest, nowMs)
        val anySynthetic = widgets.any { it.provenance == Provenance.SYNTHETIC } ||
            snapshot.latest.values.any { it.provenance == Provenance.SYNTHETIC }
        val sources = ChannelKind.entries.mapNotNull { ch ->
            snapshot.sources[ch]?.let { SourceChip(ch, it.status, it.detail) }
        }
        val sync = SyncUi(
            phase = syncStatus?.phase,
            pendingRecords = spoolStats?.pendingRecords,
            quarantined = maxOf(syncStatus?.quarantined ?: 0, spoolStats?.quarantinedRecords ?: 0),
            authError = if (syncStatus?.phase == SyncPhase.AUTH_FAILED) (syncStatus?.lastError ?: "認証失敗") else null,
            lastError = syncStatus?.lastError,
            lastAckAtMs = syncStatus?.lastAckAtMs,
            lastAckAgeMs = syncStatus?.lastAckAtMs?.let { (nowMs - it).coerceAtLeast(0) },
        )
        return MeterUiState(
            loggerState = snapshot.loggerState,
            runShortId = snapshot.runId?.take(8),
            presetId = preset.presetId,
            presetName = preset.name,
            widgets = widgets,
            sources = sources,
            anySynthetic = anySynthetic,
            recentHz = snapshot.recentHz,
            dropCount = snapshot.dropCount,
            writeFailure = snapshot.writeFailure,
            lastObservedAgeMs = snapshot.lastObservedAtMs?.let { (nowMs - it).coerceAtLeast(0) },
            sync = sync,
            usbAttach = usbAttach,
            notes = notes,
            cautions = cautions,
            measurement = measurement,
        )
    }
}
