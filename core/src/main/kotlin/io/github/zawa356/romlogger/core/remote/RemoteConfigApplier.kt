package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.PresetValidation
import io.github.zawa356.romlogger.core.config.profile.InvalidProfileException
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    /** S8-C (#66): as above, refused when the current run is no longer [expectedRunId] (null = any). */
    fun switchTo(profile: MeasurementProfile, revision: ProfileRevision, expectedRunId: String?): Boolean =
        switchTo(profile, revision)

    /** S13: what is being recorded now, to return to it when a switch fails; null = unknown (then never restored). */
    fun activeConfiguration(): ActiveConfiguration? = null

    /** S13: back to [previous] in the same run (new segment, same immutable revision). False = refused. */
    fun restore(previous: ActiveConfiguration, expectedRunId: String, bindings: (ActiveConfiguration) -> List<SourceBinding>): Boolean = false
}

/** S13: configuration in effect before a remote switch, with the rates that were really requested. */
class ActiveConfiguration(val profile: MeasurementProfile, val revision: ProfileRevision)

/**
 * S13: device side of going back, once, to the configuration in effect before a remote switch whose
 * new ECU link failed or got clearly worse. The failed link is already stopped when these are called.
 */
interface SwitchRecovery {
    /** Null when going back is safe now, else why not (nothing is opened then). [failure]: why the switch failed. */
    fun refusal(failure: String): String?

    /** Sources for [previous]; throws when the link may not be opened again. */
    fun bindings(previous: ActiveConfiguration): List<SourceBinding>

    /** Waits (bounded) until the previous configuration is recorded again; null = back, else a reason with the ECU stopped. */
    fun awaitRestored(previous: ActiveConfiguration): String?

