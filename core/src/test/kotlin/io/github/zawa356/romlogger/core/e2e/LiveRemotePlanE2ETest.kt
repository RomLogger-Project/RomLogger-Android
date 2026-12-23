package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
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
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.remote.ApplyMeasurementPlanHandler
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.CommandState
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.MeasurementProfileSwitcher
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.ReconcileOutcome
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigApplier
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteFlags
import io.github.zawa356.romlogger.core.remote.SessionProfileSwitcher
import io.github.zawa356.romlogger.core.remote.SuspendAiChangesHandler
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S4-A3: measurement plan change, simulated device, against a REAL disposable RomRaiderServer
 * (b2c46fc) started with `LIVE_SIMULATED_PLAN_DELIVERY=1 live-server-up.sh` (claim + simulated
 * plan delivery flags ON in that throwaway process only). Skipped unless ROMLOGGER_LIVE_SERVER_URL
 * and ROMLOGGER_LIVE_ADMIN_CMD are set (CI never sets them).
 *
 * The apply handler is enabled HERE ONLY (explicit test flags); product wiring keeps
 * RemoteConfigFlags.PRODUCTION. Synthetic mock sources only; never a vehicle.
 *
 * Draft -> human approval (hash read-back via CLI) -> issue -> claim/lease -> local checks ->
 * switch to a new segment -> reports -> Server-side observation check are separate states and
 * are asserted separately.
 */
