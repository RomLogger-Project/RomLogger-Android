package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.MeasurementSession
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.spool.Spool

/**
 * [MeasurementProfileSwitcher] backed by a running [MeasurementSession] (S4-A3).
 *
 * A switch keeps the run and starts a new segment with the new immutable revision
 * ([MeasurementSession.switchProfile]); everything already recorded stays in the spool with
 * its old segment/revision and is sent (or kept unacknowledged) as before. A switch is only
 * possible while logging: a plan never starts logging the user did not start.
 *
 * [bindings] maps the profile to acquisition sources (mock sources in tests; the app supplies
 * its own). It must not open any vehicle connection the session did not already have.
 */
class SessionProfileSwitcher(
    private val session: MeasurementSession,
    private val spool: Spool,
    private val bindings: (MeasurementProfile, ProfileRevision) -> List<SourceBinding>,
) : MeasurementProfileSwitcher {
    override fun activeRevision(): ProfileRevision? =
        session.snapshot.value.profileRevisionId?.let { spool.profileRevision(it) }

    override fun switchTo(profile: MeasurementProfile, revision: ProfileRevision): Boolean = switchTo(profile, revision, null)

    override fun switchTo(profile: MeasurementProfile, revision: ProfileRevision, expectedRunId: String?): Boolean {
        if (session.snapshot.value.loggerState != LoggerState.LOGGING) return false
        // A binding that cannot be built (e.g. the field vehicle session cannot read the requested
        // parameters) refuses the switch; the current profile keeps recording unchanged.
        val sources = try { bindings(profile, revision) } catch (e: RuntimeException) { return false }
        return switchNow(revision, sources, expectedRunId)
    }

    override fun activeConfiguration(): ActiveConfiguration? {
        val rev = activeRevision() ?: return null
        val req = session.activeRequests()
        val ecu = req[ChannelKind.ECU] ?: return null
        val gnss = req[ChannelKind.GNSS]
        val imu = req[ChannelKind.IMU]
        return ActiveConfiguration(MeasurementProfile(
            profileId = rev.profileId, version = rev.profileVersion, name = rev.profileId,
            ecuParameters = ecu.parameterIds, ecuTargetHz = ecu.targetHz,
            gnssEnabled = gnss != null, gnssHz = gnss?.targetHz ?: 1.0,
            imuEnabled = imu != null, imuHz = imu?.targetHz ?: 1.0), rev)
    }

    override fun restore(previous: ActiveConfiguration, expectedRunId: String,
                         bindings: (ActiveConfiguration) -> List<SourceBinding>): Boolean {
        if (session.snapshot.value.loggerState != LoggerState.LOGGING) return false
        val sources = try { bindings(previous) } catch (e: RuntimeException) { return false }
        return switchNow(previous.revision, sources, expectedRunId)
    }

    private fun switchNow(revision: ProfileRevision, sources: List<SourceBinding>, expectedRunId: String?): Boolean {
        session.switchProfile(revision, sources, expectedRunId)
        val snap = session.snapshot.value
        return snap.loggerState == LoggerState.LOGGING && snap.profileRevisionId == revision.profileRevisionId
    }
}
