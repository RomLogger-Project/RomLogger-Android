package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.PresetValidation
import io.github.zawa356.romlogger.core.config.profile.InvalidProfileException
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.sync.WireCommandLease

/**
 * Logger side of a measurement change, implemented by the app's logging session.
 * Never touches the vehicle: it only changes what the logger reads and how often.
 */
interface MeasurementProfileSwitcher {
    /** Revision selected for acquisition (in use now, or used by the next run). */
    fun activeRevision(): ProfileRevision?

    /**
     * Makes [revision] the active one. While logging this must start a new segment under
     * the same run, keeping every sample already recorded or buffered (no data loss).
     * Returns false when the switch was refused; the previous revision then stays active.
     */
    fun switchTo(profile: MeasurementProfile, revision: ProfileRevision): Boolean
}

/** Meter side of a display change (owned by the UI; see core/config/display). */
interface DisplayPresetSink {
    fun active(): DisplayPreset?
    /** Replaces the shown preset. Must not change acquisition. */
    fun apply(preset: DisplayPreset): Boolean
}

/**
 * Applies already validated remote changes locally, keeping measurement and display
 * separate:
 * - measurement: a new immutable [ProfileRevision] (→ new segment) only when the content
 *   hash changes; identical content keeps the active revision;
 * - display: the preset is replaced; the measurement profile is never touched.
 */
class RemoteConfigApplier(
    private val revisions: ProfileRevisionFactory,
    private val definitionFingerprint: () -> String,
    private val switcher: MeasurementProfileSwitcher,
    private val display: DisplayPresetSink? = null,
) {
    fun applyMeasurement(profile: MeasurementProfile): RemoteApplyResult {
        val current = switcher.activeRevision()
        val next = try {
            revisions.createOrReuse(profile, definitionFingerprint(), current)
        } catch (e: InvalidProfileException) {
            return RemoteApplyResult.Rejected(MeasurementPlanTranslator.PROFILE_INVALID_PREFIX + e.result.codes().first())
        } catch (e: IllegalArgumentException) {
            return RemoteApplyResult.Rejected("profile_invalid", e.message.orEmpty().take(200))
        }
        if (current != null && next.profileRevisionId == current.profileRevisionId) {
            return RemoteApplyResult.MeasurementUnchanged(current.profileRevisionId)
        }
        return if (switcher.switchTo(profile, next)) RemoteApplyResult.MeasurementSwitched(next.profileRevisionId)
        else RemoteApplyResult.Failed("profile_switch_refused")
    }

    fun applyDisplayPreset(preset: DisplayPreset): RemoteApplyResult {
        val sink = display ?: return RemoteApplyResult.Rejected("display_not_available")
        when (val v = DisplayPresetValidator.validate(preset)) {
            is PresetValidation.Rejected -> return RemoteApplyResult.Rejected("display_preset_invalid", v.reasons.joinToString("; ").take(200))
            is PresetValidation.Accepted -> Unit
        }
        val active = sink.active()
        if (active != null && active.presetId == preset.presetId) {
            if (active == preset) return RemoteApplyResult.Rejected("display_preset_already_active")
            if (preset.version <= active.version) return RemoteApplyResult.Rejected("display_preset_version_not_newer")
        }
        return if (sink.apply(preset)) RemoteApplyResult.DisplayApplied(preset.presetId, preset.version)
        else RemoteApplyResult.Failed("display_apply_refused")
    }
}

/**
 * `apply_measurement_plan` handler (S2-D). Disabled unless
 * [RemoteConfigFlags.applyMeasurementPlan] is set, which production wiring does not do.
 *
 * [planPayload] returns the raw `measurement_plan` JSON for a lease. Server main has no
 * such field and [WireCommandLease] does not carry it, so today only tests/mock wiring
 * supply it; the real source is added once the Server contract (RomRaiderServer #84 or
 * successor) is merged into Server main.
 *
 * PROVISIONAL revision rule: taken from the unmerged RomRaiderServer #84, where an apply
 * lease carries the NEW plan. Server main's claim only returns leases whose
 * plan_revision_id equals current_plan_revision_id, so against main every lease would be
 * rejected as `plan_already_current` (harmless while the flag is OFF). Re-derive this rule
 * once a plan delivery contract is merged into Server main.
 *
 * Not checked yet (deferred until the contract defines them): `content_hash` against the
 * plan content (the Server's canonical hashing is not specified) and
 * `capability_snapshot_id` (the Agent keeps no capability snapshot IDs).
 *
 * Local rules on top of the processor's generic checks (expiry, duplicate command_id,
 * local safety gate incl. `suspend_ai_changes`, allowlist):
 * - the lease installs a NEW plan, so it does not require the reconciled current plan;
 *   a lease for the plan that is already current, or for a plan already applied by an
 *   earlier command, is rejected (no repeated application);
 * - the payload's plan_revision_id must equal the lease's;
 * - the plan must translate to a valid local profile ([MeasurementPlanTranslator]);
 * - the device/vehicle assignment must be unchanged between acceptance and application.
 */
