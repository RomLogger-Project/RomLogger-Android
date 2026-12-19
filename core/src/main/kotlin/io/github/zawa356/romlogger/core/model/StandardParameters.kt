package io.github.zawa356.romlogger.core.model

/**
 * Parameter IDs shared by sources, presets and tests (T00 contract).
 *
 * ECU IDs below are used by the SYNTHETIC mock ECU and the built-in presets. They are
 * project-local names, not RomRaider definition IDs; mapping real logger-definition IDs
 * (e.g. RomRaider "P8") onto presets is follow-up work once definitions are accepted.
 * GNSS/IMU IDs are used for both MEASURED Android sensors and SYNTHETIC mocks.
 */
object StandardParameters {
    // ECU (mock / preset vocabulary)
    val ENGINE_SPEED = ParameterDef("ecu.engine_speed", "Engine Speed", "rpm", ChannelKind.ECU)
    val BOOST = ParameterDef("ecu.boost", "Manifold Relative Pressure", "kPa", ChannelKind.ECU)
    val THROTTLE = ParameterDef("ecu.throttle", "Throttle Opening Angle", "%", ChannelKind.ECU)
    val COOLANT_TEMP = ParameterDef("ecu.coolant_temp", "Coolant Temperature", "C", ChannelKind.ECU)
    val INTAKE_AIR_TEMP = ParameterDef("ecu.intake_air_temp", "Intake Air Temperature", "C", ChannelKind.ECU)
    val VEHICLE_SPEED = ParameterDef("ecu.vehicle_speed", "Vehicle Speed", "km/h", ChannelKind.ECU)
    val IAM = ParameterDef("ecu.iam", "IAM", "multiplier", ChannelKind.ECU)
    val KNOCK_CORRECTION = ParameterDef("ecu.knock_correction", "Knock Correction", "deg", ChannelKind.ECU)
    val IGNITION_TIMING = ParameterDef("ecu.ignition_timing", "Ignition Timing", "deg", ChannelKind.ECU)
    val AFR = ParameterDef("ecu.afr", "A/F Sensor #1", "AFR", ChannelKind.ECU)
    val MAF = ParameterDef("ecu.maf", "Mass Airflow", "g/s", ChannelKind.ECU)
    val BATTERY_VOLTAGE = ParameterDef("ecu.battery_voltage", "Battery Voltage", "V", ChannelKind.ECU)

    // GNSS (Android Location units)
    val GNSS_LAT = ParameterDef("gnss.lat", "Latitude", "deg", ChannelKind.GNSS)
    val GNSS_LON = ParameterDef("gnss.lon", "Longitude", "deg", ChannelKind.GNSS)
    val GNSS_ALT = ParameterDef("gnss.alt", "Altitude (WGS84)", "m", ChannelKind.GNSS)
    val GNSS_SPEED = ParameterDef("gnss.speed", "GNSS Speed", "m/s", ChannelKind.GNSS)
    val GNSS_BEARING = ParameterDef("gnss.bearing", "Bearing", "deg", ChannelKind.GNSS)
    val GNSS_ACCURACY = ParameterDef("gnss.accuracy", "Horizontal Accuracy", "m", ChannelKind.GNSS)

    // IMU (Android device coordinate system, SensorManager units)
    val ACC_X = ParameterDef("imu.acc_x", "Acceleration X", "m/s2", ChannelKind.IMU)
    val ACC_Y = ParameterDef("imu.acc_y", "Acceleration Y", "m/s2", ChannelKind.IMU)
    val ACC_Z = ParameterDef("imu.acc_z", "Acceleration Z", "m/s2", ChannelKind.IMU)
    val GYRO_X = ParameterDef("imu.gyro_x", "Angular Rate X", "rad/s", ChannelKind.IMU)
    val GYRO_Y = ParameterDef("imu.gyro_y", "Angular Rate Y", "rad/s", ChannelKind.IMU)
    val GYRO_Z = ParameterDef("imu.gyro_z", "Angular Rate Z", "rad/s", ChannelKind.IMU)

    val ECU_ALL = listOf(ENGINE_SPEED, BOOST, THROTTLE, COOLANT_TEMP, INTAKE_AIR_TEMP, VEHICLE_SPEED,
        IAM, KNOCK_CORRECTION, IGNITION_TIMING, AFR, MAF, BATTERY_VOLTAGE)
    val GNSS_ALL = listOf(GNSS_LAT, GNSS_LON, GNSS_ALT, GNSS_SPEED, GNSS_BEARING, GNSS_ACCURACY)
    val IMU_ALL = listOf(ACC_X, ACC_Y, ACC_Z, GYRO_X, GYRO_Y, GYRO_Z)
    val ALL = ECU_ALL + GNSS_ALL + IMU_ALL
    private val byId = ALL.associateBy { it.parameterId }
    fun byId(id: String): ParameterDef? = byId[id]
}
