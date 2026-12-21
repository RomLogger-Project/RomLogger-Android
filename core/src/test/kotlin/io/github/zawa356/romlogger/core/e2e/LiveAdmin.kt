package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Test-only access to a DISPOSABLE RomRaiderServer started by docs/testing/scripts/live-server-up.sh.
 * [cmd] is `ROMLOGGER_LIVE_ADMIN_CMD` (runs `python -m <module> ...` against the throwaway DB):
 * the Server's own CLIs (product_v1.admin / credentials / measurement.cli). Tokens returned by
 * [newDevice] stay in memory and are never printed. Synthetic data only.
 */
class LiveAdmin(private val cmd: String, private val baseUrl: String) {
    data class Device(val vehicleId: String, val deviceId: String, val token: String) {
        override fun toString() = "Device(vehicle=$vehicleId, device=$deviceId, token=<redacted>)"
    }

    class CliError(val code: String?, message: String) : RuntimeException(message)

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun run(vararg args: String): String {
        val err = File.createTempFile("live-admin", ".err")
        try {
            val p = ProcessBuilder("bash", "-c", cmd + " " + args.joinToString(" ") { quote(it) })
                .redirectError(err).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor(120, TimeUnit.SECONDS)) { "admin command timed out" }
            if (p.exitValue() != 0) {
                val e = err.readText().take(2000)
                val code = runCatching {
                    Json.parseToJsonElement(e.trim().lines().last()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
                }.getOrNull()
                throw CliError(code, "admin ${args.take(3)} failed: ${if (code != null) e else e.lines().lastOrNull()}")
            }
            return out
        } finally { err.delete() }
    }

    fun json(vararg args: String): JsonObject = Json.parseToJsonElement(run(*args)).jsonObject

    fun newDevice(displayName: String, vehicleId: String? = null): Device {
        val args = mutableListOf("product_v1.admin", "--display-name", displayName)
        if (vehicleId != null) { args += "--vehicle-id"; args += vehicleId }
        val o = json(*args.toTypedArray())
        return Device(o.s("vehicle_id"), o.s("device_id"), o.s("device_token"))
    }

    fun revoke(deviceId: String) { run("product_v1.credentials", "revoke", "--device-id", deviceId) }

    fun plan(vararg args: String): JsonObject = json("product_v1.measurement.cli", "--operator", "s4a3-synthetic-test", *args)

    /** draft -> show(confirm_hash) -> approve (unverified synthetic capabilities accepted explicitly). Returns plan_revision_id. */
    fun draftAndApprove(vehicleId: String, purpose: String, vararg params: String): String {
        val args = mutableListOf("draft", "--vehicle-id", vehicleId, "--purpose", purpose)
        params.forEach { args += "--param"; args += it }
        val draft = plan(*args.toTypedArray())
        val id = draft.s("plan_revision_id")
        check(draft["validation"]!!.jsonObject["ok"]!!.jsonPrimitive.content == "true") { "plan validation failed: ${draft["validation"]}" }
        approve(id)
        return id
    }

    fun draft(vehicleId: String, purpose: String, vararg params: String): String {
        val args = mutableListOf("draft", "--vehicle-id", vehicleId, "--purpose", purpose)
        params.forEach { args += "--param"; args += it }
        return plan(*args.toTypedArray()).s("plan_revision_id")
    }

    fun approve(planId: String) {
        val hash = show(planId).s("confirm_hash")
        plan("approve", "--plan-revision-id", planId, "--confirm-hash", hash, "--accept-unverified")
    }

    fun show(planId: String): JsonObject = plan("show", "--plan-revision-id", planId)

    fun issue(planId: String, deviceId: String, expiresIn: Int = 1800): JsonObject =
        plan("issue", "--plan-revision-id", planId, "--device-id", deviceId, "--expires-in", expiresIn.toString())

    /** stages of the (single / last) command of a plan. */
    fun stages(planId: String): JsonObject? =
        (show(planId)["commands"] as JsonArray).lastOrNull()?.jsonObject?.get("stages")?.jsonObject

    // ---- device-token HTTP (the synthetic device's own credentials) ----

    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    /** Synthetic capability snapshot (IF-004): Android mock ECU vocabulary, never "verified_readable". */
    fun putCapabilities(dev: Device, observedAtMs: Long, unitOverride: Map<String, String> = emptyMap()): Int {
        val body = buildJsonObject {
            put("protocol_version", 1)
            put("device_id", dev.deviceId); put("vehicle_id", dev.vehicleId)
            put("logger_version", "romlogger-android-s4a3-synthetic-test")
            put("definition_fingerprint", "romlogger-standard-parameters-v1")
            put("observed_at", rfc3339(observedAtMs))
            put("parameters", buildJsonArray {
                StandardParameters.ECU_ALL.forEach { p ->
                    add(buildJsonObject {
                        put("parameter_id", p.parameterId); put("name", p.name)
                        put("unit", unitOverride[p.parameterId] ?: p.unit)
                        put("availability", "possibly_supported")
                        put("evidence", "synthetic mock source (isolated S4-A3 test), not a real ECU")
                    })
                }
            })
        }.toString()
        val req = Request.Builder().url("$baseUrl/api/agent/v1/capability-snapshots/${UUID.randomUUID()}")
            .header("Authorization", "Bearer ${dev.token}")
            .put(body.toRequestBody("application/json".toMediaType())).build()
        return http.newCall(req).execute().use { it.code }
    }

    /** GET telemetry/recent with the device token: (http status, rows). */
    fun recent(dev: Device, limit: Int = 500): Pair<Int, List<JsonObject>> {
        val req = Request.Builder().url("$baseUrl/api/agent/v1/telemetry/recent?limit=$limit")
            .header("Authorization", "Bearer ${dev.token}").build()
        return http.newCall(req).execute().use { r ->
            val text = r.body!!.string()
            if (r.code != 200) return r.code to emptyList()
            val el: JsonElement = Json.parseToJsonElement(text)
            val arr = (el as? JsonArray) ?: ((el as JsonObject).values.first { it is JsonArray } as JsonArray)
            r.code to arr.map { it.jsonObject }
        }
    }

    companion object {
        fun JsonObject.s(key: String): String = this[key]!!.jsonPrimitive.content
    }
}
