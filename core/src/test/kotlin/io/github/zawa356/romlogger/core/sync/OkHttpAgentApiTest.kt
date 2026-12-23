package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.spool.SpoolStats
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OkHttpAgentApiTest {
    private val mock = MockWebServer().also { it.start() }
    private val token = "tok-" + uuid()
    private val api = OkHttpAgentApi(mock.url("/base/").toString(), { token })

    @After fun tearDown() = mock.shutdown()

    private fun batch() = WireBatchRequest(batchId = uuid(), deviceId = uuid(), vehicleId = uuid(), runId = uuid(),
        records = listOf(WireRecord(kind = "event", recordId = uuid(), capturedAt = "2026-01-01T00:00:00.000Z",
            sourceKind = "agent", eventType = "logging_start", data = JsonObject(emptyMap()))))

    @Test fun sendsBearerJsonAndPathUnderPrefix() {
        mock.enqueue(MockResponse().setBody("""{"status":"committed","batch_id":"b","record_count":1,"inserted_count":1,"duplicate_count":0,"unknown":1}"""))
        val r = api.postBatch(batch())
        assertIs<ApiResult.Ok<WireBatchResponse>>(r)
        val req = mock.takeRequest()
        assertEquals("/base/api/agent/v1/telemetry/batches", req.path)
        assertEquals("Bearer $token", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("application/json", req.getHeader("Accept"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(JsonPrimitive(1), body["protocol_version"])
        val rec = (body["records"] as JsonArray)[0].jsonObject
        assertEquals(FakeAgentServer.EVENT_KEYS - "segment_id", rec.keys)
    }

    @Test fun profilePathContainsId() {
        mock.enqueue(MockResponse().setResponseCode(201).setBody("""{"status":"registered","profile_revision_id":"p"}"""))
        val id = uuid()
        val r = api.putProfileRevision(WireProfileRevisionRequest(deviceId = uuid(), vehicleId = uuid(), profileRevisionId = id,
            loggerDefinitionFingerprint = "f", parameters = listOf(WireProfileParameter("a", "A", "u"))))
        assertEquals(201, (r as ApiResult.Ok).httpStatus)
        val req = mock.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/base/api/agent/v1/profile-revisions/$id", req.path)
        assertEquals(FakeAgentServer.PROFILE_REQUIRED, Json.parseToJsonElement(req.body.readUtf8()).jsonObject.keys) // ECU: no sensor_kind
    }

    @Test fun errorBodyAndRetryAfterParsed() {
        mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30")
            .setBody("""{"request_id":"r","error":{"code":"RATE","message":"m","retryable":true,"details":{"x":1},"new":"y"}}"""))
        val r = api.postBatch(batch()) as ApiResult.HttpError
        assertEquals(429, r.httpStatus)
        assertEquals("RATE", r.error!!.error.code)
        assertEquals(30L, r.retryAfterSec)
    }

    @Test fun errorWithGarbageBodyStillHttpError() {
        mock.enqueue(MockResponse().setResponseCode(503).setBody("<html>oops</html>"))
        val r = api.postBatch(batch()) as ApiResult.HttpError
        assertNull(r.error)
        assertNull(r.retryAfterSec)
    }

    @Test fun unparseable2xxIsNetworkError() {
        mock.enqueue(MockResponse().setBody("""{"status":"committed"}"""))
        assertIs<ApiResult.NetworkError>(api.postBatch(batch()))
    }

    @Test fun oversized2xxIsNetworkError() {
        val small = OkHttpAgentApi({ mock.url("/").toString() }, { token }, maxResponseBytes = 64)
        mock.enqueue(MockResponse().setBody("""{"status":"committed","batch_id":"${"b".repeat(200)}","record_count":1,"inserted_count":1,"duplicate_count":0}"""))
        assertIs<ApiResult.NetworkError>(small.postBatch(batch()))
    }

    @Test fun redirectIsNotFollowed() {
        mock.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "http://127.0.0.2:1/steal"))
        val r = api.postBatch(batch())
        assertEquals(307, (r as ApiResult.HttpError).httpStatus)
        assertEquals(1, mock.requestCount)
    }

    @Test fun connectionFailureIsNetworkErrorWithoutToken() {
        val dead = MockWebServer().also { it.start() }
        val url = dead.url("/").toString()
        dead.shutdown()
        val r = OkHttpAgentApi(url, { token }).postBatch(batch())
        assertIs<ApiResult.NetworkError>(r)
        assertTrue(!r.message.contains(token))
    }

    @Test fun urlPolicy() {
        fun ok(u: String) = OkHttpAgentApi.validateBaseUrl(u) is OkHttpAgentApi.Companion.UrlCheck.Ok
        assertTrue(ok("https://example.invalid"))
        assertTrue(ok("https://example.invalid:8443/prefix/"))
        assertTrue(ok("http://127.0.0.1:8080"))
        assertTrue(ok("http://localhost:8080"))
        assertTrue(ok("http://[::1]:8080"))
        assertTrue(!ok("http://example.invalid"))
        assertTrue(!ok("http://192.168.1.10:8080"))
        assertTrue(!ok("http://127.0.0.1.example.invalid"))
        assertTrue(!ok("ftp://example.invalid"))
        assertTrue(!ok("https://user:pw@example.invalid"))
        assertTrue(!ok(""))
        assertTrue(!ok("not a url"))
    }

    @Test fun rejectedUrlOrTokenNeverHitsNetwork() {
        val a = OkHttpAgentApi("http://example.invalid", { token })
        assertIs<ApiResult.NotConfigured>(a.postBatch(batch()))
        val b = OkHttpAgentApi(mock.url("/").toString(), { null })
        assertIs<ApiResult.NotConfigured>(b.postBatch(batch()))
        val c = OkHttpAgentApi(mock.url("/").toString(), { "bad\ntoken" })
        val res = c.postBatch(batch())
        assertIs<ApiResult.NotConfigured>(res)
        assertTrue(!res.reason.contains("bad"))
        assertEquals(0, mock.requestCount)
    }

    @Test fun retryAfterFormats() {
        assertEquals(5L, OkHttpAgentApi.parseRetryAfter("5", 0))
        assertNull(OkHttpAgentApi.parseRetryAfter("-1", 0))
        assertNull(OkHttpAgentApi.parseRetryAfter("soon", 0))
        assertNull(OkHttpAgentApi.parseRetryAfter(null, 0))
        val now = java.time.ZonedDateTime.parse("2026-01-01T00:00:00Z").toInstant().toEpochMilli()
        assertEquals(90L, OkHttpAgentApi.parseRetryAfter("Thu, 01 Jan 2026 00:01:30 GMT", now))
    }

    // Requests carry only keys of the OpenAPI schemas; required-nullable keys are still emitted.
    @Test fun statusClaimReportReconcileKeys() {
        repeat(4) { mock.enqueue(MockResponse().setBody("""{"status":"recorded","server_received_at":"x"}""")) }
        val dev = uuid(); val veh = uuid()
        api.postStatus(WireStatusRequest(deviceId = dev, vehicleId = veh, reportedAt = "2026-01-01T00:00:00.000Z",
            agentVersion = "t", loggerState = "not_started",
            acquisition = WireAcquisitionStatus(null, null, 0), spool = WireSpoolStatus(0, 0)))
        api.claim(WireClaimRequest(deviceId = dev, vehicleId = veh, currentPlanRevisionId = null, clientStateRevision = "1"))
        api.report(WireReportRequest(deviceId = dev, vehicleId = veh, commandId = uuid(), reportId = uuid(), state = "received",
            observedProfileRevisionId = null, resultReason = null, reportedAt = "2026-01-01T00:00:00.000Z"))
        api.reconcile(WireReconcileRequest(deviceId = dev, vehicleId = veh, reportedAt = "2026-01-01T00:00:00.000Z",
            clientStateRevision = "1", currentRunId = null, observedProfileRevisionId = null, lastCommandId = null))
        val status = Json.parseToJsonElement(mock.takeRequest().body.readUtf8()).jsonObject
        assertTrue(FakeAgentServer.STATUS_KEYS.containsAll(status.keys))
        assertTrue(status.keys.containsAll(FakeAgentServer.STATUS_REQUIRED))
        val acq = status.getValue("acquisition").jsonObject
        assertEquals(FakeAgentServer.ACQ_KEYS, acq.keys)
        assertEquals(JsonNull, acq["last_observed_at"])
        assertEquals(JsonNull, acq["recent_hz"])
        val claim = mock.takeRequest()
        assertEquals("/base/api/agent/v1/commands/claim", claim.path)
        assertEquals(FakeAgentServer.CLAIM_KEYS, Json.parseToJsonElement(claim.body.readUtf8()).jsonObject.keys)
        val report = mock.takeRequest()
        assertTrue(report.path!!.matches(Regex("/base/api/agent/v1/commands/[0-9a-f-]{36}/report")))
        assertEquals(FakeAgentServer.REPORT_KEYS, Json.parseToJsonElement(report.body.readUtf8()).jsonObject.keys)
        val rec = mock.takeRequest()
        assertEquals("/base/api/agent/v1/reconcile", rec.path)
        assertEquals(FakeAgentServer.RECONCILE_KEYS, Json.parseToJsonElement(rec.body.readUtf8()).jsonObject.keys)
    }
}

