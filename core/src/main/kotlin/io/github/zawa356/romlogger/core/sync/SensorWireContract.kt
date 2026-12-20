package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance

/**
 * Server wire v1 §4.5 GNSS/IMU contract (#68), pinned to RomRaiderServer main
 * acbdbf6508192b2be9ebb7d6b51e5c602c3a49f2 (`product_v1/sensors.py`, `product_v1/store.py`,
 * `docs/interfaces/server_agent_wire_v1.md` §4.5).
 *
 * - A profile revision carries one `sensor_kind` (ecu/gnss/imu). Omitted means ecu, which
 *   is what older Agents and older Servers know; Android therefore omits it for ECU.
 * - gnss/imu revisions may only use [CATALOG] IDs with exactly that unit.
 * - Observation `source_kind`: ecu revision -> ecu|synthetic, gnss/imu -> device_sensor|synthetic.
 * - Values outside the range are rejected (422 VALUE_OUT_OF_RANGE, whole batch); latitude and
 *   longitude come together or not at all (422 INCOMPLETE_POSITION). Missing values are omitted.
 *
 * Android checks the same rules before sending, so an impossible record is quarantined
 * locally (kept, never deleted) instead of making the Server reject a whole batch.
 */
object SensorWireContract {

    data class Spec(val unit: String, val min: Double, val max: Double, val maxInclusive: Boolean = true) {
        fun accepts(x: Double): Boolean =
            x.isFinite() && x >= min && (if (maxInclusive) x <= max else x < max)
    }

    private val INF = Double.POSITIVE_INFINITY

    val CATALOG: Map<ChannelKind, Map<String, Spec>> = mapOf(
        ChannelKind.GNSS to linkedMapOf(
            "gnss.latitude" to Spec("deg", -90.0, 90.0),
            "gnss.longitude" to Spec("deg", -180.0, 180.0),
            "gnss.altitude" to Spec("m", -INF, INF),
            "gnss.speed" to Spec("m/s", 0.0, INF),
            "gnss.bearing" to Spec("deg", 0.0, 360.0, maxInclusive = false),
            "gnss.horizontal_accuracy" to Spec("m", 0.0, INF),
            "gnss.vertical_accuracy" to Spec("m", 0.0, INF),
            "gnss.speed_accuracy" to Spec("m/s", 0.0, INF),
            "gnss.bearing_accuracy" to Spec("deg", 0.0, 360.0),
        ),
        ChannelKind.IMU to linkedMapOf(
            "imu.accel_x" to Spec("m/s^2", -INF, INF),
            "imu.accel_y" to Spec("m/s^2", -INF, INF),
            "imu.accel_z" to Spec("m/s^2", -INF, INF),
            "imu.gyro_x" to Spec("rad/s", -INF, INF),
            "imu.gyro_y" to Spec("rad/s", -INF, INF),
            "imu.gyro_z" to Spec("rad/s", -INF, INF),
        ),
    )

    /** ID prefixes an ecu revision must not use (422 RESERVED_PARAMETER_ID). */
    val RESERVED_PREFIXES = listOf("gnss.", "imu.")

    /** Wire `sensor_kind` for a device sensor channel; null for ECU (field omitted). */
    fun sensorKind(channel: ChannelKind): String? = when (channel) {
        ChannelKind.GNSS -> "gnss"
        ChannelKind.IMU -> "imu"
        ChannelKind.ECU, ChannelKind.AGENT -> null
    }

    fun isDeviceSensor(channel: ChannelKind): Boolean = channel == ChannelKind.GNSS || channel == ChannelKind.IMU

    /** Observation `source_kind`; null if the channel cannot carry observations. */
    fun sourceKind(channel: ChannelKind, provenance: Provenance): String? = when {
        provenance == Provenance.SYNTHETIC && channel != ChannelKind.AGENT -> "synthetic"
        channel == ChannelKind.ECU -> "ecu"
        isDeviceSensor(channel) -> "device_sensor"
        else -> null
    }

    /** Reason the values cannot be sent for this channel, or null. Never contains a value. */
    fun valueProblem(channel: ChannelKind, values: List<ParamValue>): String? {
        val catalog = CATALOG[channel] ?: return null
        for (v in values) {
            val spec = catalog[v.parameterId] ?: return "UNKNOWN_SENSOR_PARAMETER ${v.parameterId}"
            if (!spec.accepts(v.value)) return "VALUE_OUT_OF_RANGE ${v.parameterId}"
        }
        if (channel == ChannelKind.GNSS) {
            val ids = values.map { it.parameterId }.toSet()
            if (("gnss.latitude" in ids) != ("gnss.longitude" in ids)) return "INCOMPLETE_POSITION"
        }
        return null
    }

    /** Reason a parameter definition cannot be registered for this channel, or null. */
    fun definitionProblem(channel: ChannelKind, parameterId: String, unit: String): String? {
        val catalog = CATALOG[channel]
        if (catalog == null) {
            return if (RESERVED_PREFIXES.any { parameterId.startsWith(it) }) "RESERVED_PARAMETER_ID $parameterId" else null
        }
        val spec = catalog[parameterId] ?: return "UNKNOWN_SENSOR_PARAMETER $parameterId"
        return if (spec.unit != unit) "SENSOR_UNIT_MISMATCH $parameterId" else null
    }
}
