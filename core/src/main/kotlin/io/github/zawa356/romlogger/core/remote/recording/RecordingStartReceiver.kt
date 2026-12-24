package io.github.zawa356.romlogger.core.remote.recording

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.WireRecordingClaimRequest
import io.github.zawa356.romlogger.core.sync.WireRecordingOffer
import io.github.zawa356.romlogger.core.sync.WireRecordingReportRequest
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import io.github.zawa356.romlogger.core.util.isUuid
import io.github.zawa356.romlogger.core.util.rfc3339

/** The recording as it is now. */
data class RecordingView(
    /** The current run while it records, else null. */
    val runId: String?,
    /** A start or stop is being carried out. */
    val busy: Boolean = false,
    /** The ECU is read right now and at least one of its values is stored in [runId]. */
    val ecuRecorded: Boolean = false,
    /** The last run ended by itself because a value could not be stored. */
    val storageFailed: Boolean = false,
)

sealed class StartAttempt {
    data object Requested : StartAttempt()
    /** Nothing to start with yet (adapter unplugged or without permission): tried again until the request expires. */
    data object NotYet : StartAttempt()
    data class Refused(val state: RecordingState, val reason: String) : StartAttempt()
}

/** What the app gives the receiver. Everything is read on every check. All times are elapsedRealtime. */
class RecordingHost(
    val scope: () -> Pair<String?, String?>,
    /** The owner's stored permission for remote changes. */
    val permitted: () -> Boolean,
    val aiSuspended: () -> Boolean,
    /** This process can start a recording now (its foreground service is running). */
    val ready: () -> Boolean,
    val view: () -> RecordingView,
    /** When the user last stopped a recording; 0 = before this boot, null = not since it was started again. */
    val userStoppedAtMs: () -> Long?,
    val start: () -> StartAttempt,
    /** Ends exactly this run (not a stop by the user). */
    val stop: (runId: String) -> Unit,
    /** The recording asked for has begun: the user's stop is over. */
    val clearUserStop: () -> Unit,
)

/**
 * Starts a recording when the Server passes on the owner's request ("start recording", by voice).
 * Starting means reading the ECU and storing values; nothing is ever written to it.
 *
 * - A request is an offer, not a lease: it may be fetched any number of times while it is valid.
 *   Its age and remaining time are counted from the moment the claim was sent, with the monotonic clock.
 * - A stop by the user wins over every request made before it ([RecordingHost.userStoppedAtMs]).
 * - `started` is only said once a value of the ECU is stored. Until then the request waits; when it
 *   expires, only a run that it started itself is ended.
 * - An unfinished request is not kept over a restart of the process: it goes on when it is offered again.
 *
 * [pollOnce] does blocking I/O and does not hold the lock during it; [tick] is local only.
 */