class StatusReporterTest {
    private val server = FakeAgentServer()
    private val clock = MutableClock()

    @After fun tearDown() = server.close()

    private fun snapshot(state: LoggerState, hz: Double?) = SessionSnapshot(
        loggerState = state, runId = uuid(), segmentId = uuid(), profileRevisionId = "not-a-uuid", latest = emptyMap(),
        sources = mapOf(ChannelKind.ECU to SourceState(SourceStatus.RUNNING)), lastObservedAtMs = null,
        recentHz = hz, dropCount = 3, writeFailure = null)

    private val stats = SpoolStats(pendingRecords = 12, pendingBytes = 3400, quarantinedRecords = 0, oldestPendingAtMs = null)

    @Test fun buildsAndSendsAcceptedReport() {
        val settings = AppSettings(serverBaseUrl = server.baseUrl, deviceId = server.deviceId, vehicleId = server.vehicleId)
        val api = OkHttpAgentApi({ settings.serverBaseUrl }, { server.token })
        val rep = StatusReporter(api, { settings }, clock, "0.1.0-test")
        val r = rep.report(snapshot(LoggerState.LOGGING, Double.NaN), stats)
        assertIs<ApiResult.Ok<WireStatusResult>>(r)
        val sent = server.statusReports.single()
        assertEquals("logging", (sent["logger_state"] as JsonPrimitive).content)
        assertEquals(JsonNull, sent.getValue("acquisition").jsonObject["recent_hz"])
        assertEquals(JsonPrimitive(3), sent.getValue("acquisition").jsonObject["drop_count"])
        assertEquals(JsonPrimitive(12), sent.getValue("spool").jsonObject["unacked_records"])
        assertEquals(JsonPrimitive(3400), sent.getValue("spool").jsonObject["pending_bytes"])
        assertEquals(JsonNull, sent["profile_revision_id"]) // non-UUID is not sent
        assertEquals("running", (sent["ecu_state"] as JsonPrimitive).content)
    }

