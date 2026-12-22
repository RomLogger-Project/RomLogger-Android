package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.capability.CapabilitySync
import io.github.zawa356.romlogger.core.capability.CapabilitySyncResult
import io.github.zawa356.romlogger.core.capability.CapabilityViews
import io.github.zawa356.romlogger.core.capability.EcuCapabilityObserver
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteContractFeatures
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.KLineSetting
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S11-A acceptance against a disposable REAL Server: nothing here registers a capability snapshot
 * except the product's own [CapabilitySync]. From an empty vehicle: the app syncs what it can
 * measure -> the AI (the functions behind the M3.1 MCP tools) lists it and requests a change -> the
 * device applies it in the same run -> the Server reports every requested item as observed.
 *
 * Same wiring as AppGraph / DailyVehicleFeature for the synthetic SSM source (that code itself runs in the
 * emulator, docs/testing/scripts/adb-capability-e2e.sh). Needs live-server-up.sh with
 * LIVE_SIMULATED_PLAN_DELIVERY=1 and a Server with M3.1; skipped without ROMLOGGER_LIVE_MEASURE_CMD.
 */
class LiveCapabilitySyncE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val sqlCmd = System.getenv("ROMLOGGER_LIVE_SQL_CMD")
    private val measureCmd = System.getenv("ROMLOGGER_LIVE_MEASURE_CMD")
    private val clock = SystemClock
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it() } }; io.cancel() }

    private fun db(): JdbcSqlDriver {
        val f = File.createTempFile("s11", ".db").also { it.delete() }
        return JdbcSqlDriver(f.path).also { d -> closers += { d.close(); f.delete() } }
    }

    private fun ai(vararg args: String): JsonObject {
        val p = ProcessBuilder(measureCmd!!.split(" ") + args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "measure ${args.first()} failed" }
        return Json.parseToJsonElement(out).jsonObject
    }

    /** ECU items the AI is offered: id -> availability. */
    private fun offered(vehicleId: String): Map<String, String> = ai("list", vehicleId)["parameters"]!!.jsonArray.map { it.jsonObject }
        .filter { it.s("sensor_kind") == "ecu" }.associate { it.s("parameter_id") to it.s("availability") }

    private fun snapshots(vehicleId: String) =
        LiveSql(sqlCmd!!).query("SELECT count(*) FROM v1_capability_snapshots WHERE vehicle_id='$vehicleId'").trim().toInt()

    private fun requireServer() = assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD/_SQL_CMD/_MEASURE_CMD not set",
        listOf(url, adminCmd, sqlCmd, measureCmd).none { it.isNullOrBlank() })

    private fun scopeOf(d: LiveAdmin.Device, base: String = url!!) =
        ConnectionScope(base, d.token, d.deviceId, d.vehicleId, ConnectionScopes.originOf(base))

    private fun import(edit: (String) -> String = { it }): ProductCatalog =
        assertIs<ImportResult.Imported>(DefinitionCatalogStore(InMemoryDefinitionFiles(), clock)
            .import("synthetic", edit(SyntheticProductDefinition.bytes().decodeToString()).toByteArray(), synthetic = true)).catalog

    private fun waitFor(what: String, seconds: Int = 40, condition: () -> Boolean) {
        val end = clock.nowMs() + seconds * 1000L
        while (!condition()) { check(clock.nowMs() < end) { "timed out: $what" }; Thread.sleep(300) }
    }

    @Test fun anEmptyServerLearnsTheItemsAndTheAiChangesTheRunningMeasurement() {
        requireServer()
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("s11-capability-synthetic")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on") // the owner's one-time permission
        assertEquals(0, snapshots(dev.vehicleId))
        assertTrue(offered(dev.vehicleId).isEmpty(), "an empty Server offers no ECU item")

        val scope = scopeOf(dev)
        val settings = { AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val appDb = db()
        val spool = SqliteSpool(appDb, clock)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val cat = import()
        val revisions = ProfileRevisionFactory(UuidGenerator, clock, cat.vocabulary())
        val observer = EcuCapabilityObserver()
        val inner = SyntheticSsmEcu.transportFactory(clock, KLineSetting()) { ms -> if (ms > 0) Thread.sleep(ms) }
        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
            val ids = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
            val src = SsmEcuSource({ AllowlistedSsmTransport(inner.open()) }, cat.bind(ids, null).addresses, io, clock,
                SsmEcuSourceConfig(), Provenance.SYNTHETIC, rebindAfterInit = { init ->
                    observer.onEcuIdentified("synthetic-ecu", init, cat.summary.fingerprint, synthetic = true)
                    cat.bind(ids, init).addresses
                })
            return listOf(SourceBinding(src, AcquisitionRequest(ids, p.ecuTargetHz)))
        }
        val features = RemoteContractFeatures.M3
        val journal = CommandJournal(appDb, clock)
        val api = OkHttpAgentApi({ url }, { dev.token })
        val remote = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, RemoteTestSession(false, clock::nowMs, { null }), journal, session, spool,
            MeasurementPlanTranslator(cat.vocabulary()), revisions, { cat.summary.fingerprint }, ::bindings, { dev.deviceId to dev.vehicleId },
            measuredSourcesBound = { true }, features = features, sensorOnlyPlansAllowed = false, ownerPermission = { true })
        val processor = RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
            mapOf(RemoteActions.APPLY_MEASUREMENT_PLAN to remote.handler), DefaultLocalSafetyGate({ false }, { false }, { false }),
            { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, remote.observedRevisionIds()) } },
            enabled = { remote.remoteTrafficAllowed() }, features = features)
        val engine = SyncEngine(spool, OkHttpAgentApi.factory(), { scope }, clock, UuidGenerator)
        val capability = CapabilitySync(appDb, { scope }, OkHttpAgentApi.factory(),
            { key -> CapabilityViews.of(cat, observer.current(key, cat.summary.fingerprint)) }, "s11-live", clock, UuidGenerator)

        observer.beginRun(scope.registrationKey)
        val preset = BuiltInProfiles.byId(BuiltInProfiles.VEHICLE_FIRST)!!
        val first = revisions.create(preset, cat.summary.fingerprint)
        session.start(first, bindings(preset, first))
        val run = session.snapshot.value.runId!!
        val on = AtomicBoolean(true)
        val loop = Thread { // MeasurementService loop + BackgroundCycle
            while (on.get()) {
                runCatching { processor.pollOnce() }
                engine.runOnce()
                capability.runOnce()
                Thread.sleep(1_000)
            }
        }.apply { isDaemon = true; start() }
        closers += { on.set(false); loop.join(10_000) }

        waitFor("the AI is offered the connected ECU's items") { offered(dev.vehicleId).values.any { it == "possibly_supported" } }
        val items = offered(dev.vehicleId)
        println("LIVE-CAPABILITY offered=$items")
        assertTrue(items.values.none { it == "verified_readable" }, "synthetic reads are not evidence")
        val before = first.parameters.map { it.parameterId }.toSet()
        // The AI picks from the list only: items not measured so far.
        val wanted = items.filter { it.value == "possibly_supported" && it.key !in before }.keys.sorted().take(3)
        assertEquals(3, wanted.size)
        val req = ai("request", dev.vehicleId, "S11 synthetic change", *wanted.map { "$it:2" }.toTypedArray())
        assertEquals("true", req.s("accepted"), "$req")
        waitFor("every requested item observed", 60) { ai("status", dev.vehicleId, req.s("plan_revision_id")).s("outcome") == "observed_synthetic" }
        println("LIVE-CAPABILITY requested=$wanted outcome=observed_synthetic")

        val now = session.snapshot.value
        assertEquals(LoggerState.LOGGING to run, now.loggerState to now.runId, "same run")
        assertNotEquals(first.profileRevisionId, now.profileRevisionId, "new segment")
        session.flush()
        val read = spool.records(run, 1_000_000, -1).filter { it.kind == RecordKind.OBSERVATION && it.profileRevisionId == now.profileRevisionId }
            .flatMap { r -> r.values.filter { it.value != null }.map { it.parameterId } }.toSet()
        assertEquals(wanted.toSet(), read)
        val n = snapshots(dev.vehicleId)
        Thread.sleep(4_000)
        assertEquals(n, snapshots(dev.vehicleId), "unchanged content is not sent again")
        assertTrue(n <= 2, "definition only, then the connected ECU: $n")
    }

    @Test fun lateRegistrationOutageDefinitionChangeAndReassignment() {
        requireServer()
        val admin = LiveAdmin(adminCmd!!, url!!)
        val a = admin.newDevice("s11-first-assignment")
        val b = admin.newDevice("s11-second-assignment")
        var cat = import()
        var scope: ConnectionScope? = null
        val appDb = db()
        fun sync() = CapabilitySync(appDb, { scope }, OkHttpAgentApi.factory(), { CapabilityViews.of(cat, null) }, "s11-live", clock, UuidGenerator)

        // Definition before registration, then a first attempt during an outage (nothing listens on port 9).
        assertEquals(CapabilitySyncResult.NOTHING, sync().runOnce())
        scope = scopeOf(a, "http://127.0.0.1:9")
        assertEquals(CapabilitySyncResult.RETRY_LATER, sync().runOnce())
        scope = scopeOf(a)
        assertEquals(CapabilitySyncResult.SENT, sync().runOnce())
        assertEquals("defined", offered(a.vehicleId)["ecu.engine_speed"])
        assertEquals(CapabilitySyncResult.UP_TO_DATE, sync().runOnce(), "also after an app restart")
        assertEquals(1, snapshots(a.vehicleId))

        // Another definition without this item: the Server no longer offers it as measurable.
        cat = import { it.replace("name=\"Engine Speed\"", "name=\"Other\"") }
        assertEquals(CapabilitySyncResult.SENT, sync().runOnce())
        assertEquals("unsupported", offered(a.vehicleId)["ecu.engine_speed"])
        assertEquals("validation_failed", ai("request", a.vehicleId, "S11 unsupported item", "ecu.engine_speed:2").s("reason"))

        // Re-registration: only the new assignment gets the snapshot, the old one stays as it was.
        scope = scopeOf(b)
        assertEquals(CapabilitySyncResult.SENT, sync().runOnce())
        assertEquals(listOf(2, 1), listOf(snapshots(a.vehicleId), snapshots(b.vehicleId)))
    }
}
