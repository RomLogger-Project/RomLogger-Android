package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.isUuid
import io.github.zawa356.romlogger.core.util.rfc3339

/**
 * Builds and sends wire v1 status reports (IF-003). Independent of telemetry: a failed
 * status report changes nothing in the spool or in [SyncEngine].
 */
class StatusReporter(
    private val api: AgentApi,
    private val settings: () -> AppSettings,
    private val clock: Clock,
    private val agentVersion: String,
    /** Why nothing is recorded / the ECU is not read ([LoggerStateReason]); null = say nothing (also for an older Server). */
    private val stateReason: (SessionSnapshot) -> String? = { null },
) {
    @Volatile private var reasonRefused = false

    /** Null when device/vehicle are not provisioned (no report possible). */
    fun build(snapshot: SessionSnapshot, stats: SpoolStats): WireStatusRequest? {
        val s = settings()
        val device = s.deviceId
        val vehicle = s.vehicleId
        if (!isUuid(device) || !isUuid(vehicle)) return null
        val hz = snapshot.recentHz?.takeIf { it.isFinite() && it >= 0.0 }
        return WireStatusRequest(
            deviceId = device!!,
            vehicleId = vehicle!!,
            reportedAt = rfc3339(clock.nowMs()),
            agentVersion = agentVersion.ifBlank { "unknown" }.take(128),
            loggerState = loggerState(snapshot.loggerState),
            acquisition = WireAcquisitionStatus(
                lastObservedAt = snapshot.lastObservedAtMs?.let { rfc3339(it) },
                recentHz = hz,
                dropCount = snapshot.dropCount.coerceAtLeast(0),
            ),
            spool = WireSpoolStatus(
                unackedRecords = stats.pendingRecords.coerceAtLeast(0),
                pendingBytes = stats.pendingBytes.coerceAtLeast(0),
            ),
            runId = snapshot.runId?.takeIf { isUuid(it) },
            segmentId = snapshot.segmentId?.takeIf { isUuid(it) },
            profileRevisionId = snapshot.profileRevisionId?.takeIf { isUuid(it) },
            ecuState = snapshot.sources[ChannelKind.ECU]?.status?.name?.lowercase(),
            linkErrorCount = null,
            loggerStateReason = if (reasonRefused) null else stateReason(snapshot),
        )
    }

    /** Sends one report; returns NotConfigured without network if [build] yields null. */
    fun report(snapshot: SessionSnapshot, stats: SpoolStats): ApiResult<WireStatusResult> {
        val req = build(snapshot, stats) ?: return ApiResult.NotConfigured("device or vehicle not provisioned")
        return try {
            val r = api.postStatus(req)
            if (req.loggerStateReason != null && r is ApiResult.HttpError && r.httpStatus == 422) {
                // A Server that does not know the key drops the whole status: without it until the next restart.
                reasonRefused = true
                api.postStatus(req.copy(loggerStateReason = null))
            } else r
        } catch (e: Exception) {
            ApiResult.NetworkError("status report failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        fun loggerState(state: LoggerState): String = when (state) {
            LoggerState.NOT_STARTED -> "not_started"
            LoggerState.STARTING -> "starting"
            LoggerState.LOGGING -> "logging"
            LoggerState.STOPPED -> "stopped"
            LoggerState.ERROR -> "error"
        }
    }
}
