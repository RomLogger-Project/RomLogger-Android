package io.github.zawa356.romlogger.core.remote.display

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.PresetValidation
import io.github.zawa356.romlogger.core.config.display.RemotePresetPolicy
import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.WireDisplayClaimRequest
import io.github.zawa356.romlogger.core.sync.WireDisplayOffer
import io.github.zawa356.romlogger.core.sync.WireDisplayReportRequest
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import io.github.zawa356.romlogger.core.util.isUuid
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the app gives the receiver. Everything is read on every check; nothing here can change the measurement. */
class DisplayReceiverHost(
    /** Current (device_id, vehicle_id) assignment. */
    val scope: () -> Pair<String?, String?>,
    /** The owner's stored permission for remote changes. */
    val permitted: () -> Boolean,
    /** Local stop in force (reject reason), or null. */
    val stopReason: () -> String?,
    /** Measurement plan applied, verified and in effect now. */
    val appliedPlan: () -> String?,
    val snapshot: () -> SessionSnapshot,
    /** Stored preset selection (AppSettings.activeDisplayPresetId). */
    val selectedPresetId: () -> String,
    /** Stores a new selection; false when it was not stored (the old one then stays). */
    val selectPreset: (String) -> Boolean,
    /** Parameters of the loaded definition outside the standard vocabulary. */
    val lookup: (String) -> ParameterDef? = { null },
)

/** Shown to the user; null fields = nothing to show. */
data class RemoteDisplayStatus(
    val heldName: String? = null,
    val heldReason: String? = null,
    /** Reason of the last request when it was not shown (rejected, failed, expired). */
    val lastProblem: String? = null,
    /** Newest custom preset received for this vehicle, offered in the preset list. */
    val customPreset: DisplayPreset? = null,
    val customPresetId: String? = null,
)

/**
 * Receives display presets from the Server (display delivery v1, RomRaiderServer d9ba450) and
 * switches only what the meter shows: no source, run, profile revision or rate is touched, and the
 * measurement command journal is not used.
 *
 * - A layout never changes by itself while the vehicle moves or its state is unknown; it is held and
 *   every condition is checked again right before the switch.
 * - The single switch point is the stored preset selection, so a crash leaves either the old or the
 *   new display. A received preset is selected as `remote.<request id>` and read back from the
 *   store; choosing another preset on the device simply replaces it.
 * - Results are stored before they are sent, only to the assignment they belong to, also after the
 *   permission was turned off.
 *
 * [pollOnce] does blocking I/O and never holds the lock during it; [tick] is local only.
 */
