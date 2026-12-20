package io.github.zawa356.romlogger.core.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Feature flags for Server-driven configuration changes (S2-D).
 *
 * Both are OFF in production: RomRaiderServer main (acbdbf6) delivers only
 * `suspend_ai_changes`, wire v1 carries no plan payload, and there is no display preset
 * contract at all. With a flag OFF the corresponding handler is disabled, so the
 * processor rejects the action as `unsupported_action` before any other step.
 *
 * Resume conditions are listed in docs/progress/S2-D.md.
 */
data class RemoteConfigFlags(
    /** `apply_measurement_plan` handled by [ApplyMeasurementPlanHandler]. */
    val applyMeasurementPlan: Boolean = false,
    /** [RemoteDisplayPresetReceiver] accepts presets (no wire action exists yet). */
    val applyDisplayPreset: Boolean = false,
) {
    companion object {
        val PRODUCTION = RemoteConfigFlags()
    }
}

/**
 * DRAFT payload shape, NOT a production contract.
 *
 * Mirrors the optional `measurement_plan` object of an `apply_measurement_plan` lease in
 * the unmerged RomRaiderServer PR #84 (head 861884d, docs/interfaces/measurement_plan_v1.md
 * §4). Server main has no such field. Production code must not decode leases with this
 * until the contract is merged into Server main and [WireCommandLease] carries it.
 *
 * Unknown keys are rejected: a field this Agent does not understand could change the
 * meaning of the plan, so the plan is refused rather than partially applied.
 */
@Serializable
data class DraftMeasurementPlan(
    val schema: String,
    @SerialName("plan_revision_id") val planRevisionId: String,
    @SerialName("content_hash") val contentHash: String,
    val purpose: String = "",
    @SerialName("capability_snapshot_id") val capabilitySnapshotId: String? = null,
    val parameters: List<DraftPlanParameter>,
)

@Serializable
data class DraftPlanParameter(
    @SerialName("parameter_id") val parameterId: String,
    val name: String? = null,
    val unit: String? = null,
    @SerialName("sensor_kind") val sensorKind: String,
    /** null = device default for that sensor. */
    @SerialName("rate_hz") val rateHz: Double? = null,
)

object DraftMeasurementPlanJson {
    const val MAX_JSON_CHARS = 64 * 1024
    const val MAX_PARAMETERS = 200

    private val json = Json {
        ignoreUnknownKeys = false
        allowSpecialFloatingPointValues = false
    }

    /** Throws [IllegalArgumentException] on malformed, oversized or unknown-key input. */
    fun decode(text: String): DraftMeasurementPlan {
        require(text.length <= MAX_JSON_CHARS) { "plan JSON larger than $MAX_JSON_CHARS chars" }
        val plan = try {
            json.decodeFromString(DraftMeasurementPlan.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("malformed plan JSON: ${e.message?.take(200)}", e)
        }
        require(plan.parameters.size <= MAX_PARAMETERS) { "more than $MAX_PARAMETERS parameters" }
        return plan
    }

    fun encode(plan: DraftMeasurementPlan): String = json.encodeToString(DraftMeasurementPlan.serializer(), plan)
}

/** Outcome of a local remote-configuration step. [code] is stable (used in reports). */
sealed class RemoteApplyResult {
    /** A new profile revision is active (new segment). */
    data class MeasurementSwitched(val profileRevisionId: String) : RemoteApplyResult()
    /** Content identical to the active revision: nothing changed, no new segment. */
    data class MeasurementUnchanged(val profileRevisionId: String) : RemoteApplyResult()
    /** Display preset replaced; measurement profile untouched. */
    data class DisplayApplied(val presetId: String, val version: Int) : RemoteApplyResult()
    data class Rejected(val code: String, val detail: String = "") : RemoteApplyResult()
    data class Failed(val code: String) : RemoteApplyResult()
}
