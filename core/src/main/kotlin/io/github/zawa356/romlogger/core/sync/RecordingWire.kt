package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Recording start v1 (RomRaiderServer docs/interfaces/recording_start_v1.md §2, draft 369b2fe).
 * Separate from commands/claim and from the display delivery.
 */

@Serializable data class WireRecordingClaimRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
)

@Serializable data class WireRecordingClaimResponse(
    val status: String,
    val recording: WireRecordingOffer? = null,
)

@Serializable data class WireRecordingOffer(
    @SerialName("recording_request_id") val recordingRequestId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    val action: String,
    @SerialName("issued_at") val issuedAt: String,
    @SerialName("expires_at") val expiresAt: String,
    /** By the Server's clock when it answered; the device never compares wall clocks. */
    @SerialName("age_seconds") val ageSeconds: Double,
    @SerialName("valid_for_seconds") val validForSeconds: Double,
)

@Serializable data class WireRecordingReportRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("recording_request_id") val recordingRequestId: String,
    @SerialName("report_id") val reportId: String,
    val state: String,
    @SerialName("result_reason") val resultReason: String?,
    @SerialName("run_id") val runId: String?,
    @SerialName("reported_at") val reportedAt: String,
)