class LiveRemotePlanE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val files = mutableListOf<File>()
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() {
        closers.forEach { runCatching { it() } }
        drivers.forEach { runCatching { it.close() } }
        files.forEach { it.delete() }
    }

    private fun tmp(prefix: String) = File.createTempFile(prefix, ".db").also { it.delete(); files += it }

    class ProcessDeath : Error("simulated process death during apply")

    /** Lets the test kill the "process" inside apply (journal already at `applying`). */
    private class DyingSwitcher(val delegate: MeasurementProfileSwitcher) : MeasurementProfileSwitcher by delegate {
        @Volatile var die = false
        var switches = 0
        override fun switchTo(profile: MeasurementProfile, revision: ProfileRevision): Boolean {
            if (die) throw ProcessDeath()
            switches++
            return delegate.switchTo(profile, revision)
        }
    }

    private inner class SimDevice(val admin: LiveAdmin, val dev: LiveAdmin.Device, val flags: RemoteConfigFlags) {
        val clock = MutableClock(System.currentTimeMillis())
        var baseUrl: String = url!!
        val settings = { AppSettings(serverBaseUrl = baseUrl, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val api = OkHttpAgentApi({ baseUrl }, { dev.token })
        val spoolDriver = JdbcSqlDriver(tmp("s4a3-spool").path).also { drivers += it }
        val spool = SqliteSpool(spoolDriver, clock)
        val engine = SyncEngine(spool, api, settings, MemTokenStore(dev.token), clock, UuidGenerator)
        val ticker = ManualTicker(clock.now)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val factory = ProfileRevisionFactory(UuidGenerator, clock)
        val fp = "romlogger-standard-parameters-v1"
        val switcher = DyingSwitcher(SessionProfileSwitcher(session, spool, ::bindings))
        val applier = RemoteConfigApplier(factory, { fp }, switcher)
        val journalFile = tmp("s4a3-journal")
        var userStopped = false
        var processor = newProcessor()

        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
            fun ids(c: ChannelKind) = rev.parameters.filter { it.channel == c }.map { it.parameterId }
            return buildList {
                if (ids(ChannelKind.ECU).isNotEmpty()) add(SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ids(ChannelKind.ECU), p.ecuTargetHz)))
                if (p.gnssEnabled) add(SourceBinding(MockGnssSource(ticker), AcquisitionRequest(ids(ChannelKind.GNSS), p.gnssHz)))
                if (p.imuEnabled) add(SourceBinding(MockImuSource(ticker), AcquisitionRequest(ids(ChannelKind.IMU), p.imuHz)))
            }
        }

        /** A new processor over the same journal file = process restart. */
        fun newProcessor(): RemoteCommandProcessor {
            val d = JdbcSqlDriver(journalFile.path).also { drivers += it }
            val journal = CommandJournal(d, clock)
            val rf = RemoteFlags(journal)
            val apply = ApplyMeasurementPlanHandler(flags, journal,
                translator = MeasurementPlanTranslator(StandardParameterCatalog), applier = applier,
                switcher = switcher, scope = { dev.deviceId to dev.vehicleId })
            return RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
                mapOf(RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(rf), RemoteActions.APPLY_MEASUREMENT_PLAN to apply),
                DefaultLocalSafetyGate({ false }, { userStopped }, { rf.aiChangesSuspended }),
                { LocalRemoteState(session.snapshot.value.runId, session.snapshot.value.profileRevisionId) })
        }

        fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }

        fun drain(): SyncCycleResult {
            var last = SyncCycleResult.NOTHING_TO_DO
            repeat(200) {
                last = engine.runOnce()
                if (last == SyncCycleResult.NOTHING_TO_DO || last == SyncCycleResult.BLOCKED) return last
                if (last == SyncCycleResult.BACKING_OFF) return last
            }
            return last
        }

        fun startLogging() {
            val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
            val rev = factory.create(std, fp)
            session.start(rev, bindings(std, rev))
        }

        fun activeRevisionId() = session.snapshot.value.profileRevisionId
        fun pendingCount() = spool.stats().pendingRecords
    }

    private fun stage(stages: JsonObject?, key: String): String = when (val v = stages?.get(key)) {
        null -> "-"
        is JsonObject -> v["state"]!!.jsonPrimitive.content
        else -> v.jsonPrimitive.content
    }

    private fun log(msg: String) = println("LIVE-PLAN $msg")

    @Test fun approvedPlanIsDeliveredAppliedAndObservedOnSimulatedDeviceOnly() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD not set (docs/progress/S4-A3-server-e2e.md)",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank())
        val admin = LiveAdmin(adminCmd!!, url!!)

        // ---- A. production flags on a simulated device: the Server's label is not trusted.
        val prodDev = admin.newDevice("S4-A3 synthetic (production flags)")
        admin.plan("simulated-device", "--device-id", prodDev.deviceId, "--on")
        val prod = SimDevice(admin, prodDev, RemoteConfigFlags.PRODUCTION)
        prod.startLogging(); prod.tick(1_000); prod.drain() // a plan is handed out only while ECU values of the run arrive (recording start v1 §3)
        assertEquals(201, admin.putCapabilities(prodDev, prod.clock.now))
        assertIs<ReconcileOutcome.Ok>(prod.processor.reconcile())
        val p0 = admin.draftAndApprove(prodDev.vehicleId, "S4-A3 synthetic: production flags", "ecu.engine_speed:5")
        admin.issue(p0, prodDev.deviceId)
        val r0 = assertIs<PollOutcome.Processed>(prod.processor.pollOnce())
        assertEquals(CommandState.REJECTED to "unsupported_action", r0.state to r0.reason)
        assertEquals(0, prod.switcher.switches)
        assertEquals("rejected", stage(admin.stages(p0), "application"))
        log("A production flags: lease delivered by simulated Server, Android rejected unsupported_action, no switch")

        // ---- B. explicit isolated-test flags.
        val dev = admin.newDevice("S4-A3 synthetic plan vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")
        val d = SimDevice(admin, dev, RemoteConfigFlags(applyMeasurementPlan = true))
        d.startLogging(); d.tick(3_000)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, d.drain())
        assertEquals(0, d.pendingCount())
        assertEquals(201, admin.putCapabilities(dev, d.clock.now))
        assertEquals(ReconcileOutcome.Ok("1", "aligned", "no_outstanding_execution"), d.processor.reconcile())
        assertEquals(PollOutcome.NoCommand, d.processor.pollOnce())

        // B1 draft only / approved only: nothing is delivered.
        val p1 = admin.draft(dev.vehicleId, "S4-A3 synthetic: ECU subset", "ecu.engine_speed:5", "ecu.boost:5", "ecu.throttle:5")
        assertEquals(PollOutcome.NoCommand, d.processor.pollOnce())
        admin.approve(p1)
        assertEquals(PollOutcome.NoCommand, d.processor.pollOnce())
        assertEquals("approved", (admin.show(p1)["approval"] as JsonObject).s("state"))
        admin.issue(p1, dev.deviceId)
        assertEquals("pending", stage(admin.stages(p1), "delivery"))
        log("B1 draft/approved without issue: claim returned none; issued -> delivery=pending")

        // B2 apply while logging; a few old-segment samples are still unacknowledged.
        d.tick(1_000)
        val oldRev = d.activeRevisionId()!!
        val pendingOld = d.pendingCount()
        assertTrue(pendingOld > 0)
        val r1 = assertIs<PollOutcome.Processed>(d.processor.pollOnce())
        assertEquals(CommandState.VERIFIED to null, r1.state to r1.reason)
        val newRev = d.activeRevisionId()!!
        assertNotEquals(oldRev, newRev)
        // Server has the command at `applying`: the applied report waits until the new profile is registered.
        assertEquals("applying", stage(admin.stages(p1), "application"))
        // Network loss: nothing is acknowledged, nothing is dropped (old and new segment).
        d.baseUrl = "http://127.0.0.1:9"
        d.tick(2_000)
        repeat(3) { d.engine.runOnce(); d.clock.advance(1_000); d.ticker.advanceTo(d.clock.now) }
        val pendingOffline = d.pendingCount()
        assertTrue(pendingOffline > pendingOld)
        d.baseUrl = url
        d.clock.advance(10 * 60_000); d.ticker.advanceTo(d.clock.now) // past the engine backoff
        assertEquals(SyncCycleResult.NOTHING_TO_DO, d.drain())
        assertEquals(0, d.pendingCount())
        assertIs<PollOutcome>(d.processor.pollOnce()) // flushes applied_unverified + verified (profile now registered)
        assertEquals("verified", stage(admin.stages(p1), "application"))
        assertEquals("delivered", stage(admin.stages(p1), "delivery"))
        d.tick(3_000)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, d.drain())
        val st1 = admin.stages(p1)!!
        val q1 = st1["quality"] as JsonObject
        assertEquals("observed", q1.s("state"), "$q1")
        assertEquals(newRev, q1.s("observed_profile_revision_id"))
        assertEquals("true", q1["synthetic"]!!.jsonPrimitive.content)
        val (code, rows) = admin.recent(dev)
        assertEquals(200, code)
        val newRows = rows.filter { it.s("profile_revision_id") == newRev }
        assertTrue(newRows.isNotEmpty() && newRows.all { it.s("source_kind") == "synthetic" && it.s("sensor_kind") == "ecu" })
        log("B2 applied: new revision, offline pending=$pendingOffline kept then all ACKed; Server stages=$st1")

        // B3 the same plan again: the Server does not redeliver an applied plan (claim reports it as current).
        assertEquals(PollOutcome.NoCommand, d.processor.pollOnce())

        // B4 ECU+GNSS plan: applied on the device; the Server cannot tie GNSS to the reported (ECU) profile.
        val p2 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: ECU+GNSS", "ecu.engine_speed:5", "gnss.latitude:1", "gnss.longitude:1", "gnss.speed:1")
        admin.issue(p2, dev.deviceId)
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(d.processor.pollOnce()).state)
        d.tick(2_000); d.drain(); d.processor.pollOnce(); d.tick(3_000); d.drain()
        val q2 = admin.stages(p2)!!["quality"] as JsonObject
        assertEquals("verified", stage(admin.stages(p2), "application"))
        assertEquals("unverifiable", q2.s("state"), "$q2")
        log("B4 mixed ECU+GNSS: application=verified, quality=$q2 (contract gap, see BLOCKED-1)")

        // B5 unit mismatch in the approved plan: rejected, previous settings kept.
        assertEquals(201, admin.putCapabilities(dev, d.clock.now, mapOf("ecu.boost" to "psi")))
        val p3 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: unit mismatch", "ecu.engine_speed:5", "ecu.boost:5")
        admin.issue(p3, dev.deviceId)
        val before3 = d.activeRevisionId()
        val r3 = assertIs<PollOutcome.Processed>(d.processor.pollOnce())
        assertEquals(CommandState.REJECTED to "plan_rejected:unit_mismatch", r3.state to r3.reason)
        assertEquals(before3, d.activeRevisionId())
        assertEquals("rejected", stage(admin.stages(p3), "application"))
        assertEquals(201, admin.putCapabilities(dev, d.clock.now + 1))

        // B6 local safety gate (user stopped): rejected, unchanged.
        val p4 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: user stop", "ecu.engine_speed:5", "ecu.coolant_temp:5")
        admin.issue(p4, dev.deviceId)
        d.userStopped = true
        val r4 = assertIs<PollOutcome.Processed>(d.processor.pollOnce())
        assertEquals(CommandState.REJECTED to "local_safety_gate:logging_stopped_by_user", r4.state to r4.reason)
        d.userStopped = false
        assertEquals(before3, d.activeRevisionId())

        // B7 expired by the device clock: not applied.
        val p5 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: expiry", "ecu.engine_speed:5", "ecu.maf:5")
        admin.issue(p5, dev.deviceId, expiresIn = 120)
        d.clock.advance(5 * 60_000); d.ticker.advanceTo(d.clock.now)
        val r5 = assertIs<PollOutcome.Processed>(d.processor.pollOnce())
        assertEquals(CommandState.EXPIRED, r5.state)
        assertEquals(before3, d.activeRevisionId())
        assertEquals("expired", stage(admin.stages(p5), "application"))
        log("B5-B7 unit mismatch / user stop / expiry: rejected,rejected,expired; active revision unchanged")

        // B8 process death during apply -> after restart `unknown`, never re-executed.
        val p6 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: restart", "ecu.engine_speed:5", "ecu.afr:5")
        admin.issue(p6, dev.deviceId)
        d.switcher.die = true
        assertFailsWith<ProcessDeath> { d.processor.pollOnce() }
        d.switcher.die = false
        val switchesBefore = d.switcher.switches
        d.processor = d.newProcessor() // restart
        assertIs<ReconcileOutcome.Ok>(d.processor.reconcile())
        assertEquals("unknown", stage(admin.stages(p6), "application"))
        assertEquals(PollOutcome.NotAligned("action_required"), d.processor.pollOnce())
        val p7 = admin.draftAndApprove(dev.vehicleId, "S4-A3 synthetic: after unknown", "ecu.engine_speed:5")
        admin.issue(p7, dev.deviceId)
        assertEquals(PollOutcome.NotAligned("action_required"), d.processor.pollOnce(), "S5: no claim while an outcome is unknown (Server also withholds)")
        assertEquals(switchesBefore, d.switcher.switches)
        assertEquals(before3, d.activeRevisionId())
        log("B8 restart during apply: application=unknown, no re-execution, device takes no lease while not aligned")

        // C. a non-simulated device cannot even be issued a plan.
        val real = admin.newDevice("S4-A3 synthetic non-simulated", vehicleId = dev.vehicleId)
        val e = assertFailsWith<LiveAdmin.CliError> { admin.issue(p7, real.deviceId) }
        assertEquals("conflict", e.code)
        log("C non-simulated device: issue refused (${e.code})")

        // Data: nothing dropped locally, sequences unique per run.
        val run = d.session.snapshot.value.runId!!
        val recs = d.spool.records(run, 100_000, -1)
        assertEquals(recs.size, recs.map { it.sequence }.toSet().size)
        assertTrue(recs.none { d.spool.stateOf(it.recordId) == SyncState.QUARANTINED })
        log("data: run records=${recs.size}, quarantined=0")
    }
}
