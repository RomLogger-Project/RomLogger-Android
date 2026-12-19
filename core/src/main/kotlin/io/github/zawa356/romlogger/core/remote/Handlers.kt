package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.sync.WireCommandLease

/**
 * Persistent local flags affected by remote commands (stored in `remote_meta`).
 * Only the local user can clear "AI-driven changes suspended"; there is no remote resume.
 */
class RemoteFlags(private val journal: CommandJournal) {
    val aiChangesSuspended: Boolean get() = journal.meta(CommandJournal.K_AI_SUSPENDED) == "1"

    internal fun suspendAiChanges() = journal.setMeta(CommandJournal.K_AI_SUSPENDED, "1")

    /** Local user action only (settings screen). Never called from a remote command. */
    fun resumeAiChangesByUser() = journal.setMeta(CommandJournal.K_AI_SUSPENDED, null)
}

/**
 * `suspend_ai_changes` (the only action Server b9f97cd delivers): sets a persistent local
 * flag that blocks AI/remote-driven measurement changes. No vehicle or logger effect.
 */
class SuspendAiChangesHandler(private val flags: RemoteFlags) : CommandHandler {
    override fun apply(lease: WireCommandLease): HandlerResult {
        flags.suspendAiChanges()
        return HandlerResult.Ok
    }

    override fun verify(lease: WireCommandLease): HandlerResult =
        if (flags.aiChangesSuspended) HandlerResult.Ok else HandlerResult.Failed("flag_not_set")
}

/**
 * MOCK ONLY. `apply_measurement_plan` is listed in the OpenAPI enum, but Server b9f97cd
 * does not deliver it and wire v1 carries no plan payload (only `plan_revision_id`). This
 * handler exists to exercise the local pipeline in tests/mock mode.
 *
 * Production wiring must pass `enabled = false`: the processor then rejects the action as
 * `unsupported_action` before any other step.
 *
 * @param validatePlan local check that the referenced plan revision is known and safe.
 * @param applyPlan switches the logger to the plan (a logger setting; never an ECU write).
 * @param isPlanActive verification that the plan is actually in effect.
 */
class MockApplyMeasurementPlanHandler(
    override val enabled: Boolean,
    private val validatePlan: (planRevisionId: String) -> Boolean,
    private val applyPlan: (planRevisionId: String) -> Boolean,
    private val isPlanActive: (planRevisionId: String) -> Boolean,
) : CommandHandler {
    override fun precheck(lease: WireCommandLease): String? =
        if (validatePlan(lease.planRevisionId)) null else "plan_validation_failed"

    override fun apply(lease: WireCommandLease): HandlerResult =
        if (applyPlan(lease.planRevisionId)) HandlerResult.Ok else HandlerResult.Failed("plan_apply_failed")

    override fun verify(lease: WireCommandLease): HandlerResult =
        if (isPlanActive(lease.planRevisionId)) HandlerResult.Ok else HandlerResult.Failed("plan_not_active")
}
