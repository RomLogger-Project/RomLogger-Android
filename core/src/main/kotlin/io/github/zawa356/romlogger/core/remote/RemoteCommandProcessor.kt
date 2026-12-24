package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.WireClaimRequest
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.sync.WireReconcileRequest
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import io.github.zawa356.romlogger.core.util.isUuid
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Wire v1 IF-005/IF-006 command client (claim → local validation → report, reconcile).
 *
 * Safety rules (wire v1 §6, Server product_v1/commands.py):
 * - A lease is validated locally before anything happens; the Server's checks are never
 *   a substitute.
 * - A command_id already in the journal is NEVER executed again (leases can be
 *   redelivered); its last report is re-sent instead.
 * - Entries interrupted by a restart become `unknown` (a measurement change still in `received`,
 *   i.e. certainly not applied, becomes `rejected`), are reported and listed in
 *   reconcile `local_execution_records`; they are never re-executed automatically.
 * - Every state is persisted before it is reported. Reports are retried in order with the
 *   same report_id and identical content.
 * - Local user intervention (pause/stop) cannot be overridden by the Server.
 *
 * Server facts that shape the flow: claim only returns a lease when the device's latest
 * reconcile has the same `client_state_revision` and no `local_execution_records`, and
 * only for `current_plan_revision_id` equal to the lease's plan revision. The same
 * revision with different reconcile content is a 409, so an unchanged reconcile body is
 * re-sent verbatim and any change gets a new (monotonic) revision.
 *
 * `apply_measurement_plan` (wire v1.2, Server b2c46fc) is delivered only when the claim's
 * `current_plan_revision_id` DIFFERS from the plan (the Server treats an equal value as
 * "already applied"), while reconcile reports the approved plan as expected. So when the
 * apply handler is enabled (isolated synthetic tests only) the claim reports the plan this
 * device actually applied ([CommandJournal.appliedPlanRevisionId]); otherwise the adopted
 * Server plan as before. Production keeps the handler disabled (behaviour unchanged).
 *
 * [enabled] is the device-side stop switch for new commands (#36): when it returns false nothing is
 * claimed or reconciled. S13: results of commands received earlier are still delivered, each only to
 * the Server / device / vehicle its command came from; without such results nothing is sent.
 *
 * All public methods are synchronized; call from a background thread (blocking I/O).
 */
class RemoteCommandProcessor(
    private val api: AgentApi,
    private val journal: CommandJournal,
    private val settings: () -> AppSettings,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val handlers: Map<String, CommandHandler>,
    private val localGate: LocalSafetyGate,
    private val localState: () -> LocalRemoteState = { LocalRemoteState() },
    /** Tolerated device-vs-server clock difference for `issued_at` in the future. */
    private val clockSkewToleranceMs: Long = DEFAULT_CLOCK_SKEW_MS,
    /** Device-side stop switch for claim/reconcile (#36). Read on every call. */
    private val enabled: () -> Boolean = { true },
    /** S5: Server contract extensions (#144-#146 candidates); LEGACY = Server main dc82937 wire. */
    private val features: RemoteContractFeatures = RemoteContractFeatures.LEGACY,
    /** (ConnectionScope.registrationKey, profile revision) -> already registered at that Server. */
    private val profileRegistered: (String, String) -> Boolean = { _, _ -> true },
    /**
     * False while the ECU of the current run is not read (yet): a change of the measurement would be refused
     * then, so it stays queued at the Server. Reports and reconcile go on.
     */
    private val mayClaim: () -> Boolean = { true },
) {
    private var recovered = false

    /**
     * Startup / reconnect: recovers interrupted entries, flushes pending reports and sends
     * reconcile (verbatim re-send when local state is unchanged).
     */
    @Synchronized
    fun reconcile(): ReconcileOutcome {
        recoverInterrupted()
        val cfg = configured()
        cfg?.let { flushReports(it) }
        if (!enabled()) return ReconcileOutcome.NotConfigured(DISABLED_REASON)
        if (cfg == null) return ReconcileOutcome.NotConfigured("device_not_provisioned")
        return sendReconcile(cfg)
    }

    /** One claim cycle. Reconciles first when local state changed since the last reconcile. */
    @Synchronized
    fun pollOnce(): PollOutcome {
        recoverInterrupted()
        val cfg = configured()
            ?: return PollOutcome.NotConfigured(if (enabled()) "device_not_provisioned" else DISABLED_REASON)
        reportFailure = null
        flushReports(cfg)
        // S5: while an earlier report is still undelivered (e.g. waiting for the new profile's
        // registration) the device state is not settled on the Server: do not take a new lease.
        // A delivery error (network/5xx/429) is surfaced so the poll scheduler backs off.
        if (journal.pendingReports(cfg.scope).isNotEmpty()) {
            return reportFailure?.let { PollOutcome.ReportsPending(failed = true, retryAfterSec = it) }
                ?: PollOutcome.ReportsPending(failed = false, retryAfterSec = null)
        }
        if (!enabled()) return PollOutcome.NotConfigured(DISABLED_REASON)
        val snap = journal.reconcileSnapshot()
        val revision: String
        // With apply enabled, a lease is only accepted after an `aligned` reconcile; re-send the
        // (verbatim) reconcile while the last answer was not aligned so a settled state is seen.
        val applyEnabled = handlers[RemoteActions.APPLY_MEASUREMENT_PLAN]?.enabled == true
        // Wire v1.3 (#146): `current_plan_revision_id` must track the approved scope even when the
        // device state did not change (a new plan B approved while A is current), so the reconcile
        // is re-sent (verbatim when unchanged) before every claim.
        if (snap == null || !snap.acknowledged || snap.fingerprint != fingerprint(buildReconcile(cfg, "", "")) ||
            (applyEnabled && journal.lastReconcileStatus != "aligned") || features.appliedPlanRevisionInClaim) {
            when (val r = sendReconcile(cfg)) {
                is ReconcileOutcome.Ok -> {
                    // S5: a lease must only be taken in a settled (aligned) state when apply is
                    // enabled; otherwise the precheck would reject (and use up) an approved command.
                    if (applyEnabled && r.status != "aligned") return PollOutcome.NotAligned(r.status.take(32))
                    revision = r.clientStateRevision
                }
                is ReconcileOutcome.Failed -> return PollOutcome.ReconcileFailed(r.reason, r.retryAfterSec)
                is ReconcileOutcome.NotConfigured -> return PollOutcome.NotConfigured(r.reason)
            }
        } else {
            revision = snap.revision
        }
        if (!mayClaim()) return PollOutcome.NoCommand
        val claim = api.claim(WireClaimRequest(
            deviceId = cfg.deviceId, vehicleId = cfg.vehicleId,
            currentPlanRevisionId = claimPlanRevision(),
            clientStateRevision = revision,
            appliedPlanRevisionId = if (features.appliedPlanRevisionInClaim) appliedPlanInEffect() else null,
            includeAppliedPlan = features.appliedPlanRevisionInClaim))
        val lease = when (claim) {
            is ApiResult.Ok -> claim.body.command
                ?: return PollOutcome.NoCommand
            else -> return PollOutcome.ClaimFailed(describe(claim), (claim as? ApiResult.HttpError)?.retryAfterSec)
        }
        if (claim.body.status != "leased") return PollOutcome.NoCommand
        return handleLease(cfg, lease)
    }

    /**
     * Plan revision reported in claim. See the class comment: with the apply handler enabled
     * it is the locally applied plan (so a newly approved plan can be delivered once), else
     * the plan adopted from reconcile (suspend_ai_changes matching, unchanged behaviour).
     */
    private fun claimPlanRevision(): String? =
        // #146 candidate: the applied plan travels in its own field, so this keeps the approved-scope meaning.
        if (features.appliedPlanRevisionInClaim) journal.currentPlanRevisionId
        else if (handlers[RemoteActions.APPLY_MEASUREMENT_PLAN]?.enabled == true) appliedPlanInEffect()
        else journal.currentPlanRevisionId

    /** Applied plan actually in effect (S5: not a plan of an earlier run or a replaced profile). */
    private fun appliedPlanInEffect(): String? {
        val h = handlers[RemoteActions.APPLY_MEASUREMENT_PLAN]
        val p = if (h is ApplyMeasurementPlanHandler) h.currentAppliedPlan() else journal.appliedPlanRevisionId
        return p?.takeIf { isUuid(it) }
    }

    /** S13: unsent results for the current assignment exist (the sync loop then does not wait for the slow poll). */
    @Synchronized
    fun hasPendingResults(): Boolean = configured()?.let { journal.pendingReports(it.scope).isNotEmpty() } == true

    /**
     * S13: profile revisions named by unsent results. The Server accepts such a result only once the
     * profile is registered, which otherwise happens only together with an observation of it (never for
     * a switch that read nothing, GNSS without a fix or with upload OFF). [scope]: ConnectionScope.registrationKey.
     */
    @Synchronized
    fun profilesAwaitedByResults(scope: String): List<String> = journal.pendingReports(scope).flatMap(::awaitedProfiles).distinct()

    private fun awaitedProfiles(r: CommandJournal.Report): List<String> =
        if (r.state != CommandState.APPLIED_UNVERIFIED && r.state != CommandState.VERIFIED) emptyList()
        else r.observedProfileRevisionIds ?: listOfNotNull(r.observedProfileRevisionId)

    /** Local user decision: stop listing an `unknown` entry in reconcile (never re-executes it). */
    @Synchronized
    fun acknowledgeUnknownByUser(commandId: String): Boolean {
        val e = journal.get(commandId) ?: return false
        if (e.state != CommandState.UNKNOWN) return false
        return journal.closeLocally(commandId)
    }

    // ---------------------------------------------------------------- lease handling

    private fun handleLease(cfg: Cfg, lease: WireCommandLease): PollOutcome {
        val existing = journal.get(lease.commandId)
        if (existing != null) {
            // Redelivery: never execute again. Re-send the last report (identical content).
            if (existing.scope == cfg.scope) journal.lastReport(lease.commandId)?.let { sendReport(cfg, it) }
            return PollOutcome.Duplicate(lease.commandId, existing.state)
        }
        val leaseJson = JSON.encodeToString(WireCommandLease.serializer(), lease)
        val observed = observedProfile()
        val now = clock.nowMs()

        if (!isUuid(lease.commandId)) {
            // Cannot be reported safely (it would be used in the report URL path). Journal only.
            journal.insert(lease.commandId, lease.action, lease.planRevisionId, leaseJson,
                CommandState.REJECTED, "malformed_command_id", observed, rfc3339(now), ids::newId,
                queueReport = false, scope = cfg.scope)
            return PollOutcome.Processed(lease.commandId, CommandState.REJECTED, "malformed_command_id")
        }

        val (badState, reason) = validate(lease, now) ?: (null to null)
        journal.lastCommandId = lease.commandId
        if (badState != null) {
            journal.insert(lease.commandId, lease.action, lease.planRevisionId, leaseJson,
                badState, reason, observed, rfc3339(now), ids::newId, scope = cfg.scope)
            flushReports(cfg)
            return PollOutcome.Processed(lease.commandId, badState, reason)
        }
        journal.insert(lease.commandId, lease.action, lease.planRevisionId, leaseJson,
            CommandState.RECEIVED, null, observed, rfc3339(now), ids::newId, scope = cfg.scope)
        flushReports(cfg)
        if (lease.action in RemoteActions.CHANGES_MEASUREMENT) {
            // Server #150/#152: the Server may withdraw a delivery by refusing the receipt. A measurement
            // change is applied only once its receipt was accepted; the unsent receipt and this result
            // stay queued. suspend_ai_changes only restricts and is never held back.
            when (journal.lastReport(lease.commandId)?.delivery) {
                CommandJournal.Delivery.SENT -> Unit
                CommandJournal.Delivery.UNDELIVERABLE ->
                    return finish(cfg, lease.commandId, CommandState.REJECTED, "receipt_refused_by_server")
                else -> return finish(cfg, lease.commandId, CommandState.REJECTED, "receipt_not_confirmed")
            }
        }

        val handler = handlers.getValue(lease.action)
        // Re-check expiry and the local gate immediately before applying.
        val now2 = clock.nowMs()
        val recheck = when {
            now2 >= parseTime(lease.expiresAt)!! -> CommandState.EXPIRED to "expired_before_apply"
            else -> when (val g = localGate.evaluate(lease.action)) {
                is GateDecision.Deny -> CommandState.REJECTED to "local_safety_gate:${g.reason}"
                GateDecision.Allow -> null
            }
        }
        if (recheck != null) {
            return finish(cfg, lease.commandId, recheck.first, recheck.second)
        }

        record(lease.commandId, CommandState.APPLYING, null)
        val applied = runHandler { handler.apply(lease) }
        if (applied is HandlerResult.Failed) return finish(cfg, lease.commandId, CommandState.FAILED, applied.reason)
        record(lease.commandId, CommandState.APPLIED_UNVERIFIED, null)
        val verified = runHandler { handler.verify(lease) }
        return if (verified is HandlerResult.Failed) {
            finish(cfg, lease.commandId, CommandState.FAILED, "verification_failed:${verified.reason}")
        } else {
            finish(cfg, lease.commandId, CommandState.VERIFIED, null)
        }
    }

    /** Returns (state, reason) when the lease must not be executed, or null when valid. */
    private fun validate(lease: WireCommandLease, now: Long): Pair<CommandState, String>? {
        val handler = handlers[lease.action]
        if (lease.action !in RemoteActions.LOCAL_ALLOWLIST || handler == null || !handler.enabled) {
            return CommandState.REJECTED to "unsupported_action"
        }
        if (!isUuid(lease.taskId) || !isUuid(lease.planRevisionId) || !isUuid(lease.approvalScopeId) ||
            (lease.expectedProfileRevisionId != null && !isUuid(lease.expectedProfileRevisionId))) {
            return CommandState.REJECTED to "malformed_id"
        }
        val issued = parseTime(lease.issuedAt)
        val expires = parseTime(lease.expiresAt)
        if (issued == null || expires == null) return CommandState.REJECTED to "malformed_timestamp"
        if (expires <= issued) return CommandState.REJECTED to "invalid_validity_window"
        if (issued > now + clockSkewToleranceMs) return CommandState.REJECTED to "issued_in_future"
        // No grace period on expiry: the safe side is to treat a borderline lease as expired.
        if (now >= expires) return CommandState.EXPIRED to "expired"
        val currentPlan = journal.currentPlanRevisionId
        if (handler.requiresCurrentPlanMatch && (currentPlan == null || lease.planRevisionId != currentPlan)) {
            return CommandState.REJECTED to "stale_plan_revision"
        }
        if (lease.expectedProfileRevisionId != null &&
            lease.expectedProfileRevisionId != localState().observedProfileRevisionId) {
            return CommandState.REJECTED to "profile_revision_conflict"
        }
        when (val g = localGate.evaluate(lease.action)) {
            is GateDecision.Deny -> return CommandState.REJECTED to "local_safety_gate:${g.reason}"
            GateDecision.Allow -> Unit
        }
        val pre = try { handler.precheck(lease) } catch (e: Exception) { "precheck_error" }
        if (pre != null) return CommandState.REJECTED to pre
        return null
    }

    private fun runHandler(block: () -> HandlerResult): HandlerResult =
        try { block() } catch (e: Exception) { HandlerResult.Failed("handler_error:${e.javaClass.simpleName}") }

    private fun record(commandId: String, state: CommandState, reason: String?) {
        val multi = if (features.multiObservedRevisions && journal.get(commandId)?.action == RemoteActions.APPLY_MEASUREMENT_PLAN)
            localState().observedProfileRevisionIds.filter { isUuid(it) }.distinct().takeIf { it.isNotEmpty() } else null
        // v1.3: the single key must be one of the list (the Server checks), so it is the first
        // registered revision (ECU primary when present, else the GNSS/IMU revision).
        journal.transition(commandId, state, reason, multi?.first() ?: observedProfile(), rfc3339(clock.nowMs()), ids::newId,
            observedProfileRevisionIds = multi)
    }

    private fun finish(cfg: Cfg, commandId: String, state: CommandState, reason: String?): PollOutcome {
        record(commandId, state, reason)
        flushReports(cfg, holdForProfiles = true)
        return PollOutcome.Processed(commandId, state, reason)
    }

    // ---------------------------------------------------------------- recovery

    /**
     * Once per process: entries interrupted mid-flight become `unknown` (never re-executed). Local
     * journal only, so it also runs while [enabled] is off (S8-C: after a restart the device must not
     * keep showing an interrupted change as in progress).
     */
    private fun recoverInterrupted() {
        if (recovered) return
        recovered = true
        for (e in journal.openEntries()) {
            if (e.state == CommandState.RECEIVED && e.action in RemoteActions.CHANGES_MEASUREMENT) {
                // S10: APPLYING is stored before anything changes, so this one was certainly not applied
                // (e.g. power cut while waiting for the receipt). `unknown` would block later changes.
                record(e.commandId, CommandState.REJECTED, "interrupted_before_apply")
            } else if (e.state == CommandState.RECEIVED || e.state == CommandState.APPLYING ||
                e.state == CommandState.APPLIED_UNVERIFIED) {
                record(e.commandId, CommandState.UNKNOWN, "interrupted_by_restart_from_${e.state.wire}")
            }
        }
    }

    // ---------------------------------------------------------------- reports

    /** Sends pending reports in order; stops at the first retryable failure to keep order. */
    /** Retry-After (or -1) of the last report delivery error in this poll; null = none. */
    private var reportFailure: Long? = null

    private fun flushReports(cfg: Cfg, holdForProfiles: Boolean = false) {
        for (r in journal.pendingReports(cfg.scope)) {
            // A new profile is registered by the next telemetry cycle, before the next poll: until then the
            // Server would only refuse the result. That poll sends it in any case (the bounded wait applies).
            if (holdForProfiles && awaitedProfiles(r).any { !profileRegistered(cfg.scope, it) }) return
            if (!sendReport(cfg, r)) return
        }
    }

    /** Returns false when delivery should be retried later (and later reports must wait). */
    private fun sendReport(cfg: Cfg, r: CommandJournal.Report): Boolean {
        val req = WireReportRequest(
            deviceId = cfg.deviceId, vehicleId = cfg.vehicleId, commandId = r.commandId,
            reportId = r.reportId, state = r.state.wire,
            observedProfileRevisionId = r.observedProfileRevisionId,
            resultReason = r.resultReason, reportedAt = r.reportedAt,
            observedProfileRevisionIds = r.observedProfileRevisionIds?.takeIf { features.multiObservedRevisions })
        return when (val res = api.report(req)) {
            is ApiResult.Ok -> { journal.markReportSent(r.reportId); true }
            is ApiResult.HttpError -> when {
                // wire v1.2: an applied/verified apply report needs its observed profile
                // registered first. Profile registration is the SyncEngine's job (definition
                // first, as soon as records of the new segment are pending), so wait for it
                // (bounded) instead of dropping the report; later reports keep their order.
                res.httpStatus == 422 && res.error?.error?.code == "UNKNOWN_PROFILE_REVISION" &&
                    r.observedProfileRevisionId != null && r.profileWaits + 1 < MAX_PROFILE_WAIT_ATTEMPTS -> {
                    // S13: only this answer uses up the bounded wait (an outage does not). The first ones
                    // come at the normal pace, later ones back off.
                    journal.recordProfileWait(r.reportId, describe(res))
                    if (r.profileWaits + 1 >= PROFILE_WAITS_BEFORE_BACKOFF) reportFailure = res.retryAfterSec ?: -1
                    false
                }
                else -> when (res.httpStatus) {
                // Permanent for this report (state conflict, unknown command, invalid body):
                // keep the local record, stop retrying, continue with later reports.
                400, 404, 409, 410, 413, 422 -> { journal.markReportUndeliverable(r.reportId, describe(res)); true }
                else -> { journal.recordReportFailure(r.reportId, describe(res)); reportFailure = res.retryAfterSec ?: -1; false }
                }
            }
            else -> { journal.recordReportFailure(r.reportId, describe(res)); reportFailure = -1; false }
        }
    }

    // ---------------------------------------------------------------- reconcile

    private fun sendReconcile(cfg: Cfg): ReconcileOutcome {
        val fp = fingerprint(buildReconcile(cfg, "", ""))
        var snap = journal.reconcileSnapshot()
        if (snap == null || snap.fingerprint != fp) {
            val rev = journal.bumpClientStateRevision().toString()
            val body = buildReconcile(cfg, rev, rfc3339(clock.nowMs()))
            snap = CommandJournal.ReconcileSnapshot(rev, fp,
                JSON.encodeToString(WireReconcileRequest.serializer(), body), acknowledged = false)
            journal.saveReconcileSnapshot(snap)
        }
        val body = JSON.decodeFromString(WireReconcileRequest.serializer(), snap.bodyJson)
        return when (val res = api.reconcile(body)) {
            is ApiResult.Ok -> {
                journal.saveReconcileSnapshot(snap.copy(acknowledged = true))
                journal.lastReconcileStatus = res.body.status.take(32)
                // Adopt the Server's active plan revision only when nothing is outstanding.
                // It only selects which approved commands can be delivered; every lease is
                // still validated locally.
                if (features.serverResolvedUnknown) closeServerResolved(res.body.resolvedCommands)
                if (res.body.status == "aligned") {
                    journal.currentPlanRevisionId = res.body.serverExpectedPlanRevisionId
                        ?.takeIf { isUuid(it) }
                }
                ReconcileOutcome.Ok(snap.revision, res.body.status, res.body.reason)
            }
            is ApiResult.HttpError -> {
                // 409 CLIENT_STATE_REVISION_CONFLICT / STALE_CLIENT_STATE: next attempt uses a
                // new revision and a fresh reported_at.
                if (res.httpStatus == 409) journal.invalidateReconcileSnapshot()
                ReconcileOutcome.Failed(describe(res), res.retryAfterSec)
            }
            else -> ReconcileOutcome.Failed(describe(res))
        }
    }

    /**
     * #144 candidate: an administrator closed these commands on the Server after checking the
     * device. A matching local `unknown` entry stops being listed in reconcile (journal kept,
     * nothing re-executed). Any other local state is left alone.
     */
    private fun closeServerResolved(resolved: List<io.github.zawa356.romlogger.core.sync.WireResolvedCommand>) {
        var changed = false
        for (r in resolved.take(MAX_LOCAL_RECORDS)) {
            val e = journal.get(r.commandId) ?: continue
            if (e.state == CommandState.UNKNOWN && !e.locallyClosed && journal.closeLocally(r.commandId)) changed = true
        }
        if (changed) journal.invalidateReconcileSnapshot()
    }

    private fun buildReconcile(cfg: Cfg, revision: String, reportedAt: String): WireReconcileRequest {
        val st = localState()
        val records = journal.openEntries(cfg.scope).takeLast(MAX_LOCAL_RECORDS).map { e ->
            JsonObject(mapOf(
                "command_id" to JsonPrimitive(e.commandId),
                "action" to JsonPrimitive(e.action),
                "plan_revision_id" to JsonPrimitive(e.planRevisionId),
                "state" to JsonPrimitive(e.state.wire),
                "result_reason" to JsonPrimitive(e.resultReason),
                "updated_at" to JsonPrimitive(rfc3339(e.updatedAtMs)),
            ))
        }
        return WireReconcileRequest(
            deviceId = cfg.deviceId, vehicleId = cfg.vehicleId,
            reportedAt = reportedAt, clientStateRevision = revision,
            currentRunId = st.currentRunId?.takeIf { isUuid(it) },
            observedProfileRevisionId = observedProfile(),
            lastCommandId = journal.lastCommandId?.takeIf { isUuid(it) },
            localExecutionRecords = records)
    }

    /** Content identity of a reconcile body excluding revision and reported_at. */
    private fun fingerprint(templ: WireReconcileRequest): String =
        JSON.encodeToString(WireReconcileRequest.serializer(), templ.copy(clientStateRevision = "", reportedAt = ""))

    // ---------------------------------------------------------------- helpers

    private data class Cfg(val deviceId: String, val vehicleId: String, val scope: String)

    private fun configured(): Cfg? {
        val s = settings()
        val d = s.deviceId
        val v = s.vehicleId
        if (s.serverBaseUrl.isNullOrBlank() || !isUuid(d) || !isUuid(v)) return null
        // Same form as ConnectionScope.registrationKey.
        val scope = "${ConnectionScopes.originOf(s.serverBaseUrl) ?: s.serverBaseUrl.trim()}|$d|$v"
        journal.bindScope(scope)
        return Cfg(d!!, v!!, scope)
    }

    private fun observedProfile(): String? = localState().observedProfileRevisionId?.takeIf { isUuid(it) }

    private fun describe(r: ApiResult<*>): String = when (r) {
        is ApiResult.Ok -> "ok"
        is ApiResult.HttpError -> "http_${r.httpStatus}" + (r.error?.error?.code?.let { ":$it" } ?: "")
        is ApiResult.NetworkError -> "network"
        is ApiResult.NotConfigured -> "not_configured:${r.reason}"
    }

    companion object {
        const val DEFAULT_CLOCK_SKEW_MS = 120_000L
        /** Server ReconcileRequest.local_execution_records max_length. */
        const val MAX_LOCAL_RECORDS = 64
        /** Report attempts while the Server does not yet know the observed profile (then undeliverable). */
        const val MAX_PROFILE_WAIT_ATTEMPTS = 20
        /** S13: such answers in a row before the poll backs off. */
        const val PROFILE_WAITS_BEFORE_BACKOFF = 5
        /** Outcome reason when the device-side claim/reconcile stop switch is off. */
        const val DISABLED_REASON = "remote_commands_disabled"
        private val JSON = Json { encodeDefaults = true }

        /** Parses RFC 3339 with offset (`Z` or `+00:00`, any fraction). Null when invalid. */
        fun parseTime(s: String): Long? = try {
            OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
        } catch (e: Exception) { null }
    }
}
