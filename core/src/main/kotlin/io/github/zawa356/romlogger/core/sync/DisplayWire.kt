package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * Display delivery v1 (RomRaiderServer sprint/s12-server-display d9ba450,
 * docs/interfaces/display_delivery_v1.md §2). Separate from commands/claim and reconcile.
 */

@Serializable data class WireDisplayClaimRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
)

@Serializable data class WireDisplayClaimResponse(
    val status: String,
    val display: WireDisplayOffer? = null,
)

@Serializable data class WireDisplayOffer(
    @SerialName("display_request_id") val displayRequestId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    val source: String,
    /** null = display only; otherwise shown only while this measurement plan is in effect. */
    @SerialName("after_plan_revision_id") val afterPlanRevisionId: String? = null,
    @SerialName("issued_at") val issuedAt: String,
    @SerialName("expires_at") val expiresAt: String,
    /** Compared for the same request ID only; never recomputed here. */
    @SerialName("content_hash") val contentHash: String,
    /** Raw; decoded strictly by DisplayPresetValidator. */
    val preset: JsonObject,
)

@Serializable data class WireDisplayReportRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("display_request_id") val displayRequestId: String,
    @SerialName("report_id") val reportId: String,
    val state: String,
    @SerialName("result_reason") val resultReason: String?,
    @SerialName("displayed_preset_id") val displayedPresetId: String?,
    @SerialName("displayed_preset_version") val displayedPresetVersion: Int?,
    @SerialName("reported_at") val reportedAt: String,
)
