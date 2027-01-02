package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.GzipSource
import okio.buffer
import java.util.UUID

/**
 * Local MockWebServer emulation of RomRaiderServer product_v1 wire v1 semantics (b9f97cd,
 * plus the §4.5 GNSS/IMU rules of main acbdbf6: profile `sensor_kind`, fixed catalog/units,
 * source_kind per sensor kind, value ranges, INCOMPLETE_POSITION, segment->profile binding):
 * bearer auth, strict schemas (extra="forbid", key sets from agent_api_v1.openapi.json),
 * profile registry with content compare, atomic batch ingest with record-content
 * idempotency, run+sequence conflict, 413 body limit, plus fault injection.
 * Loopback only; no real server, no real data.
 */
class FakeAgentServer(
    val token: String = "test-token-" + UUID.randomUUID(),
    val deviceId: String = UUID.randomUUID().toString(),
    val vehicleId: String = UUID.randomUUID().toString(),
    var maxBatchBytes: Int = 512 * 1024,
) : AutoCloseable {

    sealed class Fault {
        /** Commit normally, then drop the connection without a response (CT-05). */
        object CommitThenDisconnect : Fault()
        /** Disconnect before processing (nothing committed). */
        object DisconnectBeforeCommit : Fault()
        data class Status(val code: Int, val retryAfter: String? = null, val errorCode: String = "FAULT") : Fault()
        object WrongCounts : Fault()
        object WrongBatchId : Fault()
        object NotCommitted : Fault()
        object GarbageBody : Fault()
    }

    val server = MockWebServer()
    val faults = ArrayDeque<Fault>()
    /** Faults applied only to batch requests. */
    val batchFaults = ArrayDeque<Fault>()

    /** profile_revision_id -> normalized payload (minus nothing; batch_id is not part of it). */
    val profiles = LinkedHashMap<String, JsonObject>()
    /** record_id -> (run_id, record) as stored. */
    val records = LinkedHashMap<String, Pair<String, JsonObject>>()
    private val runSeq = HashMap<Pair<String, Long>, String>()
    /** segment_id -> (run_id, profile_revision_id or null for event-only segments). */
    val segments = HashMap<String, Pair<String, String?>>()
    /** When false, behave like a pre-#68 Server (b9f97cd): sensor_kind/device_sensor are schema errors. */
    var sensorsSupported = true
    /** Reads gzip batches (#62) / says so on batch answers. Both false = a Server from before gzip. */
    var gzipSupported = false
    var gzipAnnounced = false
    /** Every batch request: compressed?, bytes on the wire. */
    val batchWire = ArrayList<Pair<Boolean, Long>>()
    val batchBodies = LinkedHashMap<String, String>()
    val requests = ArrayList<Pair<String, JsonObject?>>() // path -> parsed body
    /** Every Authorization header received, in order (also for rejected requests). */
    val authHeaders = ArrayList<String?>()
    /** snapshot_id -> body as stored; [capabilityRequests] also counts failed attempts. */
    val capabilities = LinkedHashMap<String, JsonObject>()
    var capabilityRequests = 0
    val statusReports = ArrayList<JsonObject>()
    /** Record IDs rejected with 422 and no details (forces bisection). */
    val opaqueRejectIds = HashSet<String>()
    /** Runs already owned by another device/vehicle on this Server: 409 RUN_CONFLICT (b2c46fc `_ensure_run`). */
    val foreignRuns = HashSet<String>()
    /** Forget all profiles before the next batch (server lost registrations). */
    var forgetProfilesOnce = false
    var batchCount = 0
    /** Set: no limit of 128 records, only this size (docs/progress/upload-backlog.md). */
    var announcedBatchBytes: Int? = null
    var onAnswer: () -> Unit = {}

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeAgentServer) {
                handle(request).also {
                    if (gzipAnnounced && request.path!!.endsWith("/telemetry/batches")) it.setHeader("Accept-Encoding", "gzip")
                    if (request.path!!.endsWith("/telemetry/batches")) announcedBatchBytes?.let { n -> it.setHeader("RomLogger-Max-Batch-Bytes", "$n") }
                    onAnswer()
                }
            }
        }
        server.start()
    }

    val baseUrl: String get() = server.url("/").toString()

    override fun close() { server.shutdown() }

    // ------------------------------------------------------------------ dispatch

    private fun handle(req: RecordedRequest): MockResponse {
        val path = req.requestUrl?.encodedPath ?: ""
        val isBatch = path == "$API_PREFIX/telemetry/batches"
        val gzip = isBatch && req.getHeader("Content-Encoding") == "gzip"
        if (isBatch) batchWire += gzip to req.body.size
        val bodyText = if (gzip && gzipSupported) GzipSource(req.body).buffer().readUtf8() else req.body.readUtf8()
        val bodyBytes = bodyText.toByteArray().size
        val parsed = try { Json.parseToJsonElement(bodyText) as? JsonObject } catch (e: Exception) { null }
        requests += path to parsed
        if (path.startsWith("$API_PREFIX/capability-snapshots/")) capabilityRequests++
        authHeaders += req.getHeader("Authorization")

        val fault = (if (isBatch) batchFaults.removeFirstOrNull() else null) ?: faults.removeFirstOrNull()
        when (fault) {
            is Fault.DisconnectBeforeCommit -> return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            is Fault.Status -> return error(fault.code, fault.errorCode, "injected").also { r ->
                fault.retryAfter?.let { r.setHeader("Retry-After", it) }
            }
            else -> Unit
        }

        if (req.getHeader("Authorization") != "Bearer $token") return error(401, "UNAUTHORIZED", "Invalid device credentials")
        if (req.getHeader("Content-Type")?.startsWith("application/json") != true) return error(415, "MEDIA", "json required")
        if (gzip && !gzipSupported) return json(400, """{"detail":"There was an error parsing the body"}""") // as before #148
        if (isBatch && bodyBytes > maxBatchBytes) return error(413, "PAYLOAD_TOO_LARGE", "Maximum batch body size exceeded")
        if (parsed == null) return error(422, "INVALID_REQUEST", "bad json")
        if (parsed["protocol_version"] != JsonPrimitive(1)) return error(426, "UNSUPPORTED_PROTOCOL_VERSION", "v")

        val resp = when {
            req.method == "PUT" && path.startsWith("$API_PREFIX/profile-revisions/") ->
                putProfile(path.substringAfterLast('/'), parsed)
            req.method == "PUT" && path.startsWith("$API_PREFIX/capability-snapshots/") ->
                putCapability(path.substringAfterLast('/'), parsed)
            req.method == "POST" && isBatch -> postBatch(parsed, bodyText, fault)
            req.method == "POST" && path == "$API_PREFIX/status" -> postStatus(parsed)
            else -> error(404, "NOT_FOUND", "no route")
        }
        if (fault is Fault.CommitThenDisconnect) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        return resp
    }

    // ------------------------------------------------------------------ endpoints

    private fun putProfile(urlId: String, p: JsonObject): MockResponse {
        schemaIssues(p, PROFILE_KEYS, PROFILE_REQUIRED, "body")?.let { return it }
        if (scope(p) != null) return scope(p)!!
        val params = p["parameters"] as? JsonArray ?: return invalid(listOf("body", "parameters"))
        if (params.isEmpty() || params.size > 200) return invalid(listOf("body", "parameters"))
        params.forEachIndexed { i, e ->
            val o = e as? JsonObject ?: return invalid(listOf("body", "parameters", "$i"))
            schemaIssues(o, PARAM_KEYS, PARAM_KEYS, "body.parameters.$i")?.let { return it }
        }
        if (!sensorsSupported && "sensor_kind" in p) return invalid(listOf("body", "sensor_kind"))
        val kind = if ("sensor_kind" in p) str(p, "sensor_kind") else "ecu"
        if (kind !in SENSOR_CATALOG.keys + "ecu") return invalid(listOf("body", "sensor_kind"))
        val defs = params.map { it as JsonObject }
        val names = defs.map { str(it, "parameter_id") }
        if (names.size != names.toSet().size) return error(422, "DUPLICATE_PARAMETER", "Repeated parameter ID")
        for (d in defs) {
            val pid = str(d, "parameter_id")
            val catalog = SENSOR_CATALOG[kind]
            if (catalog == null) {
                if (pid.startsWith("gnss.") || pid.startsWith("imu.")) {
                    return error(422, "RESERVED_PARAMETER_ID", "reserved", buildJsonObject { put("parameter_id", pid) })
                }
            } else {
                val unit = catalog[pid] ?: return error(422, "UNKNOWN_SENSOR_PARAMETER", "unknown",
                    buildJsonObject { put("parameter_id", pid) })
                if (unit != str(d, "unit")) return error(422, "SENSOR_UNIT_MISMATCH", "unit", buildJsonObject { put("parameter_id", pid) })
            }
        }
        val id = str(p, "profile_revision_id")
        if (id != urlId) return error(422, "PROFILE_ID_MISMATCH", "URL and body profile IDs differ")
        val existing = profiles[id]
        return when {
            existing == null -> { profiles[id] = p; json(201, """{"status":"registered","profile_revision_id":"$id"}""") }
            existing == p -> json(200, """{"status":"already_registered","profile_revision_id":"$id"}""")
            else -> error(409, "PROFILE_REVISION_CONFLICT", "Profile ID has different content")
        }
    }

    /** Server 035fa7a `register_capability`: immutable per snapshot_id, same content is idempotent. */
    private fun putCapability(id: String, p: JsonObject): MockResponse {
        schemaIssues(p, CAPABILITY_KEYS, CAPABILITY_REQUIRED, "body")?.let { return it }
        scope(p)?.let { return it }
        val params = (p["parameters"] as? JsonArray)?.map { it as JsonObject } ?: return invalid(listOf("body", "parameters"))
        params.forEachIndexed { i, o ->
            schemaIssues(o, CAPABILITY_PARAM_KEYS, CAPABILITY_PARAM_KEYS - "evidence", "body.parameters.$i")?.let { return it }
            if (str(o, "availability") !in CAPABILITY_STATES) return invalid(listOf("body", "parameters", "$i", "availability"))
        }
        val names = params.map { str(it, "parameter_id") }
        if (names.size != names.toSet().size) return error(422, "DUPLICATE_PARAMETER", "Capability parameter repeated")
        val old = capabilities[id]
        return when {
            old == null -> { capabilities[id] = p; json(201, """{"status":"registered"}""") }
            old == p -> json(200, """{"status":"already_registered"}""")
            else -> error(409, "CAPABILITY_SNAPSHOT_CONFLICT", "different content")
        }
    }

    private fun postStatus(p: JsonObject): MockResponse {
        schemaIssues(p, STATUS_KEYS, STATUS_REQUIRED, "body")?.let { return it }
        val acq = p["acquisition"] as? JsonObject ?: return invalid(listOf("body", "acquisition"))
        schemaIssues(acq, ACQ_KEYS, ACQ_KEYS, "body.acquisition")?.let { return it }
        val sp = p["spool"] as? JsonObject ?: return invalid(listOf("body", "spool"))
        schemaIssues(sp, SPOOL_KEYS, SPOOL_KEYS, "body.spool")?.let { return it }
        scope(p)?.let { return it }
        statusReports += p
        return json(200, """{"status":"recorded","server_received_at":"2026-01-01T00:00:00Z"}""")
    }

    private fun postBatch(p: JsonObject, bodyText: String, fault: Fault?): MockResponse {
        batchCount++
        schemaIssues(p, BATCH_KEYS, BATCH_KEYS, "body")?.let { return it }
        val batchId = str(p, "batch_id")
        batchBodies[batchId]?.let { if (it != bodyText) throw AssertionError("batch_id $batchId reused with a different body") }
        batchBodies[batchId] = bodyText
        val recs = (p["records"] as? JsonArray)?.map { it as JsonObject } ?: return invalid(listOf("body", "records"))
        if (recs.isEmpty() || announcedBatchBytes == null && recs.size > 128) return invalid(listOf("body", "records"))
        // Schema validation per record (Pydantic loc style).
        recs.forEachIndexed { i, r ->
            val kind = str(r, "kind")
            val (keys, required) = when (kind) {
                "observation" -> OBS_KEYS to OBS_KEYS
                "event", "gap" -> EVENT_KEYS to EVENT_REQUIRED
                else -> return invalid(listOf("body", "records", "$i"))
            }
            val loc = listOf("body", "records", "$i", kind)
            val extra = r.keys - keys
            val missing = required - r.keys
            if (extra.isNotEmpty() || missing.isNotEmpty()) return invalid(loc + (extra + missing).first())
            if (kind == "observation") {
                val kinds = if (sensorsSupported) setOf("ecu", "synthetic", "device_sensor") else setOf("ecu", "synthetic")
                if (str(r, "source_kind") !in kinds) return invalid(loc + "source_kind")
                if (r["segment_id"] is JsonNull) return invalid(loc + "segment_id")
                val vals = r["values"] as? JsonArray ?: return invalid(loc + "values")
                if (vals.isEmpty() || vals.size > 200) return invalid(loc + "values")
                vals.forEach { v ->
                    val o = v as? JsonObject ?: return invalid(loc + "values")
                    val num = o["value"] as? JsonPrimitive
                    if (o.keys != setOf("parameter_id", "value") || num == null || num.isString || num.doubleOrNull?.isFinite() != true) {
                        return invalid(loc + "values")
                    }
                }
                if ((r["sequence"] as? JsonPrimitive)?.longOrNull?.let { it >= 0 } != true) return invalid(loc + "sequence")
            } else {
                if (str(r, "source_kind") == "device_sensor" && sensorsSupported) {
                    return error(422, "SOURCE_KIND_MISMATCH", "device_sensor is valid only for GNSS/IMU observations")
                }
                if (str(r, "source_kind") !in setOf("ecu", "synthetic", "agent")) return invalid(loc + "source_kind")
                if (r["data"] !is JsonObject) return invalid(loc + "data")
                val et = str(r, "event_type")
                if (et.isEmpty() || et.length > 120) return invalid(loc + "event_type")
            }
        }
        scope(p)?.let { return it }
        if (forgetProfilesOnce) { profiles.clear(); forgetProfilesOnce = false }
        val runId = str(p, "run_id")
        if (runId in foreignRuns) return error(409, "RUN_CONFLICT", "Run belongs to another device or vehicle")
        val ids = recs.map { str(it, "record_id") }
        if (ids.size != ids.toSet().size) return error(422, "DUPLICATE_RECORD_IN_BATCH", "Repeated record ID")

        // Validate everything before committing (atomic).
        var inserted = 0
        var dup = 0
        val toInsert = ArrayList<JsonObject>()
        val seqInBatch = HashMap<Long, String>()
        val segInBatch = HashMap<String, Pair<String, String?>>()
        for (r in recs) {
            val id = str(r, "record_id")
            if (id in opaqueRejectIds) return error(422, "INVALID_RECORD", "opaque rejection", details = null)
            val old = records[id]
            if (old != null) {
                if (old.first != runId || old.second != r) return error(409, "RECORD_ID_CONFLICT", "different data", recordDetails(id))
                dup++
                continue
            }
            if (str(r, "kind") == "observation") {
                val prof = profiles[str(r, "profile_revision_id")]
                    ?: return error(422, "UNKNOWN_PROFILE_REVISION", "Register profile definition first", recordDetails(id))
                val supported = (prof["parameters"] as JsonArray).map { str(it as JsonObject, "parameter_id") }.toSet()
                val fields = (r["values"] as JsonArray).map { str(it as JsonObject, "parameter_id") }
                if (fields.size != fields.toSet().size || !supported.containsAll(fields)) {
                    return error(422, "PARAMETER_MISMATCH", "Invalid or duplicate parameter", recordDetails(id))
                }
                val sensorKind = if ("sensor_kind" in prof) str(prof, "sensor_kind") else "ecu"
                val allowed = if (sensorKind == "ecu") setOf("ecu", "synthetic") else setOf("device_sensor", "synthetic")
                if (str(r, "source_kind") !in allowed) {
                    return error(422, "SOURCE_KIND_MISMATCH", "source_kind is not valid for the profile sensor kind", recordDetails(id))
                }
                valueProblem(sensorKind, r["values"] as JsonArray)?.let { code ->
                    return error(422, code, "Sensor value failed validation", recordDetails(id))
                }
                val segId = str(r, "segment_id")
                val profId = str(r, "profile_revision_id")
                val seg = segInBatch[segId] ?: segments[segId]
                if (seg != null && seg.first != runId) return error(409, "SEGMENT_CONFLICT", "Segment belongs to a different run")
                if (seg?.second != null && seg.second != profId) {
                    return error(409, "SEGMENT_PROFILE_CONFLICT", "Segment profile changed without a new segment")
                }
                segInBatch[segId] = runId to profId
                sensorKindsSeen += sensorKind
                val seq = (r["sequence"] as JsonPrimitive).longOrNull!!
                val holder = runSeq[runId to seq] ?: seqInBatch[seq]
                if (holder != null && holder != id) return error(409, "SEQUENCE_CONFLICT", "Sequence used", recordDetails(id))
                seqInBatch[seq] = id
            }
            toInsert += r
            inserted++
        }
        segInBatch.forEach { (k, v) -> segments[k] = v }
        for (r in toInsert) {
            val id = str(r, "record_id")
            records[id] = runId to r
            if (str(r, "kind") == "observation") runSeq[runId to (r["sequence"] as JsonPrimitive).longOrNull!!] = id
        }
        val n = recs.size
        return when (fault) {
            is Fault.WrongCounts -> json(200, batchJson("committed", batchId, n, inserted, dup + 1))
            is Fault.WrongBatchId -> json(200, batchJson("committed", UUID.randomUUID().toString(), n, inserted, dup))
            is Fault.NotCommitted -> json(200, batchJson("accepted", batchId, n, inserted, dup))
            is Fault.GarbageBody -> json(200, "{not json")
            else -> json(200, batchJson("committed", batchId, n, inserted, dup))
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Sensor kinds of every observation accepted so far (diagnostics). */
    val sensorKindsSeen = HashSet<String>()

    /** product_v1/sensors.py value_problem (codes only; values never echoed). */
    private fun valueProblem(kind: String, values: JsonArray): String? {
        if (kind == "ecu") return null
        val ids = HashSet<String>()
        for (v in values) {
            val o = v as JsonObject
            val pid = str(o, "parameter_id")
            val x = (o["value"] as JsonPrimitive).doubleOrNull!!
            ids += pid
            val (lo, hi, hiInclusive) = SENSOR_RANGES[pid] ?: Triple(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, true)
            if (x < lo || x > hi || (!hiInclusive && x >= hi)) return "VALUE_OUT_OF_RANGE"
        }
        if (kind == "gnss" && ("gnss.latitude" in ids) != ("gnss.longitude" in ids)) return "INCOMPLETE_POSITION"
        return null
    }

    private fun batchJson(status: String, id: String, n: Int, ins: Int, dup: Int) =
        """{"status":"$status","batch_id":"$id","record_count":$n,"inserted_count":$ins,"duplicate_count":$dup,"extra_field":"ignored"}"""

    private fun scope(p: JsonObject): MockResponse? =
        if (str(p, "device_id") != deviceId || str(p, "vehicle_id") != vehicleId) error(403, "DEVICE_SCOPE", "Device or vehicle mismatch") else null

    private fun schemaIssues(o: JsonObject, allowed: Set<String>, required: Set<String>, where: String): MockResponse? {
        val extra = o.keys - allowed
        val missing = required - o.keys
        if (extra.isEmpty() && missing.isEmpty()) return null
        return invalid(where.split('.') + (extra + missing).first())
    }

    private fun recordDetails(id: String) = buildJsonObject { put("record_id", id) }

    private fun invalid(loc: List<String>): MockResponse = error(422, "INVALID_REQUEST", "Request does not match the v1 schema",
        buildJsonObject {
            put("issues", buildJsonArray { add(buildJsonObject { put("loc", JsonArray(loc.map { JsonPrimitive(it) })); put("type", "invalid") }) })
        })

    fun error(status: Int, code: String, message: String, details: JsonElement? = JsonObject(emptyMap())): MockResponse {
        val body = buildJsonObject {
            put("request_id", UUID.randomUUID().toString())
            put("error", buildJsonObject {
                put("code", code); put("message", message); put("retryable", status >= 500)
                if (details != null) put("details", details)
            })
        }
        return json(status, body.toString())
    }

    private fun json(status: Int, body: String) =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)

    private fun str(o: JsonObject, k: String): String = (o[k] as? JsonPrimitive)?.contentOrNull ?: ""

    fun seedSequence(runId: String, seq: Long, recordId: String) { runSeq[runId to seq] = recordId }

    fun batchRequests(): List<JsonObject> = requests.filter { it.first.endsWith("/telemetry/batches") }.mapNotNull { it.second }
    fun sentRecordIds(): List<String> = batchRequests().flatMap { b -> (b["records"] as JsonArray).map { str(it as JsonObject, "record_id") } }

    companion object {
        // Property sets from agent_api_v1.openapi.json (Server b9f97cd).
        val PROFILE_REQUIRED = setOf("protocol_version", "device_id", "vehicle_id", "profile_revision_id", "logger_definition_fingerprint", "parameters")
        val PROFILE_KEYS = PROFILE_REQUIRED + "sensor_kind"

        /** Independent copy of Server acbdbf6 product_v1/sensors.py CATALOG (id -> unit). */
        val SENSOR_CATALOG: Map<String, Map<String, String>> = mapOf(
            "gnss" to mapOf("gnss.latitude" to "deg", "gnss.longitude" to "deg", "gnss.altitude" to "m", "gnss.speed" to "m/s",
                "gnss.bearing" to "deg", "gnss.horizontal_accuracy" to "m", "gnss.vertical_accuracy" to "m",
                "gnss.speed_accuracy" to "m/s", "gnss.bearing_accuracy" to "deg"),
            "imu" to mapOf("imu.accel_x" to "m/s^2", "imu.accel_y" to "m/s^2", "imu.accel_z" to "m/s^2",
                "imu.gyro_x" to "rad/s", "imu.gyro_y" to "rad/s", "imu.gyro_z" to "rad/s"),
        )
        private val INF = Double.POSITIVE_INFINITY
        val SENSOR_RANGES: Map<String, Triple<Double, Double, Boolean>> = mapOf(
            "gnss.latitude" to Triple(-90.0, 90.0, true), "gnss.longitude" to Triple(-180.0, 180.0, true),
            "gnss.speed" to Triple(0.0, INF, true), "gnss.bearing" to Triple(0.0, 360.0, false),
            "gnss.horizontal_accuracy" to Triple(0.0, INF, true), "gnss.vertical_accuracy" to Triple(0.0, INF, true),
            "gnss.speed_accuracy" to Triple(0.0, INF, true), "gnss.bearing_accuracy" to Triple(0.0, 360.0, true),
        )
        val CAPABILITY_REQUIRED = setOf("protocol_version", "device_id", "vehicle_id", "logger_version", "definition_fingerprint", "observed_at", "parameters")
        val CAPABILITY_KEYS = CAPABILITY_REQUIRED + "ecu_identity"
        val CAPABILITY_PARAM_KEYS = setOf("parameter_id", "name", "unit", "availability", "evidence")
        val CAPABILITY_STATES = setOf("defined", "possibly_supported", "verified_readable", "unsupported", "unknown")
        val PARAM_KEYS = setOf("parameter_id", "name", "unit")
        val BATCH_KEYS = setOf("protocol_version", "batch_id", "device_id", "vehicle_id", "run_id", "records")
        val OBS_KEYS = setOf("kind", "record_id", "segment_id", "captured_at", "source_kind", "sequence", "profile_revision_id", "values")
        val EVENT_KEYS = setOf("kind", "record_id", "segment_id", "captured_at", "source_kind", "event_type", "data")
        val EVENT_REQUIRED = EVENT_KEYS - "segment_id"
        val STATUS_KEYS = setOf("protocol_version", "device_id", "vehicle_id", "reported_at", "agent_version", "logger_state",
            "acquisition", "spool", "run_id", "segment_id", "profile_revision_id", "ecu_state", "link_error_count")
        val STATUS_REQUIRED = setOf("protocol_version", "device_id", "vehicle_id", "reported_at", "agent_version", "logger_state", "acquisition", "spool")
        val ACQ_KEYS = setOf("last_observed_at", "recent_hz", "drop_count")
        val SPOOL_KEYS = setOf("unacked_records", "pending_bytes")
        val CLAIM_KEYS = setOf("protocol_version", "device_id", "vehicle_id", "current_plan_revision_id", "client_state_revision")
        val REPORT_KEYS = setOf("protocol_version", "device_id", "vehicle_id", "command_id", "report_id", "state",
            "observed_profile_revision_id", "result_reason", "reported_at")
        val RECONCILE_KEYS = setOf("protocol_version", "device_id", "vehicle_id", "reported_at", "client_state_revision",
            "current_run_id", "observed_profile_revision_id", "last_command_id", "local_execution_records")
    }
}
