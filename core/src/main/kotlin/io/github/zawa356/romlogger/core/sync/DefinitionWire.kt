package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Logger definition delivery v1 (RomRaiderServer 83e7d92,
 * docs/interfaces/logger_definition_delivery_v1.md §2).
 * Independent of commands, reconcile and display delivery; needs no remote-change permission.
 */

@Serializable data class WireDefinitionCheckRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
)

/** [status] `none` = nothing registered (the device keeps what it has); `available` = [definition] is set. */
@Serializable data class WireDefinitionCheckResponse(
    val status: String,
    val definition: WireDefinitionOffer? = null,
)

@Serializable data class WireDefinitionOffer(
    /** Lowercase hex over the original bytes: version identity and integrity check. */
    val sha256: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("file_label") val fileLabel: String,
)
