package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.vehicle.addon.LearningRanges
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* Learned values v1 (RomLogger-Server docs/interfaces/learning_values_v1.md 1.0, §4.3). */

@Serializable data class WireLearningRangesCheckRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
)

/** [status] `none` = nothing registered (the device deletes what it has); `available` = [ranges] is set. */
@Serializable data class WireLearningRangesCheckResponse(val status: String, val ranges: LearningRanges? = null)
