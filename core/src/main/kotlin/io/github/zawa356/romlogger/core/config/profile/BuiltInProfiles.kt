package io.github.zawa356.romlogger.core.config.profile

/**
 * Built-in measurement profiles (versioned). IDs match the display preset names
 * (standard/engine/driving/logger) but the two concepts stay independent.
 * ECU IDs come from StandardParameters (mock/preset vocabulary).
 */
object BuiltInProfiles {
    const val STANDARD = "standard"
    const val ENGINE = "engine"
    const val DRIVING = "driving"
    const val LOGGER = "logger"

    private val JSON_SOURCES = listOf(
        """{"schema_version":1,"profile_id":"standard","version":1,"name":"Standard",
           "ecu_parameters":["ecu.engine_speed","ecu.vehicle_speed","ecu.throttle","ecu.boost",
             "ecu.coolant_temp","ecu.intake_air_temp","ecu.battery_voltage"],
           "ecu_target_hz":5.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"engine","version":1,"name":"Engine",
           "ecu_parameters":["ecu.engine_speed","ecu.boost","ecu.throttle","ecu.maf","ecu.afr",
             "ecu.ignition_timing","ecu.knock_correction","ecu.iam","ecu.coolant_temp","ecu.intake_air_temp"],
           "ecu_target_hz":8.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":false,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"driving","version":1,"name":"Driving",
           "ecu_parameters":["ecu.vehicle_speed","ecu.engine_speed","ecu.throttle","ecu.boost"],
           "ecu_target_hz":5.0,"gnss_enabled":true,"gnss_hz":5.0,"imu_enabled":true,"imu_hz":50.0}""",
        """{"schema_version":1,"profile_id":"logger","version":1,"name":"Logger",
           "ecu_parameters":["ecu.engine_speed","ecu.boost","ecu.throttle","ecu.coolant_temp",
             "ecu.intake_air_temp","ecu.vehicle_speed","ecu.iam","ecu.knock_correction",
             "ecu.ignition_timing","ecu.afr","ecu.maf","ecu.battery_voltage"],
           "ecu_target_hz":2.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
    )

    val ALL: List<MeasurementProfile> by lazy { JSON_SOURCES.map { MeasurementProfileJson.decode(it) } }
    val IDS: Set<String> get() = ALL.map { it.profileId }.toSet()

    fun byId(id: String): MeasurementProfile? = ALL.firstOrNull { it.profileId == id }
}
