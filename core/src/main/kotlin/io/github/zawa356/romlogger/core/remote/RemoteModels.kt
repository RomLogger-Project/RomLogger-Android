package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.sync.WireCommandLease

/**
 * Actions this Agent may ever accept (local allowlist). An action must ALSO have an
 * enabled [CommandHandler] to be executed. Anything else is rejected as unsupported:
 * wire v1 §7 says unknown actions are refused, never mapped to a known meaning.
 *
 * Server b9f97cd only delivers [SUSPEND_AI_CHANGES]. [APPLY_MEASUREMENT_PLAN] exists
 * in the OpenAPI enum but is not delivered and has no plan payload in wire v1; its
 * handler is a mock that production wiring keeps disabled.
 */
object RemoteActions {
    const val SUSPEND_AI_CHANGES = "suspend_ai_changes"
    const val APPLY_MEASUREMENT_PLAN = "apply_measurement_plan"

    val LOCAL_ALLOWLIST: Set<String> = setOf(SUSPEND_AI_CHANGES, APPLY_MEASUREMENT_PLAN)

    /** Actions that change what or how the logger measures. Never a vehicle write. */
    val CHANGES_MEASUREMENT: Set<String> = setOf(APPLY_MEASUREMENT_PLAN)
}

/** Command states, spelled as in wire v1 IF-006 (`state`). */
enum class CommandState(val wire: String, val terminal: Boolean) {
    RECEIVED("received", false),
    REJECTED("rejected", true),
    APPLYING("applying", false),
    APPLIED_UNVERIFIED("applied_unverified", false),
    VERIFIED("verified", true),
    FAILED("failed", true),
    EXPIRED("expired", true),
    CANCELLED("cancelled", true),
    UNKNOWN("unknown", false);

    companion object {
        fun fromWire(s: String): CommandState = entries.first { it.wire == s }
    }
}

/** Local facts reported in reconcile/report and checked against leases. */
data class LocalRemoteState(
    val currentRunId: String? = null,
    /** Profile revision the logger is actually using right now (observed, not desired). */
    val observedProfileRevisionId: String? = null,
    /** S5: primary + derived GNSS/IMU revisions in effect (for the #145 candidate report field). */
    val observedProfileRevisionIds: List<String> = emptyList(),
)

/**
 * Server contract extensions this Agent may use. ALL OFF by default = exactly the Server main
 * dc82937 wire (old Servers forbid unknown request keys). [M3] = wire v1.3 confirmed in
 * RomRaiderServer PR #147 (sprint/m3-remote-plan-integration bfd50a2, docs
 * measurement_plan_v1.md §3-4); enabled in a build only when its Server runs v1.3.
 */
data class RemoteContractFeatures(
    /**
     * #146: claim always carries `applied_plan_revision_id` (UUID or explicit null);
     * `current_plan_revision_id` is the approved scope from a reconcile re-sent before each claim.
     */
    val appliedPlanRevisionInClaim: Boolean = false,
    /**
     * #145: apply reports carry `observed_profile_revision_ids` (registered revisions that carry
     * the applied observations, one per sensor_kind). Also allows plans without ECU parameters.
     */
    val multiObservedRevisions: Boolean = false,
    /**
     * NOT in the confirmed #144 contract (the Server resolves `unknown` by operator CLI and does
     * not tell the device). Kept only as an inert fixture hook; always false in [M3].
     */
    val serverResolvedUnknown: Boolean = false,
) {
    companion object {
        val LEGACY = RemoteContractFeatures()
        /** Wire v1.3 (Server PR #147). */
        val M3 = RemoteContractFeatures(appliedPlanRevisionInClaim = true, multiObservedRevisions = true)
    }
}

sealed class GateDecision {
    object Allow : GateDecision()
    data class Deny(val reason: String) : GateDecision()
}

/**
 * Local safety gate consulted right before a command is accepted and again before it is
 * applied. Local user intervention always wins: the Server cannot override it.
 */
fun interface LocalSafetyGate {
    fun evaluate(action: String): GateDecision
}

/**
 * Default gate:
 * - the user paused remote changes -> every remote action is denied;
 * - the user stopped logging -> actions that change measurement are denied (a remote
 *   command must never restart or reshape logging the user stopped);
 * - AI-driven changes are suspended -> actions that change measurement are denied.
 */
class DefaultLocalSafetyGate(
    private val remoteChangesPaused: () -> Boolean,
    private val loggingStoppedByUser: () -> Boolean,
    private val aiChangesSuspended: () -> Boolean = { false },
) : LocalSafetyGate {
    override fun evaluate(action: String): GateDecision = when {
        remoteChangesPaused() -> GateDecision.Deny("remote_changes_paused_by_user")
        action in RemoteActions.CHANGES_MEASUREMENT && loggingStoppedByUser() ->
            GateDecision.Deny("logging_stopped_by_user")
        action in RemoteActions.CHANGES_MEASUREMENT && aiChangesSuspended() ->
            GateDecision.Deny("ai_changes_suspended")
        else -> GateDecision.Allow
    }
}

sealed class HandlerResult {
    object Ok : HandlerResult()
    data class Failed(val reason: String) : HandlerResult()
}

/** Executes one allowlisted action. Implementations must not write to the vehicle/ECU. */
interface CommandHandler {
    /** A disabled handler makes its action "unsupported" (rejected before anything else). */
    val enabled: Boolean get() = true

    /**
     * true (default): the lease's plan revision must equal the plan revision adopted from
     * reconcile (`stale_plan_revision` otherwise). An action that installs a NEW plan (the
     * draft `apply_measurement_plan` delivery) sets false and enforces its own revision
     * rules in [precheck]. Only consulted for enabled handlers.
     */
    val requiresCurrentPlanMatch: Boolean get() = true

    /** Extra action-specific validation before acceptance; returns a reject reason or null. */
    fun precheck(lease: WireCommandLease): String? = null

    /** Applies the action. Exceptions are treated as `failed`. */
    fun apply(lease: WireCommandLease): HandlerResult

    /** Checks the effect is actually in place (`verified` only after this succeeds). */
    fun verify(lease: WireCommandLease): HandlerResult
}

/** Result of [RemoteCommandProcessor.pollOnce]. */
sealed class PollOutcome {
    data class NotConfigured(val reason: String) : PollOutcome()
    data class ReconcileFailed(val reason: String, val retryAfterSec: Long? = null) : PollOutcome()
    data class ClaimFailed(val reason: String, val retryAfterSec: Long? = null) : PollOutcome()
    object NoCommand : PollOutcome()
    /**
     * S5: earlier reports are still undelivered; no new lease is taken until they are.
     * [failed] = a delivery error (back off; [retryAfterSec] when the Server sent one), false =
     * waiting for the profile registration (no backoff).
     */
    data class ReportsPending(val failed: Boolean, val retryAfterSec: Long?) : PollOutcome()
    /** S5: apply enabled and the reconcile answer is not `aligned`: no claim (retried with backoff). */
    data class NotAligned(val status: String) : PollOutcome()
    /** Redelivered command already in the journal: not executed again, last report re-sent. */
    data class Duplicate(val commandId: String, val state: CommandState) : PollOutcome()
    data class Processed(val commandId: String, val state: CommandState, val reason: String?) : PollOutcome()
}

/** Result of [RemoteCommandProcessor.reconcile]. */
sealed class ReconcileOutcome {
    data class NotConfigured(val reason: String) : ReconcileOutcome()
    data class Ok(val clientStateRevision: String, val status: String, val reason: String?) : ReconcileOutcome()
    data class Failed(val reason: String, val retryAfterSec: Long? = null) : ReconcileOutcome()
}
