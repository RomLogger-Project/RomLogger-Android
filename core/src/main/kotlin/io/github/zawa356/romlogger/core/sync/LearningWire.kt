package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.vehicle.addon.AirFuelLearning
import io.github.zawa356.romlogger.core.vehicle.addon.KnockTable
import io.github.zawa356.romlogger.core.vehicle.addon.LearningInfo
import io.github.zawa356.romlogger.core.vehicle.addon.LearningMissing
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRanges
import io.github.zawa356.romlogger.core.vehicle.addon.LearningTrigger
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* Learned values v1 (RomLogger-Server docs/interfaces/learning_values_v1.md 1.0). */

@Serializable data class WireLearningRangesCheckRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
)

/** [status] `none` = nothing registered (the device deletes what it has); `available` = [ranges] is set. */
@Serializable data class WireLearningRangesCheckResponse(val status: String, val ranges: LearningRanges? = null)

/** One reading (§5.2). Keys without a value are sent as null. */
@Serializable data class WireLearningReading(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("addon_id") val addonId: String,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("source_kind") val sourceKind: String,
    val trigger: LearningTrigger,
    @SerialName("run_id") val runId: String?,
    @SerialName("ranges_revision") val rangesRevision: String?,
    val info: List<LearningInfo>,
    @SerialName("af_learning") val airFuel: AirFuelLearning?,
    @SerialName("flkc") val knock: KnockTable?,
    val missing: WireLearningMissing,
)

@Serializable data class WireLearningMissing(@SerialName("af_learning") val airFuel: LearningMissing?, @SerialName("flkc") val knock: LearningMissing?)
