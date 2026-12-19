package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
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
        /** Must never leave the device (LOCAL_ONLY, GNSS/IMU observation). Skipped, not quarantined. */
        data class NotSendable(val reason: String) : Mapping()
        /** Structurally impossible to send; quarantine locally (never delete). */
        data class Invalid(val reason: String) : Mapping()
    }

    /** True if wire v1 (b9f97cd) can carry this record at all. */
    fun isSendable(r: StoredRecord): Boolean =
        r.eligibility == SyncEligibility.SENDABLE &&
            (r.kind != RecordKind.OBSERVATION || r.channel == ChannelKind.ECU)

    fun toWire(r: StoredRecord): Mapping {
        if (r.eligibility != SyncEligibility.SENDABLE) return Mapping.NotSendable("local-only record")
        return when (r.kind) {
            RecordKind.OBSERVATION -> observation(r)
            RecordKind.EVENT, RecordKind.GAP -> event(r)
        }
    }

    private fun observation(r: StoredRecord): Mapping {
        // Server observations accept source_kind ecu|synthetic only; GNSS/IMU stay local.
        if (r.channel != ChannelKind.ECU) return Mapping.NotSendable("non-ECU observation is local-only")
        val segment = r.segmentId ?: return Mapping.Invalid("observation without segment")
        val profile = r.profileRevisionId ?: return Mapping.Invalid("observation without profile revision")
        if (r.values.isEmpty()) return Mapping.Invalid("observation without values")
        if (r.values.size > MAX_VALUES) return Mapping.Invalid("observation has more than $MAX_VALUES values")
        if (r.values.map { it.parameterId }.toSet().size != r.values.size) {
            return Mapping.Invalid("observation repeats a parameter")
        }
        if (r.sequence < 0) return Mapping.Invalid("negative sequence")
        val sourceKind = when (r.provenance) {
            Provenance.MEASURED -> "ecu"
            Provenance.SYNTHETIC -> "synthetic"
        }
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

    /** Only ECU-channel parameters are registered; null if the revision has none. */
    fun toProfileRequest(rev: ProfileRevision, deviceId: String, vehicleId: String): WireProfileRevisionRequest? {
        val params = rev.parameters.filter { it.channel == ChannelKind.ECU }
            .distinctBy { it.parameterId }
            .map { WireProfileParameter(it.parameterId, it.name, it.unit) }
        if (params.isEmpty()) return null
        return WireProfileRevisionRequest(
            deviceId = deviceId,
            vehicleId = vehicleId,
            profileRevisionId = rev.profileRevisionId,
            loggerDefinitionFingerprint = rev.fingerprint,
            parameters = params,
        )
    }

    const val MAX_VALUES = 200
}
