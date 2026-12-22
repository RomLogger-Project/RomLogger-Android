package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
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
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.WireDisplayReportRequest
import io.github.zawa356.romlogger.core.sync.WireStatusResult
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Display delivery v1 (S12) against a disposable RomRaiderServer: request (Server service function) ->
 * claim -> held / switched on the device -> report -> result lookup on the Server. Synthetic data only.
 * Skipped unless ROMLOGGER_LIVE_SERVER_URL / _ADMIN_CMD / _PY_CMD are set and ROMLOGGER_LIVE_CONTRACT=s12.
 */
class LiveDisplayDeliveryE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val pyCmd = System.getenv("ROMLOGGER_LIVE_PY_CMD")
    private val files = mutableListOf<File>()
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it() } }; files.forEach { it.delete() } }

    private fun tmp(p: String) = File.createTempFile(p, ".db").also { it.delete(); files += it }
    private fun db(f: File) = JdbcSqlDriver(f.path).also { d -> closers += { d.close() } }

    /** Calls product_v1.display with a planner of this one synthetic vehicle, as the admin API and MCP do. */
    private inner class DisplayAdmin(private val vehicleId: String) {
        private val py = LiveAdmin(pyCmd!!, url!!)
        private fun call(function: String, kwargs: String): JsonObject = py.json("-c", """
import json, sys
from uuid import UUID
from product_v1 import display
from product_v1.principal import Principal
p = Principal("s12-synthetic-test", frozenset({"reader", "planner"}), frozenset({UUID(sys.argv[1])}))
print(json.dumps(getattr(display, sys.argv[2])(p, sys.argv[1], **json.loads(sys.argv[3]))))
""", vehicleId, function, kwargs)

        fun request(kwargs: String): String {
            val r = call("request_display_change", kwargs)
            assertEquals("true", r.s("accepted"), "$r")
            assertEquals("false", r.s("applied"), "$r")
            return r.s("display_request_id")
        }
        fun status(id: String): JsonObject = call("get_display_status", """{"display_request_id":"$id"}""")
        fun outcome(id: String): Pair<String, String?> = status(id)["request"]!!.jsonObject.let {
            it.s("outcome") to it["reason"]!!.jsonPrimitive.contentOrNull
        }
        fun shown(id: String): String = status(id)["last_reported_display"]!!.jsonObject.s("preset_id")
    }

    /** Loses the answer of the next report after the Server stored it. */
    private class LossyApi(private val real: AgentApi) : AgentApi by real {
        var loseNext = false
        val reportIds = mutableListOf<String>()
        override fun reportDisplay(body: WireDisplayReportRequest): ApiResult<WireStatusResult> {
            reportIds += body.reportId
            val r = real.reportDisplay(body)
            return if (loseNext) { loseNext = false; ApiResult.NetworkError("synthetic: answer lost") } else r
        }
    }

    private inner class Device(val dev: LiveAdmin.Device) {
        val clock = MutableClock(System.currentTimeMillis())
        val settings = { AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val api = LossyApi(OkHttpAgentApi({ url }, { dev.token }))
        val spool = SqliteSpool(db(tmp("s12-spool")), clock)
        val engine = SyncEngine(spool, api, settings, MemTokenStore(dev.token), clock, UuidGenerator)
        val ticker = ManualTicker(clock.now)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val factory = ProfileRevisionFactory(UuidGenerator, clock)
        val fp = "romlogger-standard-parameters-v1"
        val testSession = RemoteTestSession(true, clock::nowMs,
            { session.snapshot.value.let { if (it.loggerState == LoggerState.LOGGING) it.runId else null } })
        val journal = CommandJournal(db(tmp("s12-journal")), clock)
        @Volatile var failBindings = false
        val rt = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, testSession, journal, session, spool,
            MeasurementPlanTranslator(StandardParameterCatalog), factory, { fp }, ::bindings,
            { dev.deviceId to dev.vehicleId }, { false }, RemoteContractFeatures.M3)
        val processor = RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
            mapOf(RemoteActions.APPLY_MEASUREMENT_PLAN to rt.handler), DefaultLocalSafetyGate({ false }, { false }, { false }),
            { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, rt.observedRevisionIds()) } },
            enabled = { rt.remoteTrafficAllowed() }, features = RemoteContractFeatures.M3)

        /** Synthetic vehicle speed; null = no speed known. */
        var speedKmh: Double? = null
        var selected = "standard"
        private val displayFile = tmp("s12-display")
        lateinit var display: RemoteDisplayPresetReceiver
        init { bootDisplay() }

        /** New receiver on the same store = process restart. */
        fun bootDisplay() {
            display = RemoteDisplayPresetReceiver(api, db(displayFile), clock, UuidGenerator, DisplayReceiverHost(
                scope = { dev.deviceId to dev.vehicleId }, permitted = { true }, stopReason = { null },
                appliedPlan = { rt.handler.currentAppliedPlan() },
                snapshot = {
                    val s = session.snapshot.value
                    val id = StandardParameters.VEHICLE_SPEED.parameterId
                    s.copy(latest = (s.latest - id) + (speedKmh?.let {
                        mapOf(id to LatestValue(ParamValue(id, it), ChannelKind.ECU, Provenance.SYNTHETIC, clock.now))
                    } ?: emptyMap()))
                },
                selectedPresetId = { selected }, selectPreset = { selected = it; true }))
        }

        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
            check(!failBindings) { "synthetic: source not available" }
            val ecu = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
            return listOf(SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ecu, p.ecuTargetHz)))
        }

        fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }
        fun drain() { repeat(200) { if (engine.runOnce() != SyncCycleResult.PROGRESS) return } }
        fun watch(seconds: Int) = repeat(seconds) { tick(1_000); display.tick() }
        fun pollPlan(): PollOutcome.Processed {
            repeat(15) {
                (processor.pollOnce() as? PollOutcome.Processed)?.let { return it }
                tick(500); drain()
            }
            error("plan command not delivered")
        }
        /** Run, segment, profile revision and segment start: what a display-only change must not touch. */
        fun measurement() = session.snapshot.value.let { listOf(it.runId, it.segmentId, it.profileRevisionId, it.segmentStartedAtMs) }
    }

    @Test fun displayDeliveryUpToTheResultLookup() {
        assumeTrue("SKIP: needs ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD/_PY_CMD and ROMLOGGER_LIVE_CONTRACT=s12",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank() && !pyCmd.isNullOrBlank() && System.getenv("ROMLOGGER_LIVE_CONTRACT") == "s12")
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("S12 synthetic display vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")
        val server = DisplayAdmin(dev.vehicleId)
        val d = Device(dev)
        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val first = d.factory.create(std, d.fp)
        d.session.start(first, d.bindings(std, first)); d.tick(2_000); d.drain()
        d.testSession.enableByOwner()
        assertEquals(201, admin.putCapabilities(dev, d.clock.now))
        val before = d.measurement()

        // Display only: held while the state is unknown, then while moving; switched after standing still.
        val custom = server.request("""{"name":"S12 display","widgets":[{"parameterId":"ecu.boost","style":"ANALOG"},{"parameterId":"ecu.coolant_temp"}]}""")
        assertEquals("waiting_for_device", server.outcome(custom).first)
        d.display.tick(); d.display.pollOnce()
        assertEquals("held" to "stop_state_unknown", server.outcome(custom))
        assertEquals("standard", server.shown(custom), "the old display is still the one shown")
        d.speedKmh = 40.0; d.watch(61); d.display.pollOnce()
        assertEquals("standard", d.selected)
        // The answer to the result is lost: the same report is sent again after a restart.
        d.speedKmh = 0.0
        d.api.loseNext = true
        d.watch(5); d.display.pollOnce()
        assertEquals("remote.$custom", d.selected)
        d.bootDisplay()
        assertEquals("S12 display", d.display.displayed().name, "kept over the restart")
        d.display.pollOnce()
        assertEquals("applied" to null, server.outcome(custom))
        assertEquals("custom", server.shown(custom))
        d.api.reportIds.takeLast(2).let { assertEquals(it[0], it[1], "resent with the same report ID") }
        assertEquals(before, d.measurement(), "a display-only change leaves run, segment and profile alone")
        println("LIVE-S12 display only: held -> applied, resend after lost answer, restart, measurement unchanged")

        // Linked, success: not offered before the plan is verified, then shown.
        val plan = admin.draftAndApprove(dev.vehicleId, "S12: linked", "ecu.engine_speed:5", "ecu.boost:5")
        admin.issue(plan, dev.deviceId)
        val linked = server.request("""{"preset_id":"driving","after_plan_revision_id":"$plan"}""")
        d.display.pollOnce(); d.watch(5)
        assertEquals("waiting_for_measurement", server.outcome(linked).first)
        assertEquals("remote.$custom", d.selected)
        assertEquals(CommandState.VERIFIED, d.pollPlan().state)
        repeat(3) { d.tick(1_000); d.drain(); d.processor.pollOnce() }
        d.watch(5); d.display.pollOnce(); d.watch(1); d.display.pollOnce()
        assertEquals("applied" to null, server.outcome(linked))
        assertEquals("driving", d.selected)
        assertNotEquals(before, d.measurement())
        println("LIVE-S12 linked: waits for the plan, applied after verified")

        // Linked, failure: the measurement change fails, the display request closes, the old display stays.
        val bad = admin.draftAndApprove(dev.vehicleId, "S12: linked failure", "ecu.engine_speed:5", "ecu.throttle:5")
        admin.issue(bad, dev.deviceId)
        val orphan = server.request("""{"preset_id":"standard","after_plan_revision_id":"$bad"}""")
        d.failBindings = true
        val failed = d.pollPlan()
        assertTrue(failed.state != CommandState.VERIFIED, "${failed.state}")
        d.failBindings = false
        repeat(3) { d.tick(1_000); d.drain(); d.processor.pollOnce() }
        d.watch(5); d.display.pollOnce(); d.watch(1)
        assertEquals("cancelled" to "measurement_not_applied", server.outcome(orphan))
        assertEquals("driving", d.selected)
        println("LIVE-S12 linked failure (${failed.state}): request closed, display kept")

        // Expired while held: the device says so, the old display stays.
        if (d.session.snapshot.value.loggerState != LoggerState.LOGGING) {
            val again = d.factory.create(std, d.fp)
            d.session.start(again, d.bindings(std, again)); d.tick(1_000)
        }
        d.speedKmh = null
        val late = server.request("""{"preset_id":"standard","expires_in_seconds":600}""")
        d.display.tick(); d.display.pollOnce()
        assertEquals("held" to "stop_state_unknown", server.outcome(late))
        d.tick(600_000); d.speedKmh = 0.0; d.watch(5); d.display.pollOnce()
        assertEquals("expired" to "expired_while_held", server.outcome(late))
        assertEquals("driving", d.selected)
        println("LIVE-S12 expired while held: display kept")
    }
}
