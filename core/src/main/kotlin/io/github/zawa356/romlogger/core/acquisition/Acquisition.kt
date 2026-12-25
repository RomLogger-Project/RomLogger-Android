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
data class AcquisitionRequest(val parameterIds: List<String>, val targetHz: Double) {
    companion object {
        /** ECU only: no fixed rate, the next request follows the answer at once. */
        const val FASTEST = 0.0
    }
}

/** Latest value per parameter for the UI, independent of persistence. */
data class LatestValue(
    val value: ParamValue,
    val channel: ChannelKind,
    val provenance: Provenance,
    val capturedAtMs: Long,
)

/** Smallest and largest value of one parameter since the run started (or since they were cleared). */
data class ValuePeak(val min: Double, val max: Double) {
    fun with(v: Double): ValuePeak = if (v in min..max) this else ValuePeak(minOf(min, v), maxOf(max, v))
}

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
    /**
     * Derived single-sensor revisions (GNSS/IMU) of the current segment set, in addition to
     * [profileRevisionId] (primary). Empty when not logging. S5: lets a remote apply report
     * name every revision that actually carries the applied plan's observations.
     */
    val sensorProfileRevisionIds: Map<ChannelKind, String> = emptyMap(),
    /** Device time the current segment set began; values captured earlier belong to a previous segment. */
    val segmentStartedAtMs: Long? = null,
    /** From every received sample, not only the ones the screen happened to draw. */
    val peaks: Map<String, ValuePeak> = emptyMap(),
)