    @Test fun stateReasonIsLeftOutWithoutOneAndForAServerThatRefusesIt() {
        val settings = AppSettings(serverBaseUrl = server.baseUrl, deviceId = server.deviceId, vehicleId = server.vehicleId)
        val api = OkHttpAgentApi({ settings.serverBaseUrl }, { server.token })
        var reason: String? = null
        val sent = mutableListOf<WireStatusRequest>()
        val rep = StatusReporter(object : AgentApi by api {
            override fun postStatus(req: WireStatusRequest) = api.postStatus(req).also { sent += req }
        }, { settings }, clock, "v") { reason }
        assertIs<ApiResult.Ok<WireStatusResult>>(rep.report(snapshot(LoggerState.STOPPED, 1.0), stats))
        assertTrue("logger_state_reason" !in server.statusReports.single().keys)
        // The synthetic Server is the one before recording start v1: 422 for the key, then the same report without it.
        reason = LoggerStateReason.STOPPED_BY_USER
        assertIs<ApiResult.Ok<WireStatusResult>>(rep.report(snapshot(LoggerState.STOPPED, 1.0), stats))
        assertIs<ApiResult.Ok<WireStatusResult>>(rep.report(snapshot(LoggerState.STOPPED, 1.0), stats))
        assertEquals(listOf(null, "stopped_by_user", null, null), sent.map { it.loggerStateReason })
        assertEquals(3, server.statusReports.size)
        assertTrue(OkHttpAgentApi.encodeStatus(sent[1]).contains("\"logger_state_reason\":\"stopped_by_user\""))
    }

