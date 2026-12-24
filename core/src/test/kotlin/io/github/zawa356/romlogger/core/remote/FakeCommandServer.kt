package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.WireBatchRequest
import io.github.zawa356.romlogger.core.sync.WireBatchResponse
import io.github.zawa356.romlogger.core.sync.WireClaimRequest
import io.github.zawa356.romlogger.core.sync.WireClaimResponse
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.sync.WireErrorDetail
import io.github.zawa356.romlogger.core.sync.WireErrorResponse
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionRequest
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionResponse
import io.github.zawa356.romlogger.core.sync.WireReconcileRequest
import io.github.zawa356.romlogger.core.sync.WireReconcileResponse
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.sync.WireStatusRequest
import io.github.zawa356.romlogger.core.sync.WireStatusResult

/**
 * In-memory fake of the Server command endpoints, modelled on RomRaiderServer b9f97cd
 * product_v1/commands.py: claim requires the latest reconcile to carry the same
 * client_state_revision and no local_execution_records; same revision with different
 * content is 409; report_id is idempotent by content and conflicting reuse is 409; the
 * lease stays redeliverable while its status is `leased`.
 */
class FakeCommandServer(var planRevisionId: String? = null) : AgentApi {
    val reconciles = mutableListOf<WireReconcileRequest>()
    private val reconcileByRevision = mutableMapOf<String, WireReconcileRequest>()
    val reports = mutableListOf<WireReportRequest>()
    private val reportById = mutableMapOf<String, WireReportRequest>()
    val claims = mutableListOf<WireClaimRequest>()
    val status = mutableMapOf<String, String>()

    /** Next leases to hand out (in order). A lease stays queued until a report arrives. */
    val queue = ArrayDeque<WireCommandLease>()
    /** When true, the same lease is redelivered even after reports (simulates lost reports). */
    var redeliverAlways = false
    var failReports = false
    /** Server #150/#152: refuses `received` with this status (delivery withdrawn). */
    var refuseReceipt: Int? = null
    var failReconcile = false
    /** Forces the reconcile status (e.g. "action_required"); null = derived as before. */
    var reconcileStatus: String? = null
    /** wire v1.2: apply reports naming these profiles get 422 UNKNOWN_PROFILE_REVISION (not registered yet). */
    val unregisteredProfiles = mutableSetOf<String>()
    /** Every network call (stop-switch tests). */
    val calls: Int get() = reconciles.size + claims.size + reports.size + rejectedReports
    var rejectedReports = 0
    /** S5 #144 candidate: commands closed by an administrator, returned in reconcile. */
    val resolved = mutableListOf<io.github.zawa356.romlogger.core.sync.WireResolvedCommand>()
    /** S5 #146 candidate: when true, apply is not delivered if claim.applied_plan_revision_id == lease plan. */
    var useAppliedPlanField = false

    override fun putProfileRevision(req: WireProfileRevisionRequest): ApiResult<WireProfileRevisionResponse> = error("unused")
    override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> = error("unused")
    override fun postStatus(req: WireStatusRequest): ApiResult<WireStatusResult> = error("unused")

    override fun putCapabilitySnapshot(snapshotId: String, req: io.github.zawa356.romlogger.core.sync.WireCapabilitySnapshotRequest): ApiResult<WireStatusResult> = error("unused")

    override fun reconcile(req: WireReconcileRequest): ApiResult<WireReconcileResponse> {
        if (failReconcile) return ApiResult.NetworkError("down")
        val prior = reconcileByRevision[req.clientStateRevision]
        if (prior != null && prior != req) return ApiResult.HttpError(409, null, null)
        reconcileByRevision[req.clientStateRevision] = req
        reconciles += req
        val status = when {
            reconcileStatus != null -> reconcileStatus!!
            req.localExecutionRecords.isNotEmpty() -> "action_required"
            else -> "aligned"
        }
        return ApiResult.Ok(200, WireReconcileResponse(status, planRevisionId, null, resolved.toList()))
    }

    override fun claim(req: WireClaimRequest): ApiResult<WireClaimResponse> {
        claims += req
        val last = reconciles.lastOrNull()
        if (last == null || last.clientStateRevision != req.clientStateRevision) return none()
        if (last.localExecutionRecords.isNotEmpty()) return none()
        val lease = queue.firstOrNull() ?: return none()
        if (useAppliedPlanField && req.includeAppliedPlan && lease.action == "apply_measurement_plan" && req.appliedPlanRevisionId == lease.planRevisionId) return none()
        if (!redeliverAlways && status[lease.commandId] != null && status[lease.commandId] != "leased") {
            queue.removeFirst()
            return claim(req)
        }
        status.putIfAbsent(lease.commandId, "leased")
        return ApiResult.Ok(200, WireClaimResponse("leased", lease))
    }

    override fun report(req: WireReportRequest): ApiResult<WireStatusResult> {
        if (failReports) return ApiResult.NetworkError("down")
        refuseReceipt?.takeIf { req.state == "received" }?.let { rejectedReports++; return ApiResult.HttpError(it, null, null) }
        if ((req.observedProfileRevisionId in unregisteredProfiles || "*" in unregisteredProfiles) && req.state in setOf("applied_unverified", "verified")) {
            rejectedReports++
            return ApiResult.HttpError(422, WireErrorResponse(null, WireErrorDetail("UNKNOWN_PROFILE_REVISION",
                "Observed profile revision is not registered for this device", false)), null)
        }
        val old = reportById[req.reportId]
        if (old != null) {
            return if (old == req) ApiResult.Ok(200, WireStatusResult("already_recorded"))
            else ApiResult.HttpError(409, null, null)
        }
        reportById[req.reportId] = req
        reports += req
        status[req.commandId] = req.state
        return ApiResult.Ok(200, WireStatusResult("recorded"))
    }

    fun statesFor(commandId: String) = reports.filter { it.commandId == commandId }.map { it.state }

    private fun none() = ApiResult.Ok(200, WireClaimResponse("none", null))
}
