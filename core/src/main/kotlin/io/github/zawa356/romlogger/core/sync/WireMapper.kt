package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Local record -> wire v1 mapping. Pure; no I/O. */
object WireMapper {

    sealed class Mapping {
        data class Mapped(val record: WireRecord) : Mapping()
        /** Must never leave the device (LOCAL_ONLY, e.g. pre-S2 GNSS/IMU). Skipped, not quarantined. */
        data class NotSendable(val reason: String) : Mapping()
        /** Structurally impossible to send; quarantine locally (never delete). */
        data class Invalid(val reason: String) : Mapping()
    }

    /** True if wire v1 (+ §4.5 GNSS/IMU, Server acbdbf6) can carry this record at all. */
    fun isSendable(r: StoredRecord): Boolean =
        r.eligibility == SyncEligibility.SENDABLE &&
            (r.kind != RecordKind.OBSERVATION || SensorWireContract.sourceKind(r.channel, r.provenance) != null)

    fun toWire(r: StoredRecord): Mapping {
        if (r.eligibility != SyncEligibility.SENDABLE) return Mapping.NotSendable("local-only record")
        return when (r.kind) {
            RecordKind.OBSERVATION -> observation(r)
            RecordKind.EVENT, RecordKind.GAP -> event(r)
        }
    }

    private fun observation(r: StoredRecord): Mapping {
        // ECU -> ecu, GNSS/IMU -> device_sensor, any SYNTHETIC -> synthetic (§4.5). GNSS/IMU are
        // only SENDABLE when recorded into a gnss/imu profile revision (SessionManager, S2-B).
        val sourceKind = SensorWireContract.sourceKind(r.channel, r.provenance)
            ?: return Mapping.Invalid("observation on channel ${r.channel} cannot be sent")
        val segment = r.segmentId ?: return Mapping.Invalid("observation without segment")
        val profile = r.profileRevisionId ?: return Mapping.Invalid("observation without profile revision")
        if (r.values.isEmpty()) return Mapping.Invalid("observation without values")
        if (r.values.size > MAX_VALUES) return Mapping.Invalid("observation has more than $MAX_VALUES values")
        if (r.values.map { it.parameterId }.toSet().size != r.values.size) {
            return Mapping.Invalid("observation repeats a parameter")
        }
        if (r.sequence < 0) return Mapping.Invalid("negative sequence")
        SensorWireContract.valueProblem(r.channel, r.values)?.let { return Mapping.Invalid("sensor values: $it") }
        return Mapping.Mapped(
            WireRecord(
                kind = "observation",
                recordId = r.recordId,
                segmentId = segment,
                capturedAt = rfc3339(r.capturedAtMs),
                sourceKind = sourceKind,
                sequence = r.sequence,
                profileRevisionId = profile,
                values = r.values.map { WireValue(it.parameterId, it.value) },
            ),
        )
    }

    private fun event(r: StoredRecord): Mapping {
        val type = r.eventType
        if (type.isNullOrEmpty()) return Mapping.Invalid("event without event_type")
        val data: JsonObject = if (r.dataJson.isNullOrBlank()) {
            JsonObject(emptyMap())
        } else {
            try {
                Json.parseToJsonElement(r.dataJson) as? JsonObject
                    ?: return Mapping.Invalid("event data is not a JSON object")
            } catch (e: Exception) {
                return Mapping.Invalid("event data is not valid JSON")
            }
        }
        // Event/gap: no sequence/profile/values keys (server extra="forbid").
        return Mapping.Mapped(
            WireRecord(
                kind = if (r.kind == RecordKind.GAP) "gap" else "event",
                recordId = r.recordId,
                segmentId = r.segmentId,
                capturedAt = rfc3339(r.capturedAtMs),
                sourceKind = "agent",
                eventType = type,
                data = data,
            ),
        )
    }

    /**
     * Profile revision registration.
     * - Every parameter GNSS (or every parameter IMU): a §4.5 sensor revision with
     *   `sensor_kind` gnss/imu. Definitions come from StandardParameters, which tests pin to
     *   [SensorWireContract.CATALOG]; a Server refusal (422) is surfaced by SyncEngine.
     * - Otherwise (ECU revisions, and pre-S2 mixed revisions): only the ECU parameters, no
     *   `sensor_kind` (= ecu, byte-identical to S1 requests); null if there is none.
     */
    fun toProfileRequest(rev: ProfileRevision, deviceId: String, vehicleId: String): WireProfileRevisionRequest? {
        val channels = rev.parameters.map { it.channel }.toSet()
        val sensorChannel = channels.singleOrNull()?.takeIf { SensorWireContract.isDeviceSensor(it) }
        val defs = if (sensorChannel != null) rev.parameters else rev.parameters.filter { it.channel == ChannelKind.ECU }
        val params = defs.distinctBy { it.parameterId }.map { WireProfileParameter(it.parameterId, it.name, it.unit) }
        if (params.isEmpty()) return null
        return WireProfileRevisionRequest(
            deviceId = deviceId,
            vehicleId = vehicleId,
            profileRevisionId = rev.profileRevisionId,
            loggerDefinitionFingerprint = rev.fingerprint,
            parameters = params,
            sensorKind = sensorChannel?.let { SensorWireContract.sensorKind(it) },
        )
    }

    const val MAX_VALUES = 200
}
