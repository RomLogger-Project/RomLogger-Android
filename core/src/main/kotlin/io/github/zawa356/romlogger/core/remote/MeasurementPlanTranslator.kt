package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator
import io.github.zawa356.romlogger.core.config.profile.ProfileLimits
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.isUuid

/**
 * Turns an approved Server measurement plan (wire v1.2 lease payload) into a local [MeasurementProfile] and checks it
 * can actually be applied here, before anything changes.
 *
 * ECU parameters are checked against [catalog] (required, so the caller decides which
 * vocabulary applies): pass the catalog of the user-provided logger definition XML
 * (`LoggerDefinition.catalog(protocolId)`) when one is loaded, so a plan can only select
 * parameters that definition knows; `StandardParameterCatalog` only for mock mode. GNSS/IMU parameters use the
 * Android vocabulary ([StandardParameters]); Server-to-Android sensor ID mapping is owned
 * by S2-B and not assumed here.
 *
 * The local profile model has one ECU rate (one K-Line polling cycle) and enables GNSS/IMU
 * as groups, so: ECU rates must agree; requesting any GNSS (IMU) parameter enables the
 * whole GNSS (IMU) group at the requested rate. A plan never switches them off: they cost no K-Line time,
 * so what [defaults] (the device's own profile) records of them goes on when the plan does not name them.
 *
 * The resulting profile is always validated with [MeasurementProfileValidator], which keeps
 * the K-Line bandwidth guard (max 20 ECU parameters) in force regardless of Server limits.
 */
class MeasurementPlanTranslator(
    private val catalog: ParameterCatalog,
    private val limits: ProfileLimits = ProfileLimits(),
    private val defaults: () -> MeasurementProfile? = { null },
) {
    private val validator = MeasurementProfileValidator(catalog, limits)

    sealed class Result {
        data class Ok(val profile: MeasurementProfile) : Result()
        data class Rejected(val code: String, val detail: String) : Result()
    }

    fun translate(plan: MeasurementPlan): Result {
        fun reject(code: String, detail: String) = Result.Rejected(code, detail)

        if (plan.schema !in SUPPORTED_SCHEMAS) return reject(UNSUPPORTED_SCHEMA, plan.schema.take(64))
        if (!isUuid(plan.planRevisionId)) return reject(MALFORMED_PLAN, "plan_revision_id")
        if (plan.contentHash.isBlank() || plan.contentHash.length > 128) return reject(MALFORMED_PLAN, "content_hash")
        if (plan.parameters.isEmpty()) return reject(EMPTY_PLAN, "no parameters")

        val ecu = ArrayList<String>()
        val ecuRates = HashSet<Double>()
        val gnssRates = HashSet<Double>()
        val imuRates = HashSet<Double>()
        var gnss = false
        var imu = false
        val seen = HashSet<String>()
        for (p in plan.parameters) {
            if (!seen.add(p.parameterId)) return reject(DUPLICATE_PARAMETER, p.parameterId.take(64))
            val rate = p.rateHz
            if (rate != null && (!rate.isFinite() || rate <= 0.0)) return reject(INVALID_RATE, p.parameterId.take(64))
            when (p.sensorKind) {
                "ecu" -> {
                    val def = catalog.find(p.parameterId)
                        ?: return reject(UNKNOWN_PARAMETER, p.parameterId.take(64))
                    if (def.channel != ChannelKind.ECU) return reject(SENSOR_KIND_MISMATCH, p.parameterId.take(64))
                    if (p.unit != null && p.unit != def.unit) return reject(UNIT_MISMATCH, "${p.parameterId.take(64)}:${p.unit.take(16)}")
                    ecu += p.parameterId
                    rate?.let { ecuRates += it }
                }
                "gnss" -> {
                    val def = StandardParameters.GNSS_ALL.firstOrNull { it.parameterId == p.parameterId }
                        ?: return reject(UNKNOWN_PARAMETER, p.parameterId.take(64))
                    if (p.unit != null && p.unit != def.unit) return reject(UNIT_MISMATCH, p.parameterId.take(64))
                    gnss = true
                    rate?.let { gnssRates += it }
                }
                "imu" -> {
                    val def = StandardParameters.IMU_ALL.firstOrNull { it.parameterId == p.parameterId }
                        ?: return reject(UNKNOWN_PARAMETER, p.parameterId.take(64))
                    if (p.unit != null && p.unit != def.unit) return reject(UNIT_MISMATCH, p.parameterId.take(64))
                    imu = true
                    rate?.let { imuRates += it }
                }
                else -> return reject(UNSUPPORTED_SENSOR_KIND, p.sensorKind.take(16))
            }
        }
        if (ecuRates.size > 1) return reject(MIXED_RATES, "ecu")
        if (gnssRates.size > 1) return reject(MIXED_RATES, "gnss")
        if (imuRates.size > 1) return reject(MIXED_RATES, "imu")

        val d = defaults()
        val profile = MeasurementProfile(
            profileId = RemoteItems.profileId(plan.planRevisionId),
            version = 1,
            name = "Remote plan ${plan.planRevisionId.take(8)}",
            ecuParameters = ecu,
            ecuTargetHz = ecuRates.singleOrNull() ?: AcquisitionRequest.FASTEST,
            gnssEnabled = gnss || d?.gnssEnabled == true,
            gnssHz = gnssRates.singleOrNull() ?: d?.gnssHz ?: DEFAULT_GNSS_HZ,
            imuEnabled = imu || d?.imuEnabled == true,
            imuHz = imuRates.singleOrNull() ?: d?.imuHz ?: DEFAULT_IMU_HZ,
        )
        val v = validator.validate(profile)
        if (!v.isValid) return reject(PROFILE_INVALID_PREFIX + v.issues.first().code, v.codes().joinToString(","))
        return Result.Ok(profile)
    }

    companion object {
        /** RomRaiderServer main b2c46fc `product_v1/measurement/service.py` PAYLOAD_SCHEMA. */
        val SUPPORTED_SCHEMAS = setOf("romlogger.measurement_plan.v1")

        const val DEFAULT_GNSS_HZ = 1.0
        const val DEFAULT_IMU_HZ = 20.0

        const val UNSUPPORTED_SCHEMA = "unsupported_plan_schema"
        const val MALFORMED_PLAN = "malformed_plan"
        const val EMPTY_PLAN = "empty_plan"
        const val DUPLICATE_PARAMETER = "duplicate_parameter"
        const val INVALID_RATE = "invalid_rate"
        const val UNKNOWN_PARAMETER = "unknown_parameter"
        const val SENSOR_KIND_MISMATCH = "sensor_kind_mismatch"
        const val UNIT_MISMATCH = "unit_mismatch"
        const val UNSUPPORTED_SENSOR_KIND = "unsupported_sensor_kind"
        const val MIXED_RATES = "mixed_rates"
        const val PROFILE_INVALID_PREFIX = "profile_invalid:"
    }
}
