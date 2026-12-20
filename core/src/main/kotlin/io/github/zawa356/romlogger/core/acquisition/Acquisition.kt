package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import kotlinx.coroutines.flow.StateFlow

/** Callback a source uses to hand over observations. Must be cheap and non-blocking. */
fun interface ObservationSink {
    fun onObservation(observation: RawObservation)
}

enum class SourceStatus { IDLE, CONNECTING, RUNNING, UNAVAILABLE, PERMISSION_DENIED, UNSUPPORTED, ERROR }

data class SourceState(val status: SourceStatus, val detail: String? = null)

/**
 * A producer of observations (mock ECU, real ECU adapter, Android GNSS/IMU, mock sensors).
 * Implementations must label [provenance] truthfully and never fabricate missing values.
 */
interface AcquisitionSource {
    val channel: ChannelKind
    val provenance: Provenance
    val state: StateFlow<SourceState>
    /** Parameter IDs this source will try to produce for the given request. */
    fun start(request: AcquisitionRequest, sink: ObservationSink)
    fun stop()
}

/** What to acquire: parameter IDs and target rate for one channel. */
data class AcquisitionRequest(val parameterIds: List<String>, val targetHz: Double)

/** Latest value per parameter for the UI, independent of persistence. */
data class LatestValue(
    val value: ParamValue,
    val channel: ChannelKind,
    val provenance: Provenance,
    val capturedAtMs: Long,
)

enum class LoggerState { NOT_STARTED, STARTING, LOGGING, STOPPED, ERROR }

/** Snapshot published by the session manager for UI/service/status reporting. */
data class SessionSnapshot(
    val loggerState: LoggerState,
    val runId: String?,
    val segmentId: String?,
    val profileRevisionId: String?,
    val latest: Map<String, LatestValue>,
    val sources: Map<ChannelKind, SourceState>,
    val lastObservedAtMs: Long?,
    val recentHz: Double?,
    val dropCount: Long,
    val writeFailure: String?,
)
