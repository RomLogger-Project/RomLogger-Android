package io.github.zawa356.romlogger.diagnostics

import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.BuildConfig
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.diagnostics.ConnectionEvaluator
import io.github.zawa356.romlogger.core.diagnostics.DiagnosticsInput
import io.github.zawa356.romlogger.core.diagnostics.DiagnosticsShareText
import io.github.zawa356.romlogger.core.diagnostics.LastRun
import io.github.zawa356.romlogger.core.diagnostics.RunSummaryReader
import io.github.zawa356.romlogger.core.diagnostics.ShareAppInfo
import io.github.zawa356.romlogger.core.diagnostics.ecuIssueOf
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.ui.DiagnosticsUi

/**
 * S8: collects what already exists in the app (session snapshot, vehicle facts, sync status, database)
 * for the details screen. Reading never opens USB, asks for a permission, sends to the ECU or
 * starts/reconnects a run. [read] blocks (database): call it off the main thread.
 */
class DiagnosticsSource(private val graph: AppGraph) {
    private val summaries by lazy { RunSummaryReader(graph.sqlDriver) }

    private class Cached(val run: LastRun, val key: Any, val readAtNanos: Long)
    private var cached: Cached? = null

    @Synchronized
    fun read(): DiagnosticsUi {
        val snap = graph.session.snapshot.value
        val recording = snap.loggerState == LoggerState.LOGGING || snap.loggerState == LoggerState.STARTING
        val logging = snap.loggerState == LoggerState.LOGGING
        val ecu = if (recording) snap.sources[ChannelKind.ECU] else null
        val pending = summaries.devicePending()
        val vehicle = graph.vehicle?.diagnosticFacts()
        val connection = ConnectionEvaluator.evaluate(
            DiagnosticsInput(
                loggerState = snap.loggerState,
                writeFailed = snap.writeFailure != null,
                ecuStatus = ecu?.status,
                ecuIssue = ecuIssueOf(ecu?.status, ecu?.detail),
                // The snapshot's values are cleared by every start, so they belong to the current run.
                ecuValueSeen = logging && snap.latest.values.any { it.channel == ChannelKind.ECU },
                anyObservationStored = logging && snap.runId?.let(summaries::hasObservation) == true,
                syncPhase = graph.sync.status.value.phase,
                serverRegistered = graph.connectionScope() != null,
                devicePending = pending,
                vehicle = vehicle,
                synthetic = vehicle?.syntheticEcu ?: (graph.effectiveAcquisitionMode() == AcquisitionMode.MOCK),
            ),
        )
        val lastRun = if (recording) null else lastRun(snap, pending)
        return DiagnosticsUi(
            connection = connection,
            recording = recording,
            lastRun = lastRun,
            devicePending = pending,
            shareText = lastRun?.let {
                DiagnosticsShareText.build(ShareAppInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE), connection, it, pending,
                    vehicle?.lastEcuFailure)
            },
        )
    }

    /**
     * Summary of the last run, null while it cannot be told apart from a run that is just starting. A
     * long run takes noticeable time to count, so it is re-read only when something changed, at most
     * every [MIN_AGE_NANOS].
     */
    private fun lastRun(snap: SessionSnapshot, pending: Long?): LastRun? {
        val run = snap.runId to snap.loggerState
        val key = run to pending
        val old = cached
        if (old != null) {
            val sameRun = (old.key as Pair<*, *>).first == run
            if (old.key == key || (sameRun && System.nanoTime() - old.readAtNanos < MIN_AGE_NANOS)) return old.run
        }
        val read = summaries.lastFinished(activeRunId = null)
        val now = graph.session.snapshot.value
        // A start meanwhile may already have stored its run: this result could be that run.
        if (now.runId != snap.runId || now.loggerState != snap.loggerState) return null
        // A failed read is not kept: try again next time.
        cached = if (read is LastRun.Unavailable) null else Cached(read, key, System.nanoTime())
        return read
    }

    private companion object {
        const val MIN_AGE_NANOS = 5_000_000_000L
    }
}
