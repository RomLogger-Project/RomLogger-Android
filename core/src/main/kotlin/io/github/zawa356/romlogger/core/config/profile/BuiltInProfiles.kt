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

    /**
     * S6-B product (daily logger) presets. Kept OUT of [ALL]/[IDS] so the standard/fieldTest
     * builds, the Server and remote plans see exactly the 4 profiles above (unchanged). The daily
     * build lists them explicitly. Except the first check they have no fixed rate (0 = as fast as the K-Line allows).
     * GNSS recording is on like the existing presets; GNSS UPLOAD is a separate privacy gate
     * (daily default OFF), not a profile flag.
     */
    /** First real-vehicle step (same conditions as the #63 stop test: 2 standard items, 2 Hz). */
    const val VEHICLE_FIRST = "vehicle_first"
    const val VEHICLE_BASIC = "vehicle_basic"
    const val VEHICLE_BOOST = "vehicle_boost"
    const val VEHICLE_ENGINE_STATE = "vehicle_engine_state"
    const val VEHICLE_FUEL = "vehicle_fuel"
    /** Default of the product: what display preset "monitor" shows, plus the items needed to read it (rpm, throttle, speed, coolant). */
    const val VEHICLE_MONITOR = "vehicle_monitor"

    private val PRODUCT_JSON_SOURCES = listOf(
        """{"schema_version":1,"profile_id":"vehicle_first","version":1,"name":"Vehicle First Check",
           "ecu_parameters":["ecu.engine_speed","ecu.coolant_temp"],
           "ecu_target_hz":2.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"vehicle_basic","version":2,"name":"Vehicle Basic",
           "ecu_parameters":["ecu.engine_speed","ecu.vehicle_speed","ecu.throttle","ecu.coolant_temp"],
           "ecu_target_hz":0.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"vehicle_boost","version":2,"name":"Vehicle Boost",
           "ecu_parameters":["ecu.engine_speed","ecu.vehicle_speed","ecu.throttle","ecu.boost",
             "ecu.maf","ecu.ignition_timing"],
           "ecu_target_hz":0.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"vehicle_engine_state","version":2,"name":"Vehicle Engine State",
           "ecu_parameters":["ecu.engine_speed","ecu.iam","ecu.knock_correction","ecu.ignition_timing",
             "ecu.coolant_temp","ecu.intake_air_temp","ecu.battery_voltage"],
           "ecu_target_hz":0.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"vehicle_fuel","version":2,"name":"Vehicle Fuel",
           "ecu_parameters":["ecu.engine_speed","ecu.throttle","ecu.boost","ecu.maf","ecu.afr",
             "ecu.coolant_temp"],
           "ecu_target_hz":0.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
        """{"schema_version":1,"profile_id":"vehicle_monitor","version":1,"name":"Vehicle Monitor",
           "ecu_parameters":["ecu.boost","ecu.afr","ecu.knock_correction","ecu.iam","ecu.ignition_timing",
             "ecu.intake_air_temp","ecu.engine_speed","ecu.throttle","ecu.vehicle_speed","ecu.coolant_temp"],
           "ecu_target_hz":0.0,"gnss_enabled":true,"gnss_hz":1.0,"imu_enabled":true,"imu_hz":20.0}""",
    )

    val PRODUCT: List<MeasurementProfile> by lazy { PRODUCT_JSON_SOURCES.map { MeasurementProfileJson.decode(it) } }
    val PRODUCT_IDS: Set<String> get() = PRODUCT.map { it.profileId }.toSet()

    /** Built-in lookup: the 4 [ALL] profiles, then (S6) the [PRODUCT] presets (no ID overlap). */
    fun byId(id: String): MeasurementProfile? = ALL.firstOrNull { it.profileId == id } ?: PRODUCT.firstOrNull { it.profileId == id }
}
