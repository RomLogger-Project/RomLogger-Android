package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.model.ProfileRevision
import kotlinx.coroutines.flow.StateFlow

/**
 * Single-writer measurement session (T02 implements `SessionManager`).
 * Thread-safe; start/stop may be called from any thread.
 */
interface MeasurementSession {
    val snapshot: StateFlow<SessionSnapshot>

    /** Starts a new run with a first segment. No-op if already logging. */
    fun start(revision: ProfileRevision, sources: List<SourceBinding>)

    /** New immutable revision -> new segment in the same run; past data untouched. */
    fun switchProfile(revision: ProfileRevision, sources: List<SourceBinding>)

    /**
     * S8-C (#66): as above, but only while [expectedRunId] is still the current run (null = any). A
     * change prepared for one run is thereby never applied to the run started after it. The default
     * is a plain check; [SessionManager] checks atomically with start/stop.
     */
    fun switchProfile(revision: ProfileRevision, sources: List<SourceBinding>, expectedRunId: String?) {
        if (expectedRunId != null && snapshot.value.runId != expectedRunId) return
        switchProfile(revision, sources)
    }

    /** Stops sources, flushes the queue, writes logging_stop, ends the run. */
    fun stop()

    /**
     * S6 review (a67efd1): true once at least one ECU observation with a value of [runId] /
     * [profileRevisionId] was actually written to the spool (append succeeded). Queued, dropped or
     * failed writes do not count. Implementations that cannot tell answer false (never success).
     */
    fun ecuValuePersisted(runId: String, profileRevisionId: String): Boolean = false
}

data class SourceBinding(val source: AcquisitionSource, val request: AcquisitionRequest)

/** UI/service facing start/stop control (T06 implements via the foreground service). */
interface LoggerControl {
    fun requestStart()
    fun requestStop()
}
