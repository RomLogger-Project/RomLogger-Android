package io.github.zawa356.romlogger.core.config

import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile

/**
 * The items a remote plan asked for, kept as the choice for the next recordings: turning the engine off
 * ends the run, and the display chosen with the items stays. The owner's own items are not touched;
 * choosing another profile in the settings ends it.
 */
object RemoteItems {
    private const val ID_PREFIX = "remote."

    /** Profile ID of a plan ([profile IDs are lower case][io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator]). */
    fun profileId(planRevisionId: String) = ID_PREFIX + planRevisionId.lowercase()
    fun isRemote(profileId: String) = profileId.startsWith(ID_PREFIX)

    fun remember(s: AppSettings, profile: MeasurementProfile) =
        s.copy(remoteProfile = profile, activeMeasurementProfileId = profile.profileId)

    /** Null when another profile is chosen, or when the definition in use no longer has one of the items. */
    fun profile(s: AppSettings, known: (String) -> Boolean): MeasurementProfile? =
        s.remoteProfile?.takeIf { it.profileId == s.activeMeasurementProfileId && it.ecuParameters.all(known) }
}