class ApplyMeasurementPlanHandler(
    flags: RemoteConfigFlags,
    private val journal: CommandJournal,
    private val planPayload: (WireCommandLease) -> String?,
    private val translator: MeasurementPlanTranslator,
    private val applier: RemoteConfigApplier,
    private val switcher: MeasurementProfileSwitcher,
    /** Current (device_id, vehicle_id) assignment. */
    private val scope: () -> Pair<String?, String?>,
) : CommandHandler {
    override val enabled: Boolean = flags.applyMeasurementPlan
    override val requiresCurrentPlanMatch: Boolean get() = false

    private class Accepted(val profile: MeasurementProfile, val scope: Pair<String?, String?>)

    private val accepted = HashMap<String, Accepted>()
    private val targets = HashMap<String, String>()

    override fun precheck(lease: WireCommandLease): String? {
        // The processor handles one lease at a time; anything left from an earlier lease
        // (e.g. its pre-apply recheck failed) is stale and must never be applied.
        accepted.clear()
        targets.clear()
        // Still require a plan adopted from an aligned reconcile, even though this action
        // installs a different one: no remote change before the Server state is known.
        val current = journal.currentPlanRevisionId ?: return "no_current_plan"
        if (lease.planRevisionId == current) return "plan_already_current"
        if (isApplied(lease.planRevisionId)) return "plan_already_applied"
        val raw = planPayload(lease) ?: return "plan_payload_missing"
        val plan = try { DraftMeasurementPlanJson.decode(raw) } catch (e: IllegalArgumentException) { return "plan_malformed" }
        if (plan.planRevisionId != lease.planRevisionId) return "plan_revision_mismatch"
        return when (val t = translator.translate(plan)) {
            is MeasurementPlanTranslator.Result.Rejected -> "plan_rejected:${t.code}"
            is MeasurementPlanTranslator.Result.Ok -> { accepted[lease.commandId] = Accepted(t.profile, scope()); null }
        }
    }

    override fun apply(lease: WireCommandLease): HandlerResult {
        val a = accepted.remove(lease.commandId) ?: return HandlerResult.Failed("not_accepted")
        if (scope() != a.scope) return HandlerResult.Failed("scope_changed")
        return when (val r = applier.applyMeasurement(a.profile)) {
            is RemoteApplyResult.MeasurementSwitched -> { targets[lease.commandId] = r.profileRevisionId; HandlerResult.Ok }
            is RemoteApplyResult.MeasurementUnchanged -> { targets[lease.commandId] = r.profileRevisionId; HandlerResult.Ok }
            is RemoteApplyResult.Rejected -> HandlerResult.Failed(r.code)
            is RemoteApplyResult.Failed -> HandlerResult.Failed(r.code)
            is RemoteApplyResult.DisplayApplied -> HandlerResult.Failed("unexpected_result")
        }
    }

    override fun verify(lease: WireCommandLease): HandlerResult {
        val target = targets.remove(lease.commandId) ?: return HandlerResult.Failed("no_target_revision")
        if (switcher.activeRevision()?.profileRevisionId != target) return HandlerResult.Failed("profile_not_active")
        journal.setMeta(appliedKey(lease.planRevisionId), target)
        return HandlerResult.Ok
    }

    private fun isApplied(planRevisionId: String) = journal.meta(appliedKey(planRevisionId)) != null

    private fun appliedKey(planRevisionId: String) = "applied_plan:$planRevisionId"
}

/**
 * Local receiving interface for Server-provided display presets. There is NO wire action
 * or payload for this in Server main (RomRaiderServer #84 §6 lists it as an Issue
 * candidate), so nothing calls this in production and [RemoteConfigFlags.applyDisplayPreset]
 * is OFF. Kept so the future contract only has to deliver JSON here.
 *
 * Local user intervention wins: paused remote changes and suspended AI changes both block
 * it. A display change never changes the measurement profile.
 *
 * KNOWN GAP (no contract to check against): no expiry, target device/vehicle or
 * instruction-ID duplicate check. Only an identical or not-newer preset of the same ID is
 * refused. These checks must be added together with the Server contract before the flag
 * can be turned on.
 */
class RemoteDisplayPresetReceiver(
    private val flags: RemoteConfigFlags,
    private val applier: RemoteConfigApplier,
    private val remoteChangesPaused: () -> Boolean,
    private val aiChangesSuspended: () -> Boolean,
) {
    fun receive(presetJson: String): RemoteApplyResult {
        if (!flags.applyDisplayPreset) return RemoteApplyResult.Rejected("display_preset_remote_disabled")
        if (remoteChangesPaused()) return RemoteApplyResult.Rejected("local_safety_gate:remote_changes_paused_by_user")
        if (aiChangesSuspended()) return RemoteApplyResult.Rejected("local_safety_gate:ai_changes_suspended")
        if (presetJson.length > MAX_JSON_CHARS) return RemoteApplyResult.Rejected("display_preset_too_large")
        return when (val v = DisplayPresetValidator.decode(presetJson)) {
            is PresetValidation.Rejected -> RemoteApplyResult.Rejected("display_preset_invalid", v.reasons.joinToString("; ").take(200))
            is PresetValidation.Accepted -> applier.applyDisplayPreset(v.preset)
        }
    }

    companion object {
        const val MAX_JSON_CHARS = 64 * 1024
    }
}
