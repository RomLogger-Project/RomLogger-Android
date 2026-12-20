package io.github.zawa356.romlogger.core.config.profile

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Builds immutable [ProfileRevision]s.
 *
 * `ProfileRevision.fingerprint` = [contentHash]: SHA-256 (lowercase hex) of a canonical JSON
 * over the profile content, the resolved parameter definitions and the logger definition
 * fingerprint. Callers keep the current revision while [contentHash] is unchanged and ask
 * for a new revision (new ID, new segment) only when it changes; [createOrReuse] does that.
 *
 * Note: Server wire v1 `logger_definition_fingerprint` should carry the definition
 * fingerprint, which callers pass in here; the revision fingerprint is a local identity.
 */
class ProfileRevisionFactory(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val catalog: ParameterCatalog = StandardParameterCatalog,
    private val validator: MeasurementProfileValidator = MeasurementProfileValidator(catalog),
) {
    /** Resolved parameters: ECU parameters in profile order, then enabled GNSS, then IMU. */
    fun resolveParameters(profile: MeasurementProfile): List<ParameterDef> {
        val ecu = profile.ecuParameters.map { id -> catalog.find(id) ?: throw IllegalArgumentException("unknown parameter $id") }
        val gnss = if (profile.gnssEnabled) StandardParameters.GNSS_ALL else emptyList()
        val imu = if (profile.imuEnabled) StandardParameters.IMU_ALL else emptyList()
        return ecu + gnss + imu
    }

    fun contentHash(profile: MeasurementProfile, definitionFingerprint: String): String =
        LoggerDefinitionParser.sha256Hex(canonicalJson(profile, definitionFingerprint).toByteArray(Charsets.UTF_8))

    /** Validates and creates a new revision with a fresh ID. */
    fun create(profile: MeasurementProfile, definitionFingerprint: String): ProfileRevision {
        val result = validator.validate(profile)
        if (!result.isValid) throw InvalidProfileException(result)
        require(definitionFingerprint.isNotBlank() && definitionFingerprint.length <= 256) { "invalid definition fingerprint" }
        return ProfileRevision(
            profileRevisionId = ids.newId(),
            profileId = profile.profileId,
            profileVersion = profile.version,
            fingerprint = contentHash(profile, definitionFingerprint),
            parameters = resolveParameters(profile),
            createdAtMs = clock.nowMs(),
        )
    }

    /** Returns [current] when its content is identical, otherwise a new revision. */
    fun createOrReuse(profile: MeasurementProfile, definitionFingerprint: String, current: ProfileRevision?): ProfileRevision {
        if (current != null && current.profileId == profile.profileId &&
            current.fingerprint == contentHash(profile, definitionFingerprint)) {
            val result = validator.validate(profile)
            if (!result.isValid) throw InvalidProfileException(result)
            return current
        }
        return create(profile, definitionFingerprint)
    }

    /** Keys are emitted in a fixed (alphabetical) order; this string is the hash input. */
    internal fun canonicalJson(profile: MeasurementProfile, definitionFingerprint: String): String {
        val params = profile.ecuParameters.map { id ->
            val d = catalog.find(id)
            JsonObject(linkedMapOf(
                "channel" to JsonPrimitive(d?.channel?.name ?: "UNKNOWN"),
                "id" to JsonPrimitive(id),
                "name" to JsonPrimitive(d?.name ?: ""),
                "unit" to JsonPrimitive(d?.unit ?: ""),
            ))
        }
        val obj = JsonObject(linkedMapOf(
            "definition_fingerprint" to JsonPrimitive(definitionFingerprint),
            "ecu_parameters" to JsonArray(params),
            "ecu_target_hz" to JsonPrimitive(profile.ecuTargetHz),
            "gnss_enabled" to JsonPrimitive(profile.gnssEnabled),
            "gnss_hz" to JsonPrimitive(if (profile.gnssEnabled) profile.gnssHz else 0.0),
            "imu_enabled" to JsonPrimitive(profile.imuEnabled),
            "imu_hz" to JsonPrimitive(if (profile.imuEnabled) profile.imuHz else 0.0),
            "name" to JsonPrimitive(profile.name),
            "profile_id" to JsonPrimitive(profile.profileId),
            "schema_version" to JsonPrimitive(profile.schemaVersion),
            "version" to JsonPrimitive(profile.version),
        ))
        return obj.toString()
    }
}
