package io.github.zawa356.romlogger.core.sync

/**
 * HTTP client boundary for wire v1 (T03 implements `OkHttpAgentApi`).
 * Every call carries `Authorization: Bearer <device token>`. TLS verification is never
 * disabled; plain http is only accepted for loopback hosts (tests / local mock).
 */
interface AgentApi {
    fun putProfileRevision(req: WireProfileRevisionRequest): ApiResult<WireProfileRevisionResponse>
    fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse>
    /** The Server limits a batch by this size (JSON before gzip) and not by 128 records; null until it says so. */
    val announcedBatchBytes: Int? get() = null
    fun postStatus(req: WireStatusRequest): ApiResult<WireStatusResult>
    fun claim(req: WireClaimRequest): ApiResult<WireClaimResponse>
    fun report(req: WireReportRequest): ApiResult<WireStatusResult>
    fun reconcile(req: WireReconcileRequest): ApiResult<WireReconcileResponse>
    /** IF-004: immutable per [snapshotId]; repeating the same content is accepted. */
    fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest): ApiResult<WireStatusResult>

    // Display delivery v1 (S12): independent of the command calls above.
    fun claimDisplay(req: WireDisplayClaimRequest): ApiResult<WireDisplayClaimResponse> =
        ApiResult.NotConfigured("display_delivery_not_supported")
    fun reportDisplay(req: WireDisplayReportRequest): ApiResult<WireStatusResult> =
        ApiResult.NotConfigured("display_delivery_not_supported")

    // Recording start v1: independent of the command and display calls.
    fun claimRecording(req: WireRecordingClaimRequest): ApiResult<WireRecordingClaimResponse> =
        ApiResult.NotConfigured("recording_start_not_supported")
    fun reportRecording(req: WireRecordingReportRequest): ApiResult<WireStatusResult> =
        ApiResult.NotConfigured("recording_start_not_supported")

    // Logger definition delivery v1: the definition XML the owner registered on the Server.
    fun checkDefinition(req: WireDefinitionCheckRequest): ApiResult<WireDefinitionCheckResponse> =
        ApiResult.NotConfigured("definition_delivery_not_supported")
    /** Raw bytes of version [sha256]; more than [sizeBytes] or [aborted] ends the transfer as a NetworkError. */
    fun downloadDefinition(sha256: String, sizeBytes: Long, aborted: () -> Boolean): ApiResult<ByteArray> =
        ApiResult.NotConfigured("definition_delivery_not_supported")

    // Learned values v1: the ranges the owner registered on the Server, and what was read.
    fun checkLearningRanges(req: WireLearningRangesCheckRequest): ApiResult<WireLearningRangesCheckResponse> =
        ApiResult.NotConfigured("learning_values_not_supported")
    fun putLearningReading(readingId: String, req: WireLearningReading): ApiResult<WireStatusResult> =
        ApiResult.NotConfigured("learning_values_not_supported")
}

sealed class ApiResult<out T> {
    data class Ok<T>(val httpStatus: Int, val body: T) : ApiResult<T>()
    /** Non-2xx with optional parsed error body and Retry-After seconds. */
    data class HttpError(val httpStatus: Int, val error: WireErrorResponse?, val retryAfterSec: Long?) : ApiResult<Nothing>()
    /** Connection failure / timeout / unparseable 2xx: outcome unknown, treat as not ACKed. */
    data class NetworkError(val message: String) : ApiResult<Nothing>()
    /** Not configured (no URL/token/IDs) or URL rejected (non-https, non-loopback). */
    data class NotConfigured(val reason: String) : ApiResult<Nothing>()
}
