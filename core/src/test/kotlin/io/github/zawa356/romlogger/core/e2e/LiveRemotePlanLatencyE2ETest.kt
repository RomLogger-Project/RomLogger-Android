package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.ExecutorTicker
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.MockGnssSource
import io.github.zawa356.romlogger.core.acquisition.MockImuSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.CommandState
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteFlags
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemotePollScheduler
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.remote.SuspendAiChangesHandler
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S5 addendum: response time "approval confirmed & deliverable -> recording with the new
 * profile" against a disposable real Server (isolated PG16, synthetic device, wall clock).
 *
 * The device side is the PRODUCT wiring: [RemotePlanRuntime] with RemoteConfigFlags.PRODUCTION
 * and an owner-enabled [RemoteTestSession] (the build allowance is passed explicitly here; the
 * product constant stays false). A loop like BackgroundCycle polls claim every 2 s
 * ([RemotePollScheduler], remote before telemetry) and drains telemetry; mock sources tick on
 * real time. Skipped without ROMLOGGER_LIVE_SERVER_URL / _ADMIN_CMD (see S4-A3 procedure).
 */
class LiveRemotePlanLatencyE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val rounds = System.getenv("ROMLOGGER_LIVE_LATENCY_ROUNDS")?.toIntOrNull() ?: 6
    /** `m3` = wire v1.3 (Server PR #147); default legacy (Server main). */
    private val features = if (System.getenv("ROMLOGGER_LIVE_CONTRACT") == "m3")
        io.github.zawa356.romlogger.core.remote.RemoteContractFeatures.M3 else io.github.zawa356.romlogger.core.remote.RemoteContractFeatures.LEGACY
    private val files = mutableListOf<File>()
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it() } }; files.forEach { it.delete() } }

    private fun tmp(p: String) = File.createTempFile(p, ".db").also { it.delete(); files += it }

    private fun log(msg: String) = println("LIVE-LATENCY $msg")

    private fun stage(st: JsonObject?, key: String): String = when (val v = st?.get(key)) {
        null -> "-"
        is JsonObject -> v["state"]!!.jsonPrimitive.content
        else -> v.jsonPrimitive.content
    }

    @Test fun approvedPlanIsRecordingWithinTenSeconds() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD not set", !url.isNullOrBlank() && !adminCmd.isNullOrBlank())
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("S5 synthetic latency vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")

        val clock = SystemClock
        val settings = { AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val api = OkHttpAgentApi({ url }, { dev.token })
        val spoolDriver = JdbcSqlDriver(tmp("s5-spool").path).also { d -> closers += { d.close() } }
        val spool = SqliteSpool(spoolDriver, clock)
        val engine = SyncEngine(spool, api, settings, MemTokenStore(dev.token), clock, UuidGenerator)
        val exec = Executors.newScheduledThreadPool(2).also { e -> closers += { e.shutdownNow() } }
        val ticker = ExecutorTicker(exec, clock)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val factory = ProfileRevisionFactory(UuidGenerator, clock)
        val fp = "romlogger-standard-parameters-v1"
        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
            fun ids(c: ChannelKind) = rev.parameters.filter { it.channel == c }.map { it.parameterId }
            return buildList {
                if (ids(ChannelKind.ECU).isNotEmpty()) add(SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ids(ChannelKind.ECU), p.ecuTargetHz)))
                if (p.gnssEnabled) add(SourceBinding(MockGnssSource(ticker), AcquisitionRequest(ids(ChannelKind.GNSS), p.gnssHz)))
                if (p.imuEnabled) add(SourceBinding(MockImuSource(ticker), AcquisitionRequest(ids(ChannelKind.IMU), p.imuHz)))
            }
        }
        val journal = CommandJournal(JdbcSqlDriver(tmp("s5-journal").path).also { d -> closers += { d.close() } }, clock)
        val testSession = RemoteTestSession(buildAllowed = true, nowMs = clock::nowMs,
            currentRunId = { session.snapshot.value.let { if (it.loggerState == LoggerState.LOGGING) it.runId else null } })
        val rt = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, testSession, journal, session, spool,
            MeasurementPlanTranslator(StandardParameterCatalog), factory, { fp }, ::bindings,
            { dev.deviceId to dev.vehicleId }, measuredSourcesBound = { false }, features = features)
        val rf = RemoteFlags(journal)
        val processor = RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
            mapOf(RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(rf), RemoteActions.APPLY_MEASUREMENT_PLAN to rt.handler),
            DefaultLocalSafetyGate({ false }, { false }, { rf.aiChangesSuspended }),
            { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, rt.observedRevisionIds()) } },
            enabled = { rt.remoteTrafficAllowed() }, features = features)
        log("contract=${if (features.appliedPlanRevisionInClaim) "m3" else "legacy"}")

        // Product default: nothing is sent before the owner enables the session.
        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val first = factory.create(std, fp)
        session.start(first, bindings(std, first))
        assertTrue(processor.pollOnce() is PollOutcome.NotConfigured)
        Thread.sleep(1_500)
        assertTrue(admin.putCapabilities(dev, clock.nowMs()) == 201)
        assertTrue(testSession.enableByOwner() is RemoteTestSession.EnableResult.Enabled)

        // Service-loop equivalent of MeasurementService (2 s) + BackgroundCycle (remote first when fast).
        val running = AtomicBoolean(true)
        val lastOutcome = AtomicReference<Pair<Long, PollOutcome>?>(null)
        val outcomes = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, PollOutcome>>()
        val loop = Thread {
            val sched = RemotePollScheduler()
            while (running.get()) {
                val now = clock.nowMs()
                val fast = session.snapshot.value.loggerState == LoggerState.LOGGING && rt.remoteTrafficAllowed()
                if (sched.due(now, fast)) {
                    val o = runCatching { processor.pollOnce() }.getOrNull()
                    sched.onPolled(now, o)
                    if (o != null) { val e = clock.nowMs() to o; outcomes += e; lastOutcome.set(e) }
                }
                repeat(20) { if (engine.runOnce() != SyncCycleResult.PROGRESS) return@repeat }
                Thread.sleep(2_000)
            }
        }.apply { isDaemon = true; start() }
        closers += { running.set(false); loop.join(10_000) }

        val plans = listOf(
            listOf("ecu.engine_speed:5", "ecu.boost:5"),
            listOf("ecu.engine_speed:5", "ecu.throttle:5", "gnss.latitude:1", "gnss.longitude:1"),
            listOf("ecu.engine_speed:5", "ecu.coolant_temp:5", "imu.accel_x:20", "imu.accel_y:20"),
        )
        val rows = ArrayList<String>()
        val totals = ArrayList<Long>()
        repeat(rounds) { i ->
            val params = plans[i % plans.size]
            val planId = admin.draftAndApprove(dev.vehicleId, "S5 synthetic latency round ${i + 1}", *params.toTypedArray())
            val before = session.snapshot.value.profileRevisionId
            admin.issue(planId, dev.deviceId)
            val t0 = clock.nowMs() // approval confirmed and deliverable (CLI returned)
            var tVerified = -1L
            var newRev: String? = null
            val deadline = t0 + 30_000
            while (clock.nowMs() < deadline) {
                val o = outcomes.firstOrNull { it.first >= t0 && it.second is PollOutcome.Processed }
                if (o != null) {
                    val p = o.second as PollOutcome.Processed
                    assertEquals(CommandState.VERIFIED, p.state, "round ${i + 1}: ${p.reason}")
                    tVerified = o.first
                    newRev = session.snapshot.value.profileRevisionId
                    break
                }
                Thread.sleep(50)
            }
            assertTrue(tVerified > 0 && newRev != null && newRev != before, "round ${i + 1}: not applied within 30 s")
            // First observation recorded under the new revision (spool, device time).
            var tFirst = -1L
            while (clock.nowMs() < deadline && tFirst < 0) {
                session.flush()
                val run = session.snapshot.value.runId!!
                tFirst = spool.records(run, 1_000_000, -1)
                    .filter { it.kind == RecordKind.OBSERVATION && it.profileRevisionId == newRev }
                    .minOfOrNull { it.capturedAtMs } ?: -1L
                if (tFirst < 0) Thread.sleep(50)
            }
            // Server-visible: application verified (report path; waits for profile registration).
            var tServer = -1L
            while (clock.nowMs() < deadline + 30_000 && tServer < 0) {
                if (stage(admin.stages(planId), "application") == "verified") tServer = clock.nowMs() else Thread.sleep(500)
            }
            val total = tFirst - t0
            totals += total
            val row = "round=${i + 1} params=${params.size} issue->verified=${tVerified - t0}ms issue->first_new_record=${total}ms " +
                "issue->server_verified<=${if (tServer > 0) tServer - t0 else -1}ms (CLI polling ~0.5-1 s resolution)"
            rows += row; log(row)
            Thread.sleep(3_000)
        }
        running.set(false); loop.join(10_000)
        session.flush()
        val run = session.snapshot.value.runId!!
        val recs = spool.records(run, 1_000_000, -1)
        assertEquals(recs.size, recs.map { it.sequence }.toSet().size, "sequence unique")
        assertTrue(recs.none { spool.stateOf(it.recordId) == SyncState.QUARANTINED })
        val sorted = totals.sorted()
        log("summary rounds=${totals.size} min=${sorted.first()}ms median=${sorted[sorted.size / 2]}ms max=${sorted.last()}ms target<=10000ms")
        assertTrue(sorted.last() <= 10_000, "approval -> new-profile recording exceeded 10 s: $rows")
    }
}
