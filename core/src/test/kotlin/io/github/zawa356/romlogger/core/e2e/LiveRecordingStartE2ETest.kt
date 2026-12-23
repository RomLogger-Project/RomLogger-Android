package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.UserStop
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.CommandState
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteContractFeatures
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.remote.display.DisplayReceiverHost
import io.github.zawa356.romlogger.core.remote.display.RemoteDisplayPresetReceiver
import io.github.zawa356.romlogger.core.remote.recording.RecordingHost
import io.github.zawa356.romlogger.core.remote.recording.RecordingStartReceiver
import io.github.zawa356.romlogger.core.remote.recording.RecordingView
import io.github.zawa356.romlogger.core.remote.recording.StartAttempt
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.LoggerStateReason
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.StatusReporter
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.WireDisplayReportRequest
import io.github.zawa356.romlogger.core.sync.WireRecordingReportRequest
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

/**
 * Recording start v1 against a disposable RomRaiderServer (#177): request (Server service function) -> claim ->
 * recording started on the device -> report -> result lookup, with the waiting plan and the display while
 * nothing is recorded. The service that waits on the phone is imitated here. Synthetic data only.
 * Skipped unless ROMLOGGER_LIVE_SERVER_URL / _ADMIN_CMD / _PY_CMD are set and ROMLOGGER_LIVE_CONTRACT=recording.
 */
