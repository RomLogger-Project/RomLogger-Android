package io.github.zawa356.romlogger.core.config.profile

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind

/** One reason a profile or setting was rejected. [code] is stable; [message] is for logs/UI. */
data class ValidationIssue(val code: String, val field: String, val message: String)

data class ValidationResult(val issues: List<ValidationIssue>) {
    val isValid: Boolean get() = issues.isEmpty()
    fun codes(): List<String> = issues.map { it.code }

    companion object { val OK = ValidationResult(emptyList()) }
}

/** Thrown by components that refuse an invalid profile. */
class InvalidProfileException(val result: ValidationResult) :
    IllegalArgumentException("invalid profile: " + result.issues.joinToString { "${it.code}(${it.field})" })

/**
 * Bounds. [maxEcuParameters] is what one reader accepts; more items only make each cycle longer
 * (see KLineCapacity for the resulting rate). The Server accepts fewer per remote plan.
 */
data class ProfileLimits(
    val maxEcuParameters: Int = 64,
    val ecuHz: ClosedFloatingPointRange<Double> = 0.1..20.0,
    val gnssHz: ClosedFloatingPointRange<Double> = 0.2..10.0,
    val imuHz: ClosedFloatingPointRange<Double> = 1.0..100.0,
    val maxNameLength: Int = 64,
    val maxVersion: Int = 1_000_000,
)

class MeasurementProfileValidator(
    private val catalog: ParameterCatalog = StandardParameterCatalog,
    private val limits: ProfileLimits = ProfileLimits(),
) {
    fun validate(p: MeasurementProfile): ValidationResult {
        val out = ArrayList<ValidationIssue>()
        fun add(code: String, field: String, msg: String) { out += ValidationIssue(code, field, msg) }

        if (p.schemaVersion != MeasurementProfile.CURRENT_SCHEMA_VERSION) {
            add(UNSUPPORTED_SCHEMA, "schema_version", "unsupported schema version ${p.schemaVersion}")
        }
        if (!PROFILE_ID_RE.matches(p.profileId)) add(INVALID_ID, "profile_id", "profile id must match ${PROFILE_ID_RE.pattern}")
        if (p.version !in 1..limits.maxVersion) add(INVALID_VERSION, "version", "version must be 1..${limits.maxVersion}")
        if (p.name.isBlank() || p.name.length > limits.maxNameLength || p.name.any { it.isISOControl() }) {
            add(INVALID_NAME, "name", "name must be 1..${limits.maxNameLength} printable chars")
        }

        if (p.ecuParameters.size > limits.maxEcuParameters) {
            add(TOO_MANY_ECU_PARAMETERS, "ecu_parameters",
                "${p.ecuParameters.size} ECU parameters exceed the K-Line limit ${limits.maxEcuParameters}")
        }
        val seen = HashSet<String>()
        for (id in p.ecuParameters) {
            if (!seen.add(id)) { add(DUPLICATE_PARAMETER, "ecu_parameters", "duplicate parameter $id"); continue }
            val def = catalog.find(id)
            when {
                def == null -> add(UNKNOWN_PARAMETER, "ecu_parameters", "unknown parameter $id")
                def.channel != ChannelKind.ECU -> add(NOT_ECU_PARAMETER, "ecu_parameters", "$id is not an ECU parameter")
            }
        }

        if (p.ecuTargetHz != AcquisitionRequest.FASTEST) checkHz(p.ecuTargetHz, limits.ecuHz, "ecu_target_hz", out, required = p.ecuParameters.isNotEmpty())
        checkHz(p.gnssHz, limits.gnssHz, "gnss_hz", out, required = p.gnssEnabled)
        checkHz(p.imuHz, limits.imuHz, "imu_hz", out, required = p.imuEnabled)

        if (p.ecuParameters.isEmpty() && !p.gnssEnabled && !p.imuEnabled) {
            add(EMPTY_PROFILE, "ecu_parameters", "profile acquires nothing")
        }
        return ValidationResult(out)
    }

    private fun checkHz(v: Double, range: ClosedFloatingPointRange<Double>, field: String,
                        out: MutableList<ValidationIssue>, required: Boolean) {
        // Rates of disabled channels must still be finite so the JSON stays meaningful.
        if (!v.isFinite() || (required && v !in range) || (!required && v <= 0.0)) {
            out += ValidationIssue(RATE_OUT_OF_RANGE, field, "$field must be within ${range.start}..${range.endInclusive} Hz")
        }
    }

    companion object {
        val PROFILE_ID_RE = Regex("^[a-z0-9][a-z0-9_.-]{0,63}$")

        const val UNSUPPORTED_SCHEMA = "UNSUPPORTED_SCHEMA"
        const val INVALID_ID = "INVALID_ID"
        const val INVALID_VERSION = "INVALID_VERSION"
        const val INVALID_NAME = "INVALID_NAME"
        const val TOO_MANY_ECU_PARAMETERS = "TOO_MANY_ECU_PARAMETERS"
        const val DUPLICATE_PARAMETER = "DUPLICATE_PARAMETER"
        const val UNKNOWN_PARAMETER = "UNKNOWN_PARAMETER"
        const val NOT_ECU_PARAMETER = "NOT_ECU_PARAMETER"
        const val RATE_OUT_OF_RANGE = "RATE_OUT_OF_RANGE"
        const val EMPTY_PROFILE = "EMPTY_PROFILE"
    }
}
