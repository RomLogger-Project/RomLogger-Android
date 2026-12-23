package io.github.zawa356.romlogger.core.config.profile

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Measurement profile: WHAT is acquired and HOW OFTEN. Independent of display presets
 * (config/display, T05). A change of content produces a new immutable ProfileRevision
 * (see [ProfileRevisionFactory]) and therefore a new segment.
 */
@Serializable
data class MeasurementProfile(
    @SerialName("schema_version") val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    @SerialName("profile_id") val profileId: String,
    val version: Int,
    val name: String,
    /** ECU parameter IDs in acquisition order (catalog vocabulary, see validator). */
    @SerialName("ecu_parameters") val ecuParameters: List<String>,
    /** 0 = no fixed rate: as fast as the K-Line allows ([AcquisitionRequest.FASTEST]). */
    @SerialName("ecu_target_hz") val ecuTargetHz: Double,
    @SerialName("gnss_enabled") val gnssEnabled: Boolean,
    @SerialName("gnss_hz") val gnssHz: Double,
    @SerialName("imu_enabled") val imuEnabled: Boolean,
    @SerialName("imu_hz") val imuHz: Double,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/** JSON helpers. Unknown keys are rejected so typos are not silently ignored. */
object MeasurementProfileJson {
    const val MAX_JSON_CHARS = 64 * 1024

    val json: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        prettyPrint = false
        allowSpecialFloatingPointValues = false
    }

    fun encode(profile: MeasurementProfile): String = json.encodeToString(MeasurementProfile.serializer(), profile)

    /** Decodes one profile; throws [IllegalArgumentException] on malformed or oversized input. */
    fun decode(text: String): MeasurementProfile {
        require(text.length <= MAX_JSON_CHARS) { "profile JSON larger than $MAX_JSON_CHARS chars" }
        return try {
            json.decodeFromString(MeasurementProfile.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("malformed profile JSON: ${e.message}", e)
        }
    }
}