class RecordingStartReceiver(
    private val api: AgentApi,
    db: SqlDriver,
    private val clock: Clock,
    private val elapsedMs: () -> Long,
    private val ids: IdGenerator,
    private val host: RecordingHost,
) {
    private class Active(val id: String, val device: String, val vehicle: String, val issuedAtMs: Long, val deadlineMs: Long) {
        var startedAtMs: Long? = null
        /** The run this request started; a run that was there before is never ended by it. */
        var ownRun: String? = null
        var waited = false
    }

    private val store = RecordingRequestStore(db).also { it.purge(clock.nowMs() - KEEP_MS) }
    private var active: Active? = null
    private var claimPausedUntilMs = Long.MIN_VALUE

    /** The Server has this contract (null = not asked yet); only then it also accepts `logger_state_reason` in a status. */
    @Volatile var supported: Boolean? = null
        private set

    /** A request is being worked on: call [tick] about once per second. */
    @get:Synchronized val working: Boolean get() = active != null

    /** Results that still have to be sent for the current assignment. */
    fun hasPendingResults(): Boolean {
        val (device, vehicle) = host.scope()
        return device != null && vehicle != null && store.pending(device, vehicle).isNotEmpty()
    }

    /** Sends stored results, then asks for a request (only with the permission, and while one could be carried out). */
    fun pollOnce(): PollOutcome {
        tick()
        flushReports()?.let { return it }
        val (device, vehicle) = host.scope()
        if (!isUuid(device) || !isUuid(vehicle)) return PollOutcome.NotConfigured("device_not_provisioned")
        if (!host.permitted() || !host.ready()) return PollOutcome.NotConfigured("recording_claim_off")
        val sentAt = elapsedMs()
        if (sentAt < claimPausedUntilMs) return PollOutcome.NotConfigured("recording_start_not_supported")
        val body = when (val r = api.claimRecording(WireRecordingClaimRequest(deviceId = device!!, vehicleId = vehicle!!))) {
            is ApiResult.Ok -> { supported = true; r.body }
            is ApiResult.HttpError -> {
                if (r.httpStatus == 404) {
                    supported = false
                    claimPausedUntilMs = elapsedMs() + UNSUPPORTED_RETRY_MS
                    return PollOutcome.NotConfigured("recording_start_not_supported")
                }
                return PollOutcome.ClaimFailed("http_${r.httpStatus}", r.retryAfterSec)
            }
            is ApiResult.NetworkError -> return PollOutcome.ClaimFailed("network")
            is ApiResult.NotConfigured -> return PollOutcome.NotConfigured(r.reason)
        }
        synchronized(this) {
            if (host.scope() != device to vehicle) return PollOutcome.NotConfigured("scope_changed")
            body.recording?.takeIf { body.status == "offered" }?.let { accept(it, device, vehicle, sentAt) }
        }
        flushReports()?.let { return it }
        return PollOutcome.NoCommand
    }

    private fun accept(o: WireRecordingOffer, device: String, vehicle: String, sentAt: Long) {
        if (!isUuid(o.recordingRequestId)) return // cannot be reported safely (it is part of the URL)
        if (store.isFinal(o.recordingRequestId)) return store.resendFinal(o.recordingRequestId, MAX_RESENDS)
        if (active?.id == o.recordingRequestId) return evaluate()
        val a = Active(o.recordingRequestId, device, vehicle, sentAt - millis(o.ageSeconds), sentAt + millis(o.validForSeconds))
        active?.let { settle(it, RecordingState.EXPIRED, "expired_before_start") } // replaced at the Server
        active = a
        when {
            o.deviceId != device || o.vehicleId != vehicle -> settle(a, RecordingState.REJECTED, "wrong_target")
            o.action != "start" -> settle(a, RecordingState.REJECTED, "unsupported_action")
            else -> evaluate()
        }
    }

    private fun millis(seconds: Double) = if (seconds.isFinite()) (seconds.coerceIn(0.0, 86_400.0) * 1000).toLong() else 0L

    /** Goes on with the request being worked on. No network. */
    @Synchronized
    fun tick() = evaluate()

    private fun evaluate() {
        val a = active ?: return
        if (host.scope() != a.device to a.vehicle) { endOwnRun(a); active = null; return }
        val v = host.view()
        if (a.startedAtMs != null && a.ownRun == null) a.ownRun = v.runId
        val stoppedAt = host.userStoppedAtMs()
        // First: a run the user is just ending may still look like a running one.
        if (stoppedAt != null && stoppedAt >= a.issuedAtMs) return settle(a, RecordingState.REJECTED, "stopped_by_user_after_request")
        val alreadyRecording = v.ecuRecorded && a.startedAtMs == null
        if (alreadyRecording) return settle(a, RecordingState.STARTED, if (a.waited) null else "already_recording", v.runId)
        val refusal = when {
            !host.permitted() -> "remote_changes_not_permitted"
            host.aiSuspended() -> "ai_changes_suspended"
            else -> null
        }
        if (refusal != null) return settle(a, RecordingState.REJECTED, refusal)
        if (v.ecuRecorded) return settle(a, RecordingState.STARTED, null, v.runId)
        val now = elapsedMs()
        if (now >= a.deadlineMs) {
            return settle(a, RecordingState.EXPIRED, if (a.startedAtMs != null || a.waited) "ecu_not_ready" else "expired_before_start")
        }
        val started = a.startedAtMs
        when {
            v.busy -> Unit
            v.runId != null -> waitForEcu(a, v.runId)
            a.ownRun != null -> settle(a, RecordingState.FAILED, if (v.storageFailed) "storage_error" else "recording_ended")
            started != null -> if (now - started >= START_TIMEOUT_MS) settle(a, RecordingState.FAILED, "start_refused:not_started")
            else -> when (val s = host.start()) {
                StartAttempt.Requested -> a.startedAtMs = now
                StartAttempt.NotYet -> waitForEcu(a, null)
                is StartAttempt.Refused -> settle(a, s.state, s.reason)
            }
        }
    }

    /** The start asked for was refused or failed ([code]: `[a-z0-9_]`). Starts by others are ignored. */
    @Synchronized
    fun onStartFailed(code: String) {
        val a = active?.takeIf { it.startedAtMs != null && it.ownRun == null } ?: return
        settle(a, RecordingState.FAILED, "start_refused:$code")
    }

    private fun waitForEcu(a: Active, runId: String?) {
        a.waited = true
        if (!store.has(a.id, RecordingState.WAITING_ECU)) report(a, RecordingState.WAITING_ECU, null, runId)
    }

    private fun settle(a: Active, state: RecordingState, reason: String?, runId: String? = null) {
        report(a, state, reason, runId)
        active = null
        if (state == RecordingState.STARTED) host.clearUserStop() else endOwnRun(a)
    }

    private fun endOwnRun(a: Active) {
        if (a.startedAtMs == null) return
        (a.ownRun ?: host.view().runId)?.let(host.stop)
    }

    private fun report(a: Active, state: RecordingState, reason: String?, runId: String?) {
        val now = clock.nowMs()
        store.add(RecordingReport(ids.newId(), a.id, a.device, a.vehicle, state.wire, reason, runId?.takeIf { isUuid(it) }, rfc3339(now)), now)
    }

    /** Null when nothing is left to send, else the outcome that ends this poll. */
    private fun flushReports(): PollOutcome? {
        val (device, vehicle) = host.scope()
        if (device == null || vehicle == null) return null
        for (p in store.pending(device, vehicle)) {
            val res = api.reportRecording(WireRecordingReportRequest(deviceId = p.deviceId, vehicleId = p.vehicleId,
                recordingRequestId = p.requestId, reportId = p.reportId, state = p.state, resultReason = p.reason,
                runId = p.runId, reportedAt = p.reportedAt))
            when (res) {
                is ApiResult.Ok -> store.mark(p.reportId, sent = true)
                is ApiResult.HttpError -> {
                    if (res.httpStatus !in PERMANENT) return PollOutcome.ReportsPending(failed = true, retryAfterSec = res.retryAfterSec)
                    synchronized(this) {
                        store.mark(p.reportId, sent = false)
                        // Not valid any more at the Server: give up trying.
                        if (p.state == RecordingState.WAITING_ECU.wire && res.error?.error?.code == "RECORDING_NOT_OPEN") {
                            active?.takeIf { it.id == p.requestId }?.let { settle(it, RecordingState.EXPIRED, "ecu_not_ready") }
                        }
                    }
                }
                is ApiResult.NetworkError -> return PollOutcome.ReportsPending(failed = true, retryAfterSec = null)
                is ApiResult.NotConfigured -> return PollOutcome.NotConfigured(res.reason)
            }
        }
        return null
    }

    private companion object {
        val PERMANENT = setOf(400, 404, 409, 413, 422)
        const val UNSUPPORTED_RETRY_MS = 3_600_000L
        const val KEEP_MS = 7 * 86_400_000L
        const val MAX_RESENDS = 5
        /** From asking the service to start until the run exists; it may first have to read the definition. */
        const val START_TIMEOUT_MS = 20_000L
    }
}
