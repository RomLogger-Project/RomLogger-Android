package io.github.zawa356.romlogger.core.remote.recording

import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.WireBatchRequest
import io.github.zawa356.romlogger.core.sync.WireCapabilitySnapshotRequest
import io.github.zawa356.romlogger.core.sync.WireClaimRequest
import io.github.zawa356.romlogger.core.sync.WireErrorDetail
import io.github.zawa356.romlogger.core.sync.WireErrorResponse
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionRequest
import io.github.zawa356.romlogger.core.sync.WireReconcileRequest
import io.github.zawa356.romlogger.core.sync.WireRecordingClaimRequest
import io.github.zawa356.romlogger.core.sync.WireRecordingClaimResponse
import io.github.zawa356.romlogger.core.sync.WireRecordingOffer
import io.github.zawa356.romlogger.core.sync.WireRecordingReportRequest
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.sync.WireStatusRequest
import io.github.zawa356.romlogger.core.sync.WireStatusResult
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Recording start v1 (RomRaiderServer PR #177, 369b2fe) against a synthetic Server and recorder. */
class RecordingStartReceiverTest {
    private val device = uuid()
    private val vehicle = uuid()
    private var scope: Pair<String?, String?> = device to vehicle
    private val dbFile = File.createTempFile("recording", ".db").also { it.deleteOnExit() }
    private val drivers = mutableListOf<JdbcSqlDriver>()
    /** Monotonic; the wall clock of the device is an hour wrong on purpose. */
    private var elapsed = 1_000_000L

    private var permitted = true
    private var suspended = false
    private var ready = true
    private var userStop: Long? = null
    private var view = RecordingView(null)
    private var startAnswer: StartAttempt = StartAttempt.Requested
    private var starts = 0
    private val stopped = mutableListOf<String>()
    private val api = FakeApi()
    private var r = receiver()

    @AfterTest fun close() = drivers.forEach { it.close() }

    private fun uuid() = UUID.randomUUID().toString()
    private fun receiver() = RecordingStartReceiver(api, JdbcSqlDriver(dbFile.path).also { drivers += it },
        { 1_800_000_000_000L + elapsed + 3_600_000 }, { elapsed }, UuidGenerator,
        RecordingHost({ scope }, { permitted }, { suspended }, { ready }, { view }, { userStop },
            { starts++; startAnswer }, { stopped += it; view = RecordingView(null) }, { userStop = null }))

    private fun offer(age: Double = 5.0, valid: Double = 115.0, action: String = "start", dev: String = device) =
        WireRecordingOffer(uuid(), dev, vehicle, action, "2026-12-23T09:00:00Z", "2026-12-23T09:02:00Z", age, valid)

    private inner class FakeApi : AgentApi {
        var offer: WireRecordingOffer? = null
        var claims = 0
        /** Time the answer needs. */
        var claimMs = 0L
        var claimError: ApiResult<Nothing>? = null
        var reportError: (WireRecordingReportRequest) -> ApiResult<Nothing>? = { null }
        val attempts = mutableListOf<WireRecordingReportRequest>()
        val reports = mutableListOf<WireRecordingReportRequest>()
        override fun claimRecording(req: WireRecordingClaimRequest): ApiResult<WireRecordingClaimResponse> {
            claims++
            elapsed += claimMs
            return claimError ?: ApiResult.Ok(200, WireRecordingClaimResponse(if (offer == null) "none" else "offered", offer))
        }
        override fun reportRecording(req: WireRecordingReportRequest): ApiResult<WireStatusResult> {
            attempts += req
            reportError(req)?.let { return it }
            reports += req
            if (req.state != "waiting_ecu" && offer?.recordingRequestId == req.recordingRequestId) offer = null
            return ApiResult.Ok(200, WireStatusResult("recorded"))
        }
        // Starting a recording must never use the other calls.
        override fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest) = error("not allowed")
        override fun putProfileRevision(req: WireProfileRevisionRequest) = error("not allowed")
        override fun postBatch(req: WireBatchRequest) = error("not allowed")
        override fun postStatus(req: WireStatusRequest) = error("not allowed")
        override fun claim(req: WireClaimRequest) = error("not allowed")
        override fun report(req: WireReportRequest) = error("not allowed")
        override fun reconcile(req: WireReconcileRequest) = error("not allowed")
    }

    private fun http(status: Int, code: String = "X") = ApiResult.HttpError(status, WireErrorResponse(null, WireErrorDetail(code, "", false)), null)
    private fun states() = api.reports.map { it.state to it.resultReason }
    private fun after(ms: Long) { elapsed += ms; r.tick() }

    @Test fun startsAndReportsOnlyOnceAnEcuValueIsStored() {
        api.offer = offer()
        r.pollOnce()
        assertEquals(1, starts)
        assertTrue(r.working)
        assertTrue(api.reports.isEmpty())
        val run = uuid()
        view = RecordingView(run) // GNSS/IMU only
        after(1000)
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("waiting_ecu" to null), states())
        assertEquals(run, api.reports.last().runId)
        view = RecordingView(run, ecuRecorded = true)
        after(1000)
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("waiting_ecu" to null, "started" to null), states())
        assertEquals(run, api.reports.last().runId)
        assertEquals(1, starts)
        assertTrue(stopped.isEmpty())
        assertFalse(r.working)
    }

    @Test fun aRecordingThatReadsTheEcuIsLeftAlone() {
        val run = uuid()
        view = RecordingView(run, ecuRecorded = true)
        api.offer = offer()
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("started" to "already_recording"), states())
        assertEquals(run, api.reports.single().runId)
        assertEquals(0, starts)
    }

    @Test fun expiryEndsOnlyTheRunTheRequestStarted() {
        api.offer = offer(valid = 60.0)
        r.pollOnce()
        val run = uuid()
        view = RecordingView(run)
        after(59_000)
        assertTrue(stopped.isEmpty())
        after(1_000)
        assertEquals(listOf(run), stopped)
        r.pollOnce()
        assertEquals("expired" to "ecu_not_ready", states().last())
    }

    @Test fun expiryKeepsARunThatWasThereBefore() {
        view = RecordingView(uuid())
        api.offer = offer(valid = 60.0)
        r.pollOnce()
        after(61_000)
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("waiting_ecu" to null, "expired" to "ecu_not_ready"), states())
        assertEquals(0, starts)
        assertTrue(stopped.isEmpty())
    }

    @Test fun aLateAnswerNeverStartsAfterTheExpiry() {
        api.offer = offer(valid = 10.0)
        api.claimMs = 12_000
        r.pollOnce()
        assertEquals(0, starts)
        assertEquals(listOf<Pair<String, String?>>("expired" to "expired_before_start"), states())
    }

    @Test fun aStopByTheUserWinsOverRequestsMadeBeforeIt() {
        userStop = elapsed - 4_000 // the request is 5 s old
        api.offer = offer(age = 5.0)
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("rejected" to "stopped_by_user_after_request"), states())
        assertEquals(0, starts)
        assertEquals(elapsed - 4_000, userStop)
    }

    @Test fun aRunTheUserIsJustEndingDoesNotCountAsStarted() {
        view = RecordingView(uuid(), ecuRecorded = true)
        userStop = elapsed
        api.offer = offer()
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("rejected" to "stopped_by_user_after_request"), states())
        assertEquals(elapsed, userStop)
    }

    @Test fun aRequestMadeAfterTheStopStartsAndEndsTheStopOnlyWhenItHasStarted() {
        userStop = elapsed - 6_000
        api.offer = offer(age = 5.0)
        r.pollOnce()
        assertEquals(1, starts)
        view = RecordingView(uuid())
        after(1000)
        assertEquals(elapsed - 7_000, userStop)
        view = view.copy(ecuRecorded = true)
        after(1000)
        assertEquals(null, userStop)
    }

    @Test fun aStopWhileWaitingEndsTheAttemptAtOnce() {
        api.offer = offer()
        r.pollOnce()
        val run = uuid()
        view = RecordingView(run)
        after(1000)
        userStop = elapsed
        after(100)
        assertEquals(listOf(run), stopped)
        r.pollOnce()
        assertEquals("rejected" to "stopped_by_user_after_request", states().last())
    }

    @Test fun permissionAndSuspensionAreCheckedAgainWhileWaiting() {
        api.offer = offer()
        startAnswer = StartAttempt.NotYet
        r.pollOnce()
        permitted = false
        after(1000)
        r.pollOnce() // the result is delivered although the permission is OFF now
        assertEquals("rejected" to "remote_changes_not_permitted", states().last())
        val claims = api.claims
        r.pollOnce()
        assertEquals(claims, api.claims)

        permitted = true
        suspended = true
        api.offer = offer()
        r.pollOnce()
        assertEquals("rejected" to "ai_changes_suspended", states().last())
    }

    @Test fun withoutAnAdapterItIsTriedUntilTheExpiry() {
        startAnswer = StartAttempt.NotYet
        api.offer = offer(valid = 60.0)
        r.pollOnce()
        after(1000)
        startAnswer = StartAttempt.Requested
        after(1000)
        assertEquals(3, starts)
        after(1000)
        assertEquals(3, starts)
        assertEquals(1, api.reports.size) // waiting_ecu once
    }

    @Test fun wrongTargetUnknownActionAndRefusedStart() {
        api.offer = offer(dev = uuid()); r.pollOnce()
        api.offer = offer(action = "stop"); r.pollOnce()
        startAnswer = StartAttempt.Refused(RecordingState.FAILED, "start_refused:no_definition")
        api.offer = offer(); r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("rejected" to "wrong_target", "rejected" to "unsupported_action",
            "failed" to "start_refused:no_definition"), states())
        assertTrue(stopped.isEmpty())
    }

    @Test fun aStartThatNeverBeginsOrEndsByItselfFails() {
        api.offer = offer(); r.pollOnce()
        after(21_000); r.pollOnce()
        assertEquals("failed" to "start_refused:not_started", states().last())
        api.offer = offer(); r.pollOnce()
        view = RecordingView(uuid()); after(1000)
        view = RecordingView(null, storageFailed = true); after(1000)
        r.pollOnce()
        assertEquals("failed" to "storage_error", states().last())
    }

    @Test fun aRefusalOfTheServiceIsReportedAtOnce() {
        r.onStartFailed("vehicle_not_ready") // not ours
        api.offer = offer(); r.pollOnce()
        r.onStartFailed("vehicle_not_ready"); r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("failed" to "start_refused:vehicle_not_ready"), states())
    }

    @Test fun aResultSurvivesARestartAndIsNotExecutedAgain() {
        val o = offer()
        api.offer = o
        api.reportError = { ApiResult.NetworkError("down") }
        view = RecordingView(uuid(), ecuRecorded = true)
        assertIs<PollOutcome.ReportsPending>(r.pollOnce())
        assertTrue(r.hasPendingResults())
        view = RecordingView(null)
        r = receiver()
        api.reportError = { null }
        r.pollOnce()
        assertEquals(api.attempts.first(), api.reports.single())
        api.offer = o // still offered: the Server has not seen it yet
        r.pollOnce()
        assertEquals(0, starts)
        r.pollOnce()
        assertTrue(api.reports.all { it == api.reports.first() })
    }

    @Test fun anUnfinishedRequestGoesOnAfterARestartOnlyWhenOfferedAgain() {
        api.offer = offer(); r.pollOnce()
        r = receiver()
        after(1000)
        assertEquals(1, starts)
        r.pollOnce()
        assertEquals(2, starts)
    }

    @Test fun aServerWithoutTheContractPausesOnlyThisClaim() {
        api.claimError = http(404)
        assertIs<PollOutcome.NotConfigured>(r.pollOnce())
        r.pollOnce()
        assertEquals(1, api.claims)
        assertEquals(false, r.supported)
        elapsed += 3_600_001
        api.claimError = null
        r.pollOnce()
        assertEquals(true, r.supported)
    }

    @Test fun waitingIsGivenUpWhenTheServerClosedTheRequest() {
        api.offer = offer()
        api.reportError = { if (it.state == "waiting_ecu") http(409, "RECORDING_NOT_OPEN") else null }
        r.pollOnce()
        val run = uuid()
        view = RecordingView(run)
        after(1000)
        api.offer = null
        r.pollOnce()
        assertEquals(listOf(run), stopped)
        assertFalse(r.working)
    }

    @Test fun nothingIsAskedWhileItCouldNotBeCarriedOut() {
        ready = false
        r.pollOnce()
        permitted = false; ready = true
        r.pollOnce()
        scope = null to null; permitted = true
        r.pollOnce()
        assertEquals(0, api.claims)
    }
}
