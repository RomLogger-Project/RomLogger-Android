package io.github.zawa356.romlogger.core.config.profile

sealed class ProfileSaveResult {
    data class Saved(val profile: MeasurementProfile) : ProfileSaveResult()
    data class Rejected(val result: ValidationResult) : ProfileSaveResult()
}

/** Measurement profile store: read-only built-ins plus validated user profiles. */
interface ProfileRepository {
    fun list(): List<MeasurementProfile>
    fun get(profileId: String): MeasurementProfile?
    fun isBuiltIn(profileId: String): Boolean
    /** Saves a user profile. Built-in IDs, invalid content and non-increasing versions are rejected. */
    fun save(profile: MeasurementProfile): ProfileSaveResult
    /** Deletes a user profile; built-ins cannot be deleted. */
    fun delete(profileId: String): Boolean
}

class InMemoryProfileRepository(
    private val validator: MeasurementProfileValidator = MeasurementProfileValidator(),
    builtIns: List<MeasurementProfile> = BuiltInProfiles.ALL,
) : ProfileRepository {
    private val builtIn: Map<String, MeasurementProfile> = builtIns.associateBy { it.profileId }
    private val user = LinkedHashMap<String, MeasurementProfile>()
    private val lock = Any()

    override fun list(): List<MeasurementProfile> = synchronized(lock) { builtIn.values.toList() + user.values.toList() }

    override fun get(profileId: String): MeasurementProfile? = synchronized(lock) { builtIn[profileId] ?: user[profileId] }

    override fun isBuiltIn(profileId: String): Boolean = profileId in builtIn

    override fun save(profile: MeasurementProfile): ProfileSaveResult = synchronized(lock) {
        val issues = validator.validate(profile).issues.toMutableList()
        if (profile.profileId in builtIn) {
            issues += ValidationIssue(BUILT_IN_READ_ONLY, "profile_id", "built-in profile ${profile.profileId} is read-only")
        }
        val existing = user[profile.profileId]
        if (existing != null && existing != profile && profile.version <= existing.version) {
            issues += ValidationIssue(VERSION_NOT_INCREASED, "version", "changed profile must increase version above ${existing.version}")
        }
        if (issues.isNotEmpty()) return ProfileSaveResult.Rejected(ValidationResult(issues))
        user[profile.profileId] = profile
        ProfileSaveResult.Saved(profile)
    }

    override fun delete(profileId: String): Boolean = synchronized(lock) {
        if (profileId in builtIn) false else user.remove(profileId) != null
    }

    companion object {
        const val BUILT_IN_READ_ONLY = "BUILT_IN_READ_ONLY"
        const val VERSION_NOT_INCREASED = "VERSION_NOT_INCREASED"
    }
}
