package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.MeasurementSession
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.spool.Spool
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Product wiring of `apply_measurement_plan` to the recording session (S5-A1). One object the
 * app builds once; it reuses the S2-D/S4-A3 pieces unchanged in meaning:
 * [MeasurementPlanTranslator] → [RemoteConfigApplier] → [SessionProfileSwitcher] (same run,
 * new segment, new immutable revision, every earlier sample kept).
 *
 * Enablement (all must hold for a lease to be accepted):
 * - [RemoteConfigFlags.applyMeasurementPlan] (isolated tests only) OR an owner-enabled
 *   [RemoteTestSession] (device UI, bound to one run, time limited, never from the Server) OR the
 *   owner's stored permission ([ownerPermission], product builds: device setting, every run);
 * - the processor's own claim/reconcile switch;
 * - the logger is recording (a plan never starts logging);
 * - measured (non-synthetic) sources are only switched inside an owner session
 *   ([measuredSourcesBound]); flag-only test mode is synthetic only.
 * Every local check of the handler and processor (expiry, scope, plan revision, allowlist,
 * units, K-Line parameter limit, user stop, AI suspension) still applies.
 */
class RemotePlanRuntime(
    flags: RemoteConfigFlags,
    val testSession: RemoteTestSession,
    private val journal: CommandJournal,
    private val session: MeasurementSession,
    spool: Spool,
    translator: MeasurementPlanTranslator,
    revisions: ProfileRevisionFactory,
    definitionFingerprint: () -> String,
    bindings: (MeasurementProfile, ProfileRevision) -> List<SourceBinding>,
    scope: () -> Pair<String?, String?>,
    /** True when the session records from a measuring source (vehicle, phone sensors). */
    private val measuredSourcesBound: () -> Boolean,
    /** Server wire extensions in use (M3 enables GNSS/IMU-only plans via the multi-revision report). */
    features: RemoteContractFeatures = RemoteContractFeatures.LEGACY,
    /**
     * S6 review P1-4: GNSS/IMU-only plans (M3 #145). Default = the contract feature. The daily
     * vehicle build passes false: such a plan would stop the ECU link and could not switch back
     * to an ECU plan within the run, so it is refused before applying
     * (`plan_rejected:sensor_only_plan_unsupported`).
     */
    sensorOnlyPlansAllowed: Boolean = features.multiObservedRevisions,
    /** S6 review P1-1: optional readiness of the new sources before `verified` (see [ApplyMeasurementPlanHandler]). */
    switchReadiness: ((MeasurementProfile) -> String?)? = null,
    /**
     * S10 addendum: the owner's stored device setting "remote measurement changes allowed" (product
     * builds only; default never). Read on every check, so OFF refuses the next change at once. It
     * only opens the door while a run is recording: it never starts, restarts or resumes anything.
     */
    private val ownerPermission: () -> Boolean = { false },
    /** S13: going back once after a failed switch (see [SwitchRecovery]); null = never. */
    recovery: SwitchRecovery? = null,
    /** See [ApplyMeasurementPlanHandler]. */
    onVerified: (MeasurementProfile) -> Unit = { },
) {
    private val flagEnabled = flags.applyMeasurementPlan

    val switcher = SessionProfileSwitcher(session, spool, bindings)
    val applier = RemoteConfigApplier(revisions, definitionFingerprint, switcher)

    val handler = ApplyMeasurementPlanHandler(
        flags = flags,
        journal = journal,
        translator = translator,
        applier = applier,
        switcher = switcher,
        scope = scope,
        sessionEnabled = ::ownerAllows,
        environmentCheck = ::environmentProblem,
        currentRunId = { session.snapshot.value.let { if (it.loggerState == LoggerState.LOGGING) it.runId else null } },
        sensorOnlyPlansAllowed = sensorOnlyPlansAllowed,
        switchReadiness = switchReadiness,
        recovery = recovery,
        recordFallback = ::recordFallback,
        onVerified = onVerified,
    )

    /** The fallback event, plus a gap record for the time without ECU values (open end when it did not come back). */
    private fun recordFallback(runId: String, data: JsonObject) {
        session.recordEvent(runId, RecordKind.EVENT, EventTypes.PROFILE_FALLBACK, data)
        session.recordEvent(runId, RecordKind.GAP, EventTypes.ECU_GAP, buildJsonObject {
            put("cause", "remote_switch_failed")
            put("last_value_at_ms", data["last_value_at_ms"] ?: JsonNull)
            put("resumed_at_ms", data["resumed_at_ms"] ?: JsonNull)
        })
    }

    /** The owner allows remote changes for the run recording now (test session or stored permission). */
    fun ownerAllows(): Boolean = testSession.isActive() || permissionActive()

    /** The stored permission is ON and a run is recording. */
    fun permissionActive(): Boolean = session.snapshot.value.loggerState == LoggerState.LOGGING && ownerPermission()

    /** Claim/reconcile may run for this feature (OR-ed by the app with the build constant). */
    fun remoteTrafficAllowed(): Boolean = flagEnabled || ownerAllows()

    private fun environmentProblem(): String? = when {
        session.snapshot.value.loggerState != LoggerState.LOGGING -> "not_logging"
        measuredSourcesBound() && !ownerAllows() -> "measured_sources_need_owner_session"
        else -> null
    }

    /**
     * Registered profile revisions that carry the observations of the configuration in effect
     * (#145 report): the primary revision only when it has ECU parameters (otherwise it is not
     * registered as an ECU profile — WireMapper.toProfileRequest — and carries events only), plus
     * the derived GNSS/IMU revisions (wire v1 §4.5). One per sensor_kind; primary first.
     */
    fun observedRevisionIds(): List<String> {
        val snap = session.snapshot.value
        if (snap.loggerState != LoggerState.LOGGING) return emptyList()
        val primary = snap.profileRevisionId ?: return emptyList()
        val primaryHasEcu = switcher.activeRevision()?.takeIf { it.profileRevisionId == primary }
            ?.parameters?.any { it.channel == ChannelKind.ECU } == true
        return listOfNotNull(primary.takeIf { primaryHasEcu }) +
            listOf(ChannelKind.GNSS, ChannelKind.IMU).mapNotNull { snap.sensorProfileRevisionIds[it] }
    }

    fun summary(): RemotePlanSummary {
        val active = handler.currentAppliedPlan()
        val applied = active ?: journal.appliedPlanRevisionId
        val last = journal.lastCommandId?.let { journal.get(it) }?.let {
            LastRemoteCommand(it.commandId, it.action, it.planRevisionId, it.state, it.resultReason, it.updatedAtMs)
        }
        val unverified = handler.currentUnverifiedPlan()
        // Display only: a later run that started with the items of the plan.
        val continued = active == null && unverified == null && applied != null &&
            session.snapshot.value.loggerState == LoggerState.LOGGING &&
            switcher.activeRevision()?.profileId == RemoteItems.profileId(applied)
        return RemotePlanSummary(handler.enabled, applied, active != null || continued, last, unverified)
    }
}