    @Test fun stateReasons() {
        fun of(s: LoggerState, ecu: io.github.zawa356.romlogger.core.acquisition.SourceStatus? = null, stopped: Boolean = false, auto: Boolean = false) =
            LoggerStateReason.of(snapshot(s, 1.0).copy(sources = ecu?.let {
                mapOf(io.github.zawa356.romlogger.core.model.ChannelKind.ECU to io.github.zawa356.romlogger.core.acquisition.SourceState(it))
            }.orEmpty()), stopped, auto)
        val running = io.github.zawa356.romlogger.core.acquisition.SourceStatus.RUNNING
        val connecting = io.github.zawa356.romlogger.core.acquisition.SourceStatus.CONNECTING
        assertEquals(null, of(LoggerState.LOGGING, running))
        assertEquals("waiting_for_ecu", of(LoggerState.LOGGING, connecting))
        assertEquals(null, of(LoggerState.LOGGING)) // no ECU item measured
        assertEquals("stopped_by_user", of(LoggerState.STOPPED, stopped = true, auto = true))
        assertEquals("waiting_for_ecu", of(LoggerState.NOT_STARTED, auto = true))
        assertEquals(null, of(LoggerState.STOPPED))
    }

    @Test fun recordingPathsAndKeys() {
        val mock = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            val api = OkHttpAgentApi({ mock.url("/").toString() }, { "t" })
            mock.enqueue(MockResponse().setBody("""{"status":"offered","recording":{"recording_request_id":"r","device_id":"d","vehicle_id":"v",
                "action":"start","issued_at":"a","expires_at":"b","age_seconds":8.4,"valid_for_seconds":111.6}}"""))
            mock.enqueue(MockResponse().setBody("""{"status":"recorded","server_received_at":"x"}"""))
            val c = assertIs<ApiResult.Ok<WireRecordingClaimResponse>>(api.claimRecording(WireRecordingClaimRequest(deviceId = "d", vehicleId = "v")))
            assertEquals(8.4, c.body.recording!!.ageSeconds)
            api.reportRecording(WireRecordingReportRequest(deviceId = "d", vehicleId = "v", recordingRequestId = "r", reportId = "p",
                state = "waiting_ecu", resultReason = null, runId = null, reportedAt = "x"))
            val claim = mock.takeRequest()
            assertEquals("/api/agent/v1/recording/claim", claim.path)
            assertEquals(setOf("protocol_version", "device_id", "vehicle_id"), Json.parseToJsonElement(claim.body.readUtf8()).jsonObject.keys)
            val report = mock.takeRequest()
            assertEquals("/api/agent/v1/recording/r/reports", report.path)
            assertEquals(setOf("protocol_version", "device_id", "vehicle_id", "recording_request_id", "report_id", "state", "result_reason",
                "run_id", "reported_at"), Json.parseToJsonElement(report.body.readUtf8()).jsonObject.keys)
        } finally { mock.shutdown() }
    }

    @Test fun loggerStateMapping() {
        assertEquals(listOf("not_started", "starting", "logging", "stopped", "error"),
            LoggerState.entries.map { StatusReporter.loggerState(it) })
    }

    @Test fun notProvisionedSendsNothingAndFailureIsReported() {
        val rep = StatusReporter(OkHttpAgentApi({ server.baseUrl }, { server.token }), { AppSettings() }, clock, "v")
        assertIs<ApiResult.NotConfigured>(rep.report(snapshot(LoggerState.NOT_STARTED, 1.0), stats))
        val settings = AppSettings(serverBaseUrl = server.baseUrl, deviceId = server.deviceId, vehicleId = server.vehicleId)
        val bad = StatusReporter(OkHttpAgentApi({ server.baseUrl }, { "wrong" }), { settings }, clock, "v")
        assertEquals(401, (bad.report(snapshot(LoggerState.STOPPED, 1.0), stats) as ApiResult.HttpError).httpStatus)
        assertTrue(server.statusReports.isEmpty())
    }

}
