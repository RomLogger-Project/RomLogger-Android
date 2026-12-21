package io.github.zawa356.romlogger.core.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Feature flags for Server-driven configuration changes (S2-D, S4-A3).
 *
 * Both are OFF in production and there is NO persistent setting or remote command that can
 * turn them on: the app wires [PRODUCTION] (a code constant). RomRaiderServer main b2c46fc
 * delivers `apply_measurement_plan` only to devices an administrator marked `simulated`
 * behind two Server flags (measurement_plan_v1.md §4); that label is not a technical proof
 * that the device is not in a real vehicle, so the Agent never relies on it. Only isolated
 * synthetic tests construct flags with [applyMeasurementPlan] = true (see
 * docs/progress/S4-A3-server-e2e.md). There is no display preset contract at all.
 *
 * With a flag OFF the corresponding handler is disabled, so the processor rejects the action
 * as `unsupported_action` before any other step.
 */
data class RemoteConfigFlags(
    /** `apply_measurement_plan` handled by [ApplyMeasurementPlanHandler]. */
    val applyMeasurementPlan: Boolean = false,
    /** [RemoteDisplayPresetReceiver] accepts presets (no wire action exists yet). */
    val applyDisplayPreset: Boolean = false,
) {
    companion object {
        /** Real vehicle / production: remote plan and display changes fixed OFF. */
        val PRODUCTION = RemoteConfigFlags()
    }
}

/**
 * `measurement_plan` object of an `apply_measurement_plan` lease, wire v1.2 (RomRaiderServer
 * main b2c46fc: docs/interfaces/measurement_plan_v1.md §4, product_v1/measurement/delivery.py
 * `lease_plan`): the immutable, human-approved plan content plus the Server's `content_hash`.
 *
 * Unknown keys are rejected: a field this Agent does not understand could change the
 * meaning of the plan, so the plan is refused rather than partially applied.
 */
@Serializable
data class MeasurementPlan(
    val schema: String,
    @SerialName("plan_revision_id") val planRevisionId: String,
    @SerialName("content_hash") val contentHash: String,
    val purpose: String = "",
    @SerialName("capability_snapshot_id") val capabilitySnapshotId: String? = null,
    val parameters: List<MeasurementPlanParameter>,
)

@Serializable
data class MeasurementPlanParameter(
    @SerialName("parameter_id") val parameterId: String,
    val name: String? = null,
    val unit: String? = null,
    @SerialName("sensor_kind") val sensorKind: String,
    /** null = device default for that sensor. */
    @SerialName("rate_hz") val rateHz: Double? = null,
)

object MeasurementPlanJson {
    /** Matches the Server admin/plan body limit (64 KiB) and the plan hard maximum (200). */
    const val MAX_JSON_CHARS = 64 * 1024
    const val MAX_PARAMETERS = 200

    private val json = Json {
        ignoreUnknownKeys = false
        allowSpecialFloatingPointValues = false
    }

    /** Throws [IllegalArgumentException] on malformed, oversized or unknown-key input. */
    fun decode(text: String): MeasurementPlan {
        require(text.length <= MAX_JSON_CHARS) { "plan JSON larger than $MAX_JSON_CHARS chars" }
        val plan = try {
            json.decodeFromString(MeasurementPlan.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("malformed plan JSON: ${e.message?.take(200)}", e)
        }
        require(plan.parameters.size <= MAX_PARAMETERS) { "more than $MAX_PARAMETERS parameters" }
        return plan
    }

    fun encode(plan: MeasurementPlan): String = json.encodeToString(MeasurementPlan.serializer(), plan)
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
