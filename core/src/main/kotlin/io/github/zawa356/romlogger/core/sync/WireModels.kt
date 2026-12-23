package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Server–Agent wire v1 DTOs, pinned to RomRaiderServer main
 * b9f97cd86119f7ddfea97e390b7f7342d09799a5 (docs/interfaces/agent_api_v1.openapi.json,
 * product_v1/api.py), plus the §4.5 GNSS/IMU extension of main acbdbf6 (`sensor_kind`,
 * `source_kind=device_sensor`; see [SensorWireContract]). Server models use
 * extra="forbid": do not add fields here.
 */
const val PROTOCOL_VERSION = 1
const val API_PREFIX = "/api/agent/v1"

@Serializable data class WireProfileParameter(
    @SerialName("parameter_id") val parameterId: String,
    val name: String,
    val unit: String,
)

@Serializable data class WireProfileRevisionRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("profile_revision_id") val profileRevisionId: String,
    @SerialName("logger_definition_fingerprint") val loggerDefinitionFingerprint: String,
    val parameters: List<WireProfileParameter>,
    /**
     * §4.5 (#68, Server acbdbf6): "gnss" / "imu" for device sensor revisions. Null for ECU,
     * and then omitted from the JSON (batch config) so pre-#68 Servers accept ECU unchanged.
     */
    @SerialName("sensor_kind") val sensorKind: String? = null,
)

@Serializable data class WireProfileRevisionResponse(
    val status: String,
    @SerialName("profile_revision_id") val profileRevisionId: String,
)

@Serializable data class WireValue(
    @SerialName("parameter_id") val parameterId: String,
    val value: Double,
)

/** One record; field presence depends on [kind] (observation/event/gap). */
@Serializable data class WireRecord(
    val kind: String,
    @SerialName("record_id") val recordId: String,
    @SerialName("segment_id") val segmentId: String? = null,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("source_kind") val sourceKind: String,
    val sequence: Long? = null,
    @SerialName("profile_revision_id") val profileRevisionId: String? = null,
    val values: List<WireValue>? = null,
    @SerialName("event_type") val eventType: String? = null,
    val data: JsonObject? = null,
)

@Serializable data class WireBatchRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("batch_id") val batchId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("run_id") val runId: String,
    val records: List<WireRecord>,
)

@Serializable data class WireBatchResponse(
    val status: String,
    @SerialName("batch_id") val batchId: String,
    @SerialName("record_count") val recordCount: Int,
    @SerialName("inserted_count") val insertedCount: Int,
    @SerialName("duplicate_count") val duplicateCount: Int,
)

@Serializable data class WireErrorDetail(
    val code: String,
    val message: String,
    val retryable: Boolean,
    val details: JsonObject? = null,
)

@Serializable data class WireErrorResponse(
    @SerialName("request_id") val requestId: String? = null,
    val error: WireErrorDetail,
)

@Serializable data class WireAcquisitionStatus(
    @SerialName("last_observed_at") val lastObservedAt: String?,
    @SerialName("recent_hz") val recentHz: Double?,
    @SerialName("drop_count") val dropCount: Long,
)

@Serializable data class WireSpoolStatus(
    @SerialName("unacked_records") val unackedRecords: Long,
    @SerialName("pending_bytes") val pendingBytes: Long,
)

@Serializable data class WireStatusRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("reported_at") val reportedAt: String,
    @SerialName("agent_version") val agentVersion: String,
    @SerialName("logger_state") val loggerState: String,
    val acquisition: WireAcquisitionStatus,
    val spool: WireSpoolStatus,
    @SerialName("run_id") val runId: String? = null,
    @SerialName("segment_id") val segmentId: String? = null,
    @SerialName("profile_revision_id") val profileRevisionId: String? = null,
    @SerialName("ecu_state") val ecuState: String? = null,
    @SerialName("link_error_count") val linkErrorCount: Long? = null,
    /** Recording start v1 §4; the key is left out when null (older Servers refuse unknown keys). */
    @SerialName("logger_state_reason") val loggerStateReason: String? = null,
)

