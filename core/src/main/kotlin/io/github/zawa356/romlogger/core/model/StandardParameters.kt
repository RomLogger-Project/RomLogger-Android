package io.github.zawa356.romlogger.core.model

/**
 * Parameter IDs shared by sources, presets and tests (T00 contract).
 *
 * ECU IDs below are used by the SYNTHETIC mock ECU and the built-in presets. They are
 * project-local names, not RomRaider definition IDs; mapping real logger-definition IDs
 * (e.g. RomRaider "P8") onto presets is follow-up work once definitions are accepted.
 * GNSS/IMU IDs are used for both MEASURED Android sensors and SYNTHETIC mocks and are the
 * Server wire IDs (no mapping layer). Records stored before S2 used older local IDs
 * (gnss.lat, imu.acc_x, ...); those records are LOCAL_ONLY and are never sent or renamed.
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

    // GNSS: Server #68 fixed catalog (product_v1/sensors.py @ acbdbf6). IDs and units must
    // match it exactly (core/sync/SensorWireContract enforces this in tests).
    val GNSS_LAT = ParameterDef("gnss.latitude", "Latitude (WGS84)", "deg", ChannelKind.GNSS)
    val GNSS_LON = ParameterDef("gnss.longitude", "Longitude (WGS84)", "deg", ChannelKind.GNSS)
    val GNSS_ALT = ParameterDef("gnss.altitude", "Altitude (WGS84 ellipsoid)", "m", ChannelKind.GNSS)
    val GNSS_SPEED = ParameterDef("gnss.speed", "GNSS Speed", "m/s", ChannelKind.GNSS)
    val GNSS_BEARING = ParameterDef("gnss.bearing", "Bearing", "deg", ChannelKind.GNSS)
    val GNSS_ACCURACY = ParameterDef("gnss.horizontal_accuracy", "Horizontal Accuracy", "m", ChannelKind.GNSS)
    val GNSS_VERTICAL_ACCURACY = ParameterDef("gnss.vertical_accuracy", "Vertical Accuracy", "m", ChannelKind.GNSS)
    val GNSS_SPEED_ACCURACY = ParameterDef("gnss.speed_accuracy", "Speed Accuracy", "m/s", ChannelKind.GNSS)
    val GNSS_BEARING_ACCURACY = ParameterDef("gnss.bearing_accuracy", "Bearing Accuracy", "deg", ChannelKind.GNSS)

    // IMU: Android device body frame (SensorEvent), raw. Acceleration includes gravity.
    val ACC_X = ParameterDef("imu.accel_x", "Acceleration X", "m/s^2", ChannelKind.IMU)
    val ACC_Y = ParameterDef("imu.accel_y", "Acceleration Y", "m/s^2", ChannelKind.IMU)
    val ACC_Z = ParameterDef("imu.accel_z", "Acceleration Z", "m/s^2", ChannelKind.IMU)
    val GYRO_X = ParameterDef("imu.gyro_x", "Angular Rate X", "rad/s", ChannelKind.IMU)
    val GYRO_Y = ParameterDef("imu.gyro_y", "Angular Rate Y", "rad/s", ChannelKind.IMU)
    val GYRO_Z = ParameterDef("imu.gyro_z", "Angular Rate Z", "rad/s", ChannelKind.IMU)

    val ECU_ALL = listOf(ENGINE_SPEED, BOOST, THROTTLE, COOLANT_TEMP, INTAKE_AIR_TEMP, VEHICLE_SPEED,
        IAM, KNOCK_CORRECTION, IGNITION_TIMING, AFR, MAF, BATTERY_VOLTAGE)
    val GNSS_ALL = listOf(GNSS_LAT, GNSS_LON, GNSS_ALT, GNSS_SPEED, GNSS_BEARING, GNSS_ACCURACY,
        GNSS_VERTICAL_ACCURACY, GNSS_SPEED_ACCURACY, GNSS_BEARING_ACCURACY)
    val IMU_ALL = listOf(ACC_X, ACC_Y, ACC_Z, GYRO_X, GYRO_Y, GYRO_Z)
    val ALL = ECU_ALL + GNSS_ALL + IMU_ALL
    private val byId = ALL.associateBy { it.parameterId }
    fun byId(id: String): ParameterDef? = byId[id]
}