class LiveRecordingStartE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val pyCmd = System.getenv("ROMLOGGER_LIVE_PY_CMD")
    private val files = mutableListOf<File>()
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it() } }; files.forEach { it.delete() } }

    private fun db(p: String) = File.createTempFile(p, ".db").let { f ->
        f.delete(); files += f
        JdbcSqlDriver(f.path).also { d -> closers += { d.close() } }
    }

    /** The Server's service functions with a planner of this one synthetic vehicle, as MCP calls them. */
    private inner class Requests(private val vehicleId: String) {
        private val py = LiveAdmin(pyCmd!!, url!!)
        private fun call(function: String, kwargs: String): JsonObject = py.json("-c", """
import importlib, json, sys
from uuid import UUID
from product_v1.principal import Principal
p = Principal("recording-synthetic-test", frozenset({"reader", "planner"}), frozenset({UUID(sys.argv[1])}))
module, name = sys.argv[2].rsplit(".", 1)
print(json.dumps(getattr(importlib.import_module("product_v1." + module), name)(p, sys.argv[1], **json.loads(sys.argv[3])), default=str))
""", vehicleId, function, kwargs)

        private fun accepted(r: JsonObject): JsonObject { assertEquals("true", r.s("accepted"), "$r"); return r }
        fun start(kwargs: String = "{}"): String = accepted(call("recording.service.request_recording_start", kwargs)).s("recording_request_id")
        fun status(id: String): JsonObject = call("recording.service.get_recording_status", """{"recording_request_id":"$id"}""")
        fun request(id: String): JsonObject = status(id)["request"]!!.jsonObject
        fun outcome(id: String) = request(id).let { it.s("outcome") to it["reason"]!!.jsonPrimitive.contentOrNull }
        fun recordingState(id: String): String = status(id)["device"]!!.jsonObject.s("recording_state")
        fun plan(vararg items: String): JsonObject = accepted(call("measurement.direct.request_measurement_change",
            """{"purpose":"synthetic: asked for while stopped","parameters":[${items.joinToString(",") { """{"parameter_id":"$it","rate_hz":5}""" }}]}"""))
        fun display(presetId: String): String = accepted(call("display.request_display_change", """{"preset_id":"$presetId"}""")).s("display_request_id")
        fun displayOutcome(id: String): String = call("display.get_display_status", """{"display_request_id":"$id"}""")["request"]!!.jsonObject.s("outcome")
    }

    private class LossyApi(private val real: AgentApi) : AgentApi by real {
        var loseNext = false
        val reports = mutableListOf<Pair<WireRecordingReportRequest, ApiResult<WireStatusResult>>>()
        override fun reportRecording(req: WireRecordingReportRequest): ApiResult<WireStatusResult> {
            val r = real.reportRecording(req)
            reports += req to r
            return if (loseNext) { loseNext = false; ApiResult.NetworkError("synthetic: answer lost") } else r
        }
    }

    private inner class Phone(val dev: LiveAdmin.Device) {
        val clock = MutableClock(System.currentTimeMillis())
        val settings = { AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val api = LossyApi(OkHttpAgentApi({ url }, { dev.token }))
        val spool = SqliteSpool(db("rec-spool"), clock)
        val engine = SyncEngine(spool, api, settings, MemTokenStore(dev.token), clock, UuidGenerator)
        val ticker = ManualTicker(clock.now)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val factory = ProfileRevisionFactory(UuidGenerator, clock)
        val fp = "romlogger-standard-parameters-v1"
        val logging get() = session.snapshot.value.loggerState == LoggerState.LOGGING
        val userStop = UserStop(null, {}, { clock.now }, { 0L }, { 1 })
        var starts = 0
        var selected = "standard"
        val journal = CommandJournal(db("rec-journal"), clock)
        val rt = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, RemoteTestSession(false, clock::nowMs, { null }), journal, session, spool,
            MeasurementPlanTranslator(StandardParameterCatalog), factory, { fp }, ::bindings,
            { dev.deviceId to dev.vehicleId }, { false }, RemoteContractFeatures.M3, ownerPermission = { true })
        val processor = RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
            mapOf(RemoteActions.APPLY_MEASUREMENT_PLAN to rt.handler), DefaultLocalSafetyGate({ false }, { userStop.active }, { false }),
            { session.snapshot.value.let { LocalRemoteState(if (logging) it.runId else null, it.profileRevisionId, rt.observedRevisionIds()) } },
            enabled = { rt.remoteTrafficAllowed() }, features = RemoteContractFeatures.M3, mayClaim = { logging })
        val display = RemoteDisplayPresetReceiver(api, db("rec-display"), clock, UuidGenerator, DisplayReceiverHost(
            scope = { dev.deviceId to dev.vehicleId }, permitted = { true }, stopReason = { null },
            appliedPlan = { rt.handler.currentAppliedPlan() }, snapshot = { session.snapshot.value },
            selectedPresetId = { selected }, selectPreset = { selected = it; true }, waiting = { true }))
        val receiver = RecordingStartReceiver(api, db("rec-requests"), clock, { clock.now }, UuidGenerator, RecordingHost(
            scope = { dev.deviceId to dev.vehicleId }, permitted = { true }, aiSuspended = { false }, ready = { true }, view = ::view,
            userStoppedAtMs = { userStop.atElapsedMs }, start = { starts++; record(); StartAttempt.Requested },
            stop = { session.stop() }, clearUserStop = { userStop.clear() }))
        private val status = StatusReporter(api, settings, clock, "synthetic") { s ->
            if (receiver.supported == true) LoggerStateReason.of(s, userStop.active, startsByItself = false) else null
        }

        private fun view(): RecordingView {
            val s = session.snapshot.value
            return RecordingView(if (logging) s.runId else null,
                ecuRecorded = logging && session.ecuValuePersisted(s.runId!!, s.profileRevisionId!!))
        }
        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> =
            listOf(SourceBinding(MockEcuSource(ticker), AcquisitionRequest(rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }, p.ecuTargetHz)))
        fun record() {
            val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
            val rev = factory.create(std, fp)
            session.start(rev, bindings(std, rev))
        }
        /** The ECU answers for [ms]. */
        fun ecu(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }
        fun drain() { repeat(200) { if (engine.runOnce() != SyncCycleResult.PROGRESS) return } }
        fun stopByUser() { userStop.stop(); session.stop() }
        fun report() { assertIs<ApiResult.Ok<WireStatusResult>>(status.report(session.snapshot.value, spool.stats())) }
        /** The device's clock goes on with the Server's, so that "after the stop" is the same for both. */
        fun now() { clock.now = maxOf(clock.now + 1, System.currentTimeMillis()) }
    }

    @Test fun recordingStartUpToTheResultLookup() {
        assumeTrue("SKIP: needs ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD/_PY_CMD and ROMLOGGER_LIVE_CONTRACT=recording",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank() && !pyCmd.isNullOrBlank() && System.getenv("ROMLOGGER_LIVE_CONTRACT") == "recording")
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("Synthetic recording vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")
        val server = Requests(dev.vehicleId)
        val p = Phone(dev)
        assertEquals(201, admin.putCapabilities(dev, p.clock.now))
        assertIs<PollOutcome.NoCommand>(p.receiver.pollOnce())
        assertEquals(true, p.receiver.supported)

        // Stopped by the user; a plan and a display are asked for, then the recording.
        p.now(); p.stopByUser()
        p.report()
        val shown = server.display("driving")
        p.display.pollOnce()
        assertEquals("applied", server.displayOutcome(shown), "display 1.3: applied while stopped")
        server.plan("ecu.engine_speed", "ecu.boost")
        p.processor.pollOnce()
        assertTrue(p.journal.openEntries().isEmpty(), "no plan is taken while nothing is recorded")
        val first = server.start()
        assertEquals("waiting_for_device" to null, server.outcome(first))
        assertEquals("stopped_by_user", server.recordingState(first))
        p.now()
        p.receiver.pollOnce()
        assertEquals(1, p.starts)
        val run = p.session.snapshot.value.runId!!
        p.receiver.pollOnce()
        assertEquals("waiting_for_ecu" to null, server.outcome(first))
        assertTrue(p.userStop.active, "the stop ends only once the recording has started")
        p.processor.pollOnce()
        assertTrue(p.journal.openEntries().isEmpty(), "the Server keeps the plan until ECU values arrive")
        // The ECU answers; the answer to `started` is lost once.
        p.ecu(2_000)
        p.api.loseNext = true
        assertIs<PollOutcome.ReportsPending>(p.receiver.pollOnce())
        p.receiver.pollOnce()
        p.api.reports.takeLast(2).let { (a, b) ->
            assertEquals(a.first, b.first)
            assertEquals("already_recorded", (b.second as ApiResult.Ok).body.status)
        }
        p.drain()
        server.request(first).let {
            assertEquals("started", it.s("outcome")); assertEquals(run, it.s("run_id")); assertEquals("true", it.s("data_received"))
        }
        assertFalse(p.userStop.active)
        p.report()
        println("LIVE-REC started after a user stop: waiting_ecu, value stored, lost answer resent, data received")

        // The plan asked for while stopped is applied in this recording.
        var done: PollOutcome.Processed? = null
        repeat(15) {
            if (done == null) done = p.processor.pollOnce() as? PollOutcome.Processed
            p.ecu(500); p.drain()
        }
        assertEquals(CommandState.VERIFIED, done?.state)
        assertEquals(run, p.session.snapshot.value.runId)
        println("LIVE-REC plan asked for while stopped: verified in the same run")

        // Already recording.
        val again = server.start()
        p.receiver.pollOnce()
        assertEquals("started" to "already_recording", server.outcome(again))
        assertEquals(1, p.starts)

        // Asked for before the user stopped.
        val before = server.start()
        Thread.sleep(1_100)
        p.now(); p.stopByUser(); p.now()
        p.receiver.pollOnce()
        assertEquals("rejected" to "stopped_by_user_after_request", server.outcome(before))
        assertEquals(1, p.starts)
        println("LIVE-REC already recording; a request older than the stop is rejected")

        // The ECU never answers: only this run is ended, the stop of the user stays.
        p.clock.advance(5_000) // the synthetic clock stands still while the Server's runs: asked for well after the stop
        val silent = server.start("""{"expires_in_seconds":30}""")
        p.now()
        p.receiver.pollOnce()
        assertEquals(2, p.starts)
        assertTrue(p.logging)
        p.clock.advance(31_000)
        p.receiver.pollOnce()
        assertFalse(p.logging)
        assertTrue(p.userStop.active)
        assertEquals("expired" to "ecu_not_ready", server.outcome(silent))
        assertNull(p.api.reports.firstOrNull { it.second !is ApiResult.Ok }, "every report was accepted")
        println("LIVE-REC expired without an ECU value: its own run ended")
    }
}