@Serializable data class WireClaimRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("current_plan_revision_id") val currentPlanRevisionId: String?,
    @SerialName("client_state_revision") val clientStateRevision: String,
    /**
     * Wire v1.3 (RomRaiderServer M3 #146, PR #147): the plan this device actually applied and is
     * running, separate from [currentPlanRevisionId] (approved scope). Absent key (legacy) and
     * explicit null (no plan applied) MEAN DIFFERENT THINGS to the Server, so the key is written
     * only when [includeAppliedPlan] is true — then always, null included — by
     * [OkHttpAgentApi.encodeClaim]. Pre-v1.3 Servers reject the key (extra=forbid).
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("applied_plan_revision_id") val appliedPlanRevisionId: String? = null,
    /** Not on the wire: whether to send `applied_plan_revision_id` (including an explicit null). */
    @kotlinx.serialization.Transient val includeAppliedPlan: Boolean = false,
)

@Serializable data class WireCommandLease(
    @SerialName("command_id") val commandId: String,
    val action: String,
    @SerialName("task_id") val taskId: String,
    @SerialName("plan_revision_id") val planRevisionId: String,
    @SerialName("approval_scope_id") val approvalScopeId: String,
    @SerialName("issued_at") val issuedAt: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("expected_profile_revision_id") val expectedProfileRevisionId: String? = null,
    @SerialName("lease_until") val leaseUntil: String? = null,
    /**
     * wire v1.2 (RomRaiderServer main b2c46fc, measurement_plan_v1.md §4): optional, present only
     * on `apply_measurement_plan` leases. Kept as raw JSON; [io.github.zawa356.romlogger.core.remote.MeasurementPlanJson]
     * decodes it strictly (unknown keys rejected) only when the apply handler is enabled.
     */
    @SerialName("measurement_plan") val measurementPlan: JsonObject? = null,
)

@Serializable data class WireClaimResponse(
    val status: String,
    val command: WireCommandLease? = null,
)

@Serializable data class WireReportRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("command_id") val commandId: String,
    @SerialName("report_id") val reportId: String,
    val state: String,
    @SerialName("observed_profile_revision_id") val observedProfileRevisionId: String?,
    @SerialName("result_reason") val resultReason: String?,
    @SerialName("reported_at") val reportedAt: String,
    /**
     * S5 candidate for RomRaiderServer #145: every profile revision carrying the applied plan's
     * observations (primary ECU + derived GNSS/IMU). Omitted unless set; sent only when the
     * Server contract is declared.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("observed_profile_revision_ids") val observedProfileRevisionIds: List<String>? = null,
)

@Serializable data class WireReconcileRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("reported_at") val reportedAt: String,
    @SerialName("client_state_revision") val clientStateRevision: String,
    @SerialName("current_run_id") val currentRunId: String?,
    @SerialName("observed_profile_revision_id") val observedProfileRevisionId: String?,
    @SerialName("last_command_id") val lastCommandId: String?,
    @SerialName("local_execution_records") val localExecutionRecords: List<JsonObject> = emptyList(),
)

@Serializable data class WireReconcileResponse(
    val status: String,
    @SerialName("server_expected_plan_revision_id") val serverExpectedPlanRevisionId: String? = null,
    val reason: String? = null,
    /**
     * S5 candidate for RomRaiderServer #144: commands an administrator closed on the Server
     * (e.g. an `unknown` apply resolved as failed/cancelled). Ignored unless the contract is
     * declared; never causes a re-execution.
     */
    @SerialName("resolved_commands") val resolvedCommands: List<WireResolvedCommand> = emptyList(),
)

@Serializable data class WireResolvedCommand(
    @SerialName("command_id") val commandId: String,
    val state: String,
    val reason: String? = null,
)

@Serializable data class WireStatusResult(val status: String)

/** IF-004 (RomRaiderServer main 035fa7a, `CapabilitySnapshot`): what the device can measure. */
@Serializable data class WireCapabilitySnapshotRequest(
    @SerialName("protocol_version") val protocolVersion: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_id") val vehicleId: String,
    @SerialName("logger_version") val loggerVersion: String,
    @SerialName("definition_fingerprint") val definitionFingerprint: String,
    @SerialName("ecu_identity") val ecuIdentity: String? = null,
    @SerialName("observed_at") val observedAt: String,
    val parameters: List<WireCapabilityParameter>,
)

@Serializable data class WireCapabilityParameter(
    @SerialName("parameter_id") val parameterId: String,
    val name: String,
    val unit: String,
    val availability: String,
    val evidence: String? = null,
)
