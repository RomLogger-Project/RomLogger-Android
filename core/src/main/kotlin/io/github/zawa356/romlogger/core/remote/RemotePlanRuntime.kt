package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.MeasurementSession
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.spool.Spool

/**
 * Product wiring of `apply_measurement_plan` to the recording session (S5-A1). One object the
 * app builds once; it reuses the S2-D/S4-A3 pieces unchanged in meaning:
 * [MeasurementPlanTranslator] → [RemoteConfigApplier] → [SessionProfileSwitcher] (same run,
 * new segment, new immutable revision, every earlier sample kept).
 *
 * Enablement (all must hold for a lease to be accepted):
 * - [RemoteConfigFlags.applyMeasurementPlan] (isolated tests only) OR an owner-enabled
 *   [RemoteTestSession] (device UI, bound to one run, time limited, never from the Server);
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
        sessionEnabled = { testSession.isActive() },
        environmentCheck = ::environmentProblem,
    )

    /** Claim/reconcile may run for this feature (OR-ed by the app with the build constant). */
    fun remoteTrafficAllowed(): Boolean = flagEnabled || testSession.isActive()

    private fun environmentProblem(): String? = when {
        session.snapshot.value.loggerState != LoggerState.LOGGING -> "not_logging"
        measuredSourcesBound() && !testSession.isActive() -> "measured_sources_need_owner_session"
        else -> null
    }

    /**
     * Profile revisions that carry the observations of the configuration in effect: the
     * primary revision (ECU, events) and the derived GNSS/IMU revisions (wire v1 §4.5).
     * Used for the multi-revision apply report candidate (#145).
     */
    fun observedRevisionIds(): List<String> {
        val snap = session.snapshot.value
        if (snap.loggerState != LoggerState.LOGGING) return emptyList()
        val primary = snap.profileRevisionId ?: return emptyList()
        return listOf(primary) + ChannelKind.entries.mapNotNull { snap.sensorProfileRevisionIds[it] }
    }

    fun summary(): RemotePlanSummary {
        val applied = journal.appliedPlanRevisionId
        val target = applied?.let { journal.meta("applied_plan:$it") }
        val active = session.snapshot.value.let { it.loggerState == LoggerState.LOGGING && target != null && it.profileRevisionId == target }
        val last = journal.lastCommandId?.let { journal.get(it) }?.let {
            LastRemoteCommand(it.commandId, it.action, it.planRevisionId, it.state, it.resultReason, it.updatedAtMs)
        }
        return RemotePlanSummary(handler.enabled, applied, active, last)
    }
}