class RemoteDisplayPresetReceiver(
    private val api: AgentApi,
    db: SqlDriver,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val host: DisplayReceiverHost,
    private val motion: VehicleMotionDetector = VehicleMotionDetector(),
) {
    private val store = DisplayRequestStore(db)
    private val _status = MutableStateFlow(RemoteDisplayStatus())
    val status: StateFlow<RemoteDisplayStatus> = _status.asStateFlow()

    @Volatile private var cached: Pair<String, DisplayPreset>? = null
    private var lastMotion = VehicleMotion.UNKNOWN
    private var lastMotionAtMs = Long.MIN_VALUE / 2
    private var claimPausedUntilMs = Long.MIN_VALUE
    private var statusScope: Pair<String?, String?>? = null

    init {
        // A switch interrupted by a process end: the stored selection tells whether it happened.
        for (r in store.open().filter { it.state == DisplayRequestState.APPLYING }) {
            if (host.selectedPresetId() == targetId(r)) settle(r, DisplayRequestState.APPLIED, null)
            else store.put(r.copy(state = DisplayRequestState.RECEIVED))
        }
        store.purge(clock.nowMs() - KEEP_MS, requestIdOf(host.selectedPresetId()))
        refreshStatus()
    }

    // ---------------------------------------------------------------- selection

    /** Preset for a stored selection; null when it is not a received one or belongs to another vehicle. Lock-free. */
    fun resolve(selectedId: String): DisplayPreset? {
        val requestId = requestIdOf(selectedId) ?: return null
        val r = cached?.takeIf { it.first == cacheKey(selectedId) }?.second
        if (r != null) return r
        val row = store.get(requestId) ?: return null
        if (row.vehicleId != host.scope().second) return null
        return decodeCustom(row.presetJson)?.also { cached = cacheKey(selectedId) to it }
    }

    /** What the meter shows for the stored selection. */
    fun displayed(): DisplayPreset = host.selectedPresetId().let { resolve(it) ?: BuiltInDisplayPresets.resolve(it) }

    private fun cacheKey(selectedId: String) = "$selectedId/${host.scope().second}"

    // ---------------------------------------------------------------- periodic work

    /** About once a second: observes the vehicle and re-checks a held request. No I/O except the local store. */
    @Synchronized
    fun tick() {
        lastMotionAtMs = clock.nowMs()
        lastMotion = motion.observe(host.snapshot(), lastMotionAtMs)
        // Another vehicle/device assignment: the names shown must not come from the previous one.
        if (statusScope != host.scope()) refreshStatus()
        store.open().forEach { evaluate(it, byUser = false) }
    }

    /**
     * Sends stored results, then asks for a request (only with the permission and while recording).
     * The answer also confirms or withdraws a held request, so it is current when the vehicle stops.
     */
    fun pollOnce(): PollOutcome {
        flushReports()?.let { return it }
        val (device, vehicle) = host.scope()
        if (!isUuid(device) || !isUuid(vehicle)) return PollOutcome.NotConfigured("device_not_provisioned")
        if (!host.permitted() || host.snapshot().loggerState != LoggerState.LOGGING) return PollOutcome.NotConfigured("display_claim_off")
        if (clock.nowMs() < claimPausedUntilMs) return PollOutcome.NotConfigured("display_delivery_not_supported")
        val body = when (val r = api.claimDisplay(WireDisplayClaimRequest(deviceId = device!!, vehicleId = vehicle!!))) {
            is ApiResult.Ok -> r.body
            is ApiResult.HttpError -> {
                if (r.httpStatus == 404) {
                    // Server without display delivery: only this request pauses, measurement is unaffected.
                    claimPausedUntilMs = clock.nowMs() + UNSUPPORTED_RETRY_MS
                    return PollOutcome.NotConfigured("display_delivery_not_supported")
                }
                return PollOutcome.ClaimFailed("http_${r.httpStatus}", r.retryAfterSec)
            }
            is ApiResult.NetworkError -> return PollOutcome.ClaimFailed("network")
            is ApiResult.NotConfigured -> return PollOutcome.NotConfigured(r.reason)
        }
        val offer = body.display.takeIf { body.status == "offered" }
        synchronized(this) {
            if (host.scope() != device to vehicle) return PollOutcome.NotConfigured("scope_changed")
            // Not offered any more: replaced, withdrawn or closed by the Server. The old display stays.
            store.open().filter { it.requestId != offer?.displayRequestId }.forEach { discard(it) }
            offer?.let { accept(it, device, vehicle) }
        }
        flushReports()?.let { return it }
        return PollOutcome.NoCommand
    }

    // ---------------------------------------------------------------- user actions

    /**
     * The owner chose to show the held request now (settings screen). Every check still applies; only
     * an unknown vehicle state is accepted. Returns false when nothing was switched.
     */
    @Synchronized
    fun applyHeldByUser(): Boolean =
        store.open().map { evaluate(it, byUser = true) }.any { it == DisplayRequestState.APPLIED }

    @Synchronized
    fun dismissHeldByUser() = store.open().forEach { settle(it, DisplayRequestState.REJECTED, "rejected_by_user") }

    // ---------------------------------------------------------------- one request

    private fun accept(o: WireDisplayOffer, device: String, vehicle: String) {
        if (!isUuid(o.displayRequestId)) return // cannot be reported safely (it is part of the URL)
        val known = store.get(o.displayRequestId)
        if (known != null && known.state != DisplayRequestState.DISCARDED) {
            if (known.state !in DisplayRequestState.OPEN) store.resendLast(known.requestId, MAX_RESENDS)
            else if (known.contentHash != o.contentHash) settle(known, DisplayRequestState.REJECTED, INVALID)
            else evaluate(known, byUser = false)
            return
        }
        val issued = RemoteCommandProcessor.parseTime(o.issuedAt)
        val expires = RemoteCommandProcessor.parseTime(o.expiresAt)
        // Device clock behind: nothing is recorded, the request is offered again once the clock is right.
        if (issued != null && issued > clock.nowMs() + RemoteCommandProcessor.DEFAULT_CLOCK_SKEW_MS) return
        val r = DisplayRequest(o.displayRequestId, device, vehicle, o.source, o.afterPlanRevisionId, expires ?: 0,
            o.contentHash, o.preset.toString(), null, DisplayRequestState.RECEIVED, null, clock.nowMs())
        store.put(r)
        when {
            o.deviceId != device || o.vehicleId != vehicle -> settle(r, DisplayRequestState.REJECTED, "wrong_target")
            issued == null || expires == null || expires <= issued -> settle(r, DisplayRequestState.REJECTED, "malformed_timestamp")
            else -> evaluate(r, byUser = false)
        }
    }

    /** All conditions, in contract order; used on receipt, on every tick while held and for the user's choice. */
    private fun evaluate(r: DisplayRequest, byUser: Boolean): DisplayRequestState {
        if (host.scope() != r.deviceId to r.vehicleId) return discard(r)
        if (clock.nowMs() >= r.expiresAtMs) {
            return settle(r, DisplayRequestState.EXPIRED, if (r.state == DisplayRequestState.HELD) "expired_while_held" else "expired")
        }
        if (!host.permitted()) return settle(r, DisplayRequestState.REJECTED, "remote_changes_not_permitted")
        host.stopReason()?.let { return settle(r, DisplayRequestState.REJECTED, "local_safety_gate:$it") }
        val preset = decode(r) ?: return settle(r, DisplayRequestState.REJECTED, INVALID)
        if (r.afterPlanRevisionId != null && r.afterPlanRevisionId != host.appliedPlan()) {
            return settle(r, DisplayRequestState.REJECTED, "linked_plan_not_applied")
        }
        val shown = displayed()
        if (r.source == CUSTOM) {
            val last = store.lastAppliedCustom(r.vehicleId)
            val lastVersion = last?.presetVersion
            if (lastVersion != null && (preset.version < lastVersion ||
                    preset.version == lastVersion && decodeCustom(last.presetJson) != preset)) {
                return settle(r, DisplayRequestState.REJECTED, "display_preset_version_not_newer")
            }
        }
        if (shown == preset) return settle(r.copy(presetVersion = preset.version), DisplayRequestState.APPLIED, "already_active")
        val current = if (clock.nowMs() - lastMotionAtMs in 0..MOTION_VALID_MS) lastMotion else VehicleMotion.UNKNOWN
        val wait = when (current) {
            VehicleMotion.STOPPED -> null
            VehicleMotion.MOVING -> "vehicle_moving"
            VehicleMotion.UNKNOWN -> if (byUser) null else "stop_state_unknown"
        }
        if (wait != null) return hold(r, wait)
        return switch(r.copy(presetVersion = preset.version))
    }

    private fun switch(r: DisplayRequest): DisplayRequestState {
        store.put(r.copy(state = DisplayRequestState.APPLYING, updatedAtMs = clock.nowMs()))
        val stored = try { host.selectPreset(targetId(r)) } catch (_: Exception) { false }
        return if (stored) settle(r, DisplayRequestState.APPLIED, null) else settle(r, DisplayRequestState.FAILED, "display_save_failed")
    }

    private fun hold(r: DisplayRequest, reason: String): DisplayRequestState {
        if (r.state == DisplayRequestState.HELD && r.reason == reason) return r.state
        val now = clock.nowMs()
        // Stop-and-go traffic changes the reason often: at most one report a minute, the first one at once.
        val last = store.lastReport(r.requestId)?.takeIf { it.state == DisplayRequestState.HELD.wire }
        val tell = last == null || last.reason != reason && now - last.createdAtMs !in 0 until HELD_REPORT_INTERVAL_MS
        store.transaction {
            store.put(r.copy(state = DisplayRequestState.HELD, reason = reason, updatedAtMs = now))
            if (tell) report(r, DisplayRequestState.HELD, reason, now)
        }
        refreshStatus()
        return DisplayRequestState.HELD
    }

    private fun settle(r: DisplayRequest, state: DisplayRequestState, reason: String?): DisplayRequestState {
        val now = clock.nowMs()
        store.transaction {
            store.put(r.copy(state = state, reason = reason, updatedAtMs = now))
            report(r, state, reason, now)
        }
        refreshStatus()
        return state
    }

    private fun discard(r: DisplayRequest): DisplayRequestState {
        // The Server closes an expired request too; the device still says so when its own clock agrees.
        if (clock.nowMs() >= r.expiresAtMs && host.scope() == r.deviceId to r.vehicleId) {
            return settle(r, DisplayRequestState.EXPIRED, if (r.state == DisplayRequestState.HELD) "expired_while_held" else "expired")
        }
        store.put(r.copy(state = DisplayRequestState.DISCARDED, updatedAtMs = clock.nowMs()))
        refreshStatus()
        return DisplayRequestState.DISCARDED
    }

    private fun report(r: DisplayRequest, state: DisplayRequestState, reason: String?, now: Long) {
        val shown = displayed()
        store.addReport(DisplayReport(ids.newId(), r.requestId, r.deviceId, r.vehicleId, state.wire, reason,
            shown.presetId, shown.version, rfc3339(now), now, 0))
    }

    // ---------------------------------------------------------------- reports

    /** Null when nothing is left to send, else the outcome that ends this poll. */
    private fun flushReports(): PollOutcome? {
        val (device, vehicle) = host.scope()
        if (device == null || vehicle == null) return null
        for (p in store.pendingReports(device, vehicle)) {
            val res = api.reportDisplay(WireDisplayReportRequest(deviceId = p.deviceId, vehicleId = p.vehicleId,
                displayRequestId = p.requestId, reportId = p.reportId, state = p.state, resultReason = p.reason,
                displayedPresetId = p.displayedId, displayedPresetVersion = p.displayedVersion, reportedAt = p.reportedAt))
            when (res) {
                is ApiResult.Ok -> store.markReport(p.reportId, sent = true)
                is ApiResult.HttpError -> {
                    val code = res.error?.error?.code
                    val permanent = res.httpStatus in setOf(400, 409, 413, 422) || res.httpStatus == 404 && code == "DISPLAY_NOT_FOUND"
                    if (!permanent) return PollOutcome.ReportsPending(failed = true, retryAfterSec = res.retryAfterSec)
                    synchronized(this) {
                        store.markReport(p.reportId, sent = false)
                        // Closed on the Server while held here: the old display stays.
                        if (p.state == DisplayRequestState.HELD.wire && code == "DISPLAY_NOT_OPEN") {
                            store.get(p.requestId)?.takeIf { it.state in DisplayRequestState.OPEN }?.let { discard(it) }
                        }
                    }
                }
                is ApiResult.NetworkError -> return PollOutcome.ReportsPending(failed = true, retryAfterSec = null)
                is ApiResult.NotConfigured -> return PollOutcome.NotConfigured(res.reason)
            }
        }
        return null
    }

    // ---------------------------------------------------------------- helpers

    private fun decode(r: DisplayRequest): DisplayPreset? = when (r.source) {
        // The definition built into this app is shown, whatever version the Server knows.
        BUILT_IN -> (DisplayPresetValidator.decode(r.presetJson) as? PresetValidation.Accepted)
            ?.let { BuiltInDisplayPresets.byId(it.preset.presetId) }
        CUSTOM -> decodeCustom(r.presetJson)
        else -> null
    }

    private fun decodeCustom(json: String): DisplayPreset? {
        if (json.length > MAX_JSON_CHARS) return null
        val p = (DisplayPresetValidator.decode(json) as? PresetValidation.Accepted)?.preset ?: return null
        return p.takeIf { it.presetId == CUSTOM && RemotePresetPolicy.problems(it, host.lookup).isEmpty() }
    }

    private fun targetId(r: DisplayRequest): String =
        if (r.source == BUILT_IN) decode(r)?.presetId ?: "" else SELECTED_PREFIX + r.requestId

    private fun refreshStatus() {
        val scope = host.scope()
        statusScope = scope
        val (device, vehicle) = scope
        if (device == null || vehicle == null) { _status.value = RemoteDisplayStatus(); return }
        val last = store.latest(device, vehicle)
        val held = last?.takeIf { it.state == DisplayRequestState.HELD }
        val custom = store.lastAppliedCustom(vehicle)
        _status.value = RemoteDisplayStatus(
            heldName = held?.let { decode(it)?.name },
            heldReason = held?.reason,
            lastProblem = last?.takeIf { it.state in PROBLEMS }?.reason,
            customPreset = custom?.let { decodeCustom(it.presetJson) },
            customPresetId = custom?.let { SELECTED_PREFIX + it.requestId },
        )
    }

    companion object {
        /** Stored selection of a received preset: this prefix + the display request ID. */
        const val SELECTED_PREFIX = "remote."
        const val BUILT_IN = "built_in"
        const val CUSTOM = "custom"
        const val MAX_JSON_CHARS = 64 * 1024
        const val UNSUPPORTED_RETRY_MS = 3_600_000L
        const val HELD_REPORT_INTERVAL_MS = 60_000L
        private const val MOTION_VALID_MS = 3_000L
        private const val MAX_RESENDS = 5
        private const val KEEP_MS = 30L * 86_400_000
        private const val INVALID = "display_preset_invalid"
        private val PROBLEMS = setOf(DisplayRequestState.REJECTED, DisplayRequestState.FAILED, DisplayRequestState.EXPIRED)

        private fun requestIdOf(selectedId: String): String? =
            selectedId.takeIf { it.startsWith(SELECTED_PREFIX) }?.removePrefix(SELECTED_PREFIX)?.takeIf { isUuid(it) }
    }
}