    /** Measured facts before/after the switch, for the event. */
    fun evidence(): JsonObject = JsonObject(emptyMap())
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
    /** [expectedRunId]: run the change was accepted for; another run is never switched (null = not run-bound). */
    fun applyMeasurement(profile: MeasurementProfile, expectedRunId: String? = null): RemoteApplyResult {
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
        val switched = if (expectedRunId == null) switcher.switchTo(profile, next) else switcher.switchTo(profile, next, expectedRunId)
        return if (switched) RemoteApplyResult.MeasurementSwitched(next.profileRevisionId)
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
 * `apply_measurement_plan` handler (S2-D, connected to wire v1.2 in S4-A3). Disabled unless
 * [RemoteConfigFlags.applyMeasurementPlan] is set, which production wiring never does
 * (only isolated synthetic tests do).
 *
 * [planPayload] returns the raw `measurement_plan` JSON of a lease (default: the lease's
 * [WireCommandLease.measurementPlan], RomRaiderServer main b2c46fc measurement_plan_v1.md §4).
 *
 * Revision rule (re-derived from Server b2c46fc `commands.claim`): an apply lease installs a
 * NEW plan; the Server delivers it only when the claim's `current_plan_revision_id` differs,
 * and the processor then reports the locally applied plan there. Locally:
 * - the Server state must be known: the last reconcile was `aligned` (no outstanding or
 *   unknown execution); otherwise `server_state_not_aligned`;
 * - a lease for the plan already applied here (`plan_already_current`) or for a plan an
 *   earlier command applied (`plan_already_applied`) is rejected: no repeated application;
 * - the payload's plan_revision_id must equal the lease's;
 * - the plan must translate to a valid local profile ([MeasurementPlanTranslator]: schema,
 *   known parameters, units, sensor kinds, rates, K-Line limit);
 * - the device/vehicle assignment must be unchanged between acceptance and application.
 *
 * Previous settings are kept when a plan is refused (`rejected`, nothing changed) and when
 * a switch fails (`failed: profile_switch_refused`, the previous revision stays active);
 * the two are reported differently.
 *
 * Not checked (P2, documented in docs/progress/S4-A3-server-e2e.md): `content_hash`
 * (Server-side canonical digest, not meant to be recomputed by the Agent per
 * measurement_plan_v1.md §6) and `capability_snapshot_id` (the Agent sends no capability
 * snapshots yet).
 */
class ApplyMeasurementPlanHandler(
    flags: RemoteConfigFlags,
    private val journal: CommandJournal,
    private val planPayload: (WireCommandLease) -> String? = { it.measurementPlan?.toString() },
    private val translator: MeasurementPlanTranslator,
    private val applier: RemoteConfigApplier,
    private val switcher: MeasurementProfileSwitcher,
    /** Current (device_id, vehicle_id) assignment. */
    private val scope: () -> Pair<String?, String?>,
    /**
     * S5: device-side enable switch read on every lease, OR-ed with [RemoteConfigFlags.applyMeasurementPlan]
     * (isolated tests). The product passes the owner-enabled [RemoteTestSession]; default off.
     */
    private val sessionEnabled: () -> Boolean = { false },
    /** S5: extra device precondition right before acceptance and application; a reject reason or null. */
    private val environmentCheck: () -> String? = { null },
    /**
     * S5: current run. When set, "already applied" is tracked per run: a new run starts on the
     * device's own profile, so the same plan can be applied again by a NEW approved command
     * (still never twice in one run, never the same command twice). null = global (S4-A3).
     */
    private val currentRunId: () -> String? = { null },
    /**
     * S5/M3: plans without ECU parameters (GNSS/IMU only) need the multi-revision report (#145):
     * the primary revision then carries no registered observations. Rejected when false.
     */
    private val sensorOnlyPlansAllowed: Boolean = false,
    /**
     * S6 review P1-1: optional readiness of the new sources after a switch, checked in [verify]
     * before `verified` and before the applied plan is persisted. Returns null when the new
     * revision's sources work, else a failure reason (the switch is then reported failed).
     * null (default) = unchanged behaviour (revision active = verified).
     */
    private val switchReadiness: ((MeasurementProfile) -> String?)? = null,
    /** S13: one attempt to go back when [switchReadiness] failed; null = never (unchanged behaviour). */
    private val recovery: SwitchRecovery? = null,
    /** S13: records the outcome of a failed switch in the run (run ID, event data). */
    private val recordFallback: (String, JsonObject) -> Unit = { _, _ -> },
) : CommandHandler {
    private val flagEnabled = flags.applyMeasurementPlan
    override val enabled: Boolean get() = flagEnabled || sessionEnabled()
    override val requiresCurrentPlanMatch: Boolean get() = false

    private class Accepted(val profile: MeasurementProfile, val scope: Pair<String?, String?>, val runId: String?)

    private val accepted = HashMap<String, Accepted>()
    private val targets = HashMap<String, String>()
    /** [previous]: null when nothing was switched or the earlier configuration is unknown. */
    private class Switched(val profile: MeasurementProfile, val runId: String?, val previous: ActiveConfiguration? = null)
    private val switchedProfiles = HashMap<String, Switched>()

    private class LastSwitch(val planRevisionId: String, val profileRevisionId: String, val runId: String?)
    /** Last plan whose configuration this process switched to, verified or not (display only). */
    @Volatile private var lastSwitch: LastSwitch? = null

    override fun precheck(lease: WireCommandLease): String? {
        // The processor handles one lease at a time; anything left from an earlier lease
        // (e.g. its pre-apply recheck failed) is stale and must never be applied.
        accepted.clear()
        targets.clear()
        switchedProfiles.clear()
        // No remote change before the Server state is known (aligned reconcile).
        if (journal.lastReconcileStatus != "aligned") return "server_state_not_aligned"
        environmentCheck()?.let { return it }
        if (lease.planRevisionId == currentAppliedPlan()) return "plan_already_current"
        if (isApplied(lease.planRevisionId)) return "plan_already_applied"
        val raw = planPayload(lease) ?: return "plan_payload_missing"
        val plan = try { MeasurementPlanJson.decode(raw) } catch (e: IllegalArgumentException) { return "plan_malformed" }
        if (plan.planRevisionId != lease.planRevisionId) return "plan_revision_mismatch"
        return when (val t = translator.translate(plan)) {
            is MeasurementPlanTranslator.Result.Rejected -> "plan_rejected:${t.code}"
            is MeasurementPlanTranslator.Result.Ok -> {
                if (t.profile.ecuParameters.isEmpty() && !sensorOnlyPlansAllowed) return "plan_rejected:sensor_only_plan_unsupported"
                accepted[lease.commandId] = Accepted(t.profile, scope(), currentRunId()); null
            }
        }
    }

    override fun apply(lease: WireCommandLease): HandlerResult {
        val a = accepted.remove(lease.commandId) ?: return HandlerResult.Failed("not_accepted")
        if (scope() != a.scope) return HandlerResult.Failed("scope_changed")
        // Never apply an instruction accepted in one run to another run (stop/start in between).
        if (currentRunId() != a.runId) return HandlerResult.Failed("run_changed")
        if (!enabled) return HandlerResult.Failed("remote_apply_disabled_before_apply")
        environmentCheck()?.let { return HandlerResult.Failed(it) }
        val previous = if (recovery != null) switcher.activeConfiguration() else null
        return when (val r = applier.applyMeasurement(a.profile, a.runId)) {
            is RemoteApplyResult.MeasurementSwitched -> {
                targets[lease.commandId] = r.profileRevisionId
                switchedProfiles[lease.commandId] = Switched(a.profile, a.runId, previous)
                lastSwitch = LastSwitch(lease.planRevisionId, r.profileRevisionId, a.runId)
                HandlerResult.Ok
            }
            is RemoteApplyResult.MeasurementUnchanged -> {
                targets[lease.commandId] = r.profileRevisionId
                // Review: an unchanged revision (e.g. the same plan re-sent after its link failed)
                // must pass the same readiness check; it is never verified from the revision ID alone.
                switchedProfiles[lease.commandId] = Switched(a.profile, a.runId)
                lastSwitch = LastSwitch(lease.planRevisionId, r.profileRevisionId, a.runId)
                HandlerResult.Ok
            }
            is RemoteApplyResult.Rejected -> HandlerResult.Failed(r.code)
            // S8-C (#66): a refused switch keeps the old settings only while the same run is still
            // recording; a stop, a new run or a write failure meanwhile is reported as what it is.
            is RemoteApplyResult.Failed -> HandlerResult.Failed(if (currentRunId() == a.runId) r.code else RECORDING_ENDED)
            is RemoteApplyResult.DisplayApplied -> HandlerResult.Failed("unexpected_result")
        }
    }

    override fun verify(lease: WireCommandLease): HandlerResult {
        val target = targets.remove(lease.commandId) ?: return HandlerResult.Failed("no_target_revision")
        if (switcher.activeRevision()?.profileRevisionId != target) return HandlerResult.Failed("profile_not_active")
        val switched = switchedProfiles.remove(lease.commandId)
        // S8-C (#66): the session keeps showing the last revision after a stop, so the revision alone
        // does not prove that the run the plan was applied to is still recording.
        if (switched != null && currentRunId() != switched.runId) return HandlerResult.Failed(RECORDING_ENDED)
        val readiness = switchReadiness
        if (switched != null && readiness != null) {
            readiness(switched.profile)?.let { return HandlerResult.Failed(recover(switched, target, it)) }
            // A stop / another change during the wait: never persist a plan that is not in effect.
            if (switcher.activeRevision()?.profileRevisionId != target) return HandlerResult.Failed("profile_not_active")
            if (currentRunId() != switched.runId) return HandlerResult.Failed(RECORDING_ENDED)
        }
        journal.setMeta(appliedKey(lease.planRevisionId), target)
        journal.appliedPlanRevisionId = lease.planRevisionId
        return HandlerResult.Ok
    }

    /**
     * S13: after a failed switch, goes back to the previous configuration at most once, and only when
     * the same run is recording, the owner still allows remote changes and the device side sees no
     * reason against it. The command stays failed; its reason tells how the device is measuring now.
     */
    private fun recover(s: Switched, failedRevision: String, failure: String): String {
        val r = recovery ?: return failure
        val run = s.runId ?: return failure
        val previous = s.previous
        val evidence = try { r.evidence() } catch (e: Exception) { JsonObject(emptyMap()) }
        val outcome = try {
            val skip = when {
                previous == null -> "no_previous_configuration"
                currentRunId() != run -> RECORDING_ENDED
                !enabled -> "permission_withdrawn"
                else -> environmentCheck() ?: r.refusal(failure)
            }
            when {
                skip != null -> "$RESTORE_SKIPPED:$skip"
                !switcher.restore(previous!!, run, r::bindings) -> "$RESTORE_FAILED:switch_refused"
                else -> r.awaitRestored(previous)?.let { "$RESTORE_FAILED:$it" } ?: RESTORED
            }
        } catch (e: Exception) {
            "$RESTORE_FAILED:${e.javaClass.simpleName}"
        }
        recordFallback(run, buildJsonObject {
            put("reason", failure)
            put("outcome", outcome)
            put("failed_profile_revision_id", failedRevision)
            put("previous_profile_revision_id", previous?.revision?.profileRevisionId)
            // Read again: the first values after going back are known only now.
            (evidence + runCatching { r.evidence() }.getOrDefault(JsonObject(emptyMap()))).forEach { (k, v) -> put(k, v) }
        })
        return "$failure;$outcome"
    }

    private fun isApplied(planRevisionId: String) = journal.meta(appliedKey(planRevisionId)) != null

    private fun appliedKey(planRevisionId: String) =
        "applied_plan:" + (currentRunId()?.let { "$it:" } ?: "") + planRevisionId

    /**
     * The applied plan that is actually in effect now: applied (in this run when run-scoped) and
     * its profile revision is the active one. null after a new run or a local profile change, so
     * the claim never reports a plan the device is not running.
     */
    fun currentAppliedPlan(): String? {
        val plan = journal.appliedPlanRevisionId ?: return null
        val target = journal.meta(appliedKey(plan)) ?: return null
        return plan.takeIf { switcher.activeRevision()?.profileRevisionId == target }
    }

    /**
     * S8-C (#66), display only: the plan whose configuration the current run is using although it was
     * not (or not yet) verified, e.g. while the new ECU link is checked or after that check failed.
     * Never reported to the Server as applied. null when verified, not recording or in another run.
     */
    fun currentUnverifiedPlan(): String? {
        val s = lastSwitch ?: return null
        if (s.runId == null || s.runId != currentRunId()) return null
        if (switcher.activeRevision()?.profileRevisionId != s.profileRevisionId) return null
        return s.planRevisionId.takeIf { currentAppliedPlan() == null }
    }

    companion object {
        /** S13: appended to the failure in `result_reason` (`<failure>;<outcome>[:<why>]`). */
        const val RESTORED = "previous_restored"
        const val RESTORE_SKIPPED = "restore_skipped"
        const val RESTORE_FAILED = "restore_failed"

        /** `result_reason`: the run the plan was accepted for stopped, was replaced or failed meanwhile. */
        private const val RECORDING_ENDED = "recording_ended_during_switch"
    }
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
