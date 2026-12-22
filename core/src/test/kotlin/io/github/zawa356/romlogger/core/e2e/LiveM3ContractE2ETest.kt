package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.LoggerState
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
import io.github.zawa356.romlogger.core.remote.ActiveConfiguration
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.CommandState
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.MeasurementProfileSwitcher
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteContractFeatures
import io.github.zawa356.romlogger.core.remote.RemoteFlags
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.remote.SuspendAiChangesHandler
import io.github.zawa356.romlogger.core.remote.SwitchRecovery
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Wire v1.3 (RomRaiderServer PR #147, M3) against a disposable Server started from that branch:
 * #146 explicit null / applied plan + approved scope following a new plan, #145 multi-revision
 * report with ECU+GNSS+IMU and GNSS-only plans (quality observed), #144 operator resolve-unknown
 * with local user acknowledgement. Product wiring (PRODUCTION flags + owner test session).
 * Skipped unless ROMLOGGER_LIVE_SERVER_URL / _ADMIN_CMD / _SQL_CMD are set and ROMLOGGER_LIVE_CONTRACT=m3.
 */
class LiveM3ContractE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val sql = System.getenv("ROMLOGGER_LIVE_SQL_CMD")?.let { LiveSql(it) }
    private val files = mutableListOf<File>()
    private val closers = mutableListOf<() -> Unit>()

    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it() } }; files.forEach { it.delete() } }

    private fun tmp(p: String) = File.createTempFile(p, ".db").also { it.delete(); files += it }
    private fun log(msg: String) = println("LIVE-M3 $msg")

    class ProcessDeath : Error("simulated process death during apply")

    private inner class Device(val admin: LiveAdmin, val dev: LiveAdmin.Device) {
        val clock = MutableClock(System.currentTimeMillis())
        /** S13: false = no network (the assignment stays the same). */
        @Volatile var online = true
        val settings = { AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId) }
        val api = OkHttpAgentApi({ if (online) url else "http://127.0.0.1:9" }, { dev.token })
        val spool = SqliteSpool(JdbcSqlDriver(tmp("m3-spool").path).also { d -> closers += { d.close() } }, clock)
        private val tokens = MemTokenStore(dev.token)
        val engine = SyncEngine(spool, AgentApiFactory { api }, { ConnectionScopes.current(settings(), tokens, requireTokenBinding = false) },
            clock, UuidGenerator, requireTokenBinding = false, requiredProfiles = { processor.profilesAwaitedByResults(it) })
        val ticker = ManualTicker(clock.now)
        val session = SessionManager(spool, clock, UuidGenerator, settings).also { s -> closers += { s.close() } }
        val factory = ProfileRevisionFactory(UuidGenerator, clock)
        val fp = "romlogger-standard-parameters-v1"
        val journalFile = tmp("m3-journal")
        @Volatile var die = false
        val testSession = RemoteTestSession(true, clock::nowMs,
            { session.snapshot.value.let { if (it.loggerState == LoggerState.LOGGING) it.runId else null } })
        lateinit var rt: RemotePlanRuntime
        lateinit var processor: RemoteCommandProcessor

        fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
            if (die) throw ProcessDeath()
            fun ids(c: ChannelKind) = rev.parameters.filter { it.channel == c }.map { it.parameterId }
            return buildList {
                if (ids(ChannelKind.ECU).isNotEmpty()) add(SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ids(ChannelKind.ECU), p.ecuTargetHz)))
                if (p.gnssEnabled) add(SourceBinding(MockGnssSource(ticker), AcquisitionRequest(ids(ChannelKind.GNSS), p.gnssHz)))
                if (p.imuEnabled) add(SourceBinding(MockImuSource(ticker), AcquisitionRequest(ids(ChannelKind.IMU), p.imuHz)))
            }
        }

        /** New journal handle = process restart. */
        fun boot(switchReadiness: ((MeasurementProfile) -> String?)? = null, recovery: SwitchRecovery? = null) {
            val journal = CommandJournal(JdbcSqlDriver(journalFile.path).also { d -> closers += { d.close() } }, clock)
            rt = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, testSession, journal, session, spool,
                MeasurementPlanTranslator(StandardParameterCatalog), factory, { fp }, ::bindings,
                { dev.deviceId to dev.vehicleId }, { false }, RemoteContractFeatures.M3,
                switchReadiness = switchReadiness, recovery = recovery)
            val rf = RemoteFlags(journal)
            processor = RemoteCommandProcessor(api, journal, settings, clock, UuidGenerator,
                mapOf(RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(rf), RemoteActions.APPLY_MEASUREMENT_PLAN to rt.handler),
                DefaultLocalSafetyGate({ false }, { false }, { rf.aiChangesSuspended }),
                { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, rt.observedRevisionIds()) } },
                enabled = { rt.remoteTrafficAllowed() }, features = RemoteContractFeatures.M3)
        }

        fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }
        fun drain() { repeat(200) { val r = engine.runOnce(); if (r != SyncCycleResult.PROGRESS) return } }
        /** Poll until a lease is processed (pending reports / alignment settle first). */
        fun pollUntilProcessed(max: Int = 15): PollOutcome {
            var last: PollOutcome = PollOutcome.NoCommand
            repeat(max) {
                last = processor.pollOnce()
                if (last is PollOutcome.Processed || last is PollOutcome.Duplicate) return last
                tick(500); drain()
            }
            return last
        }
        fun reportDeliveries(): List<String> = JdbcSqlDriver(journalFile.path).use { j ->
            j.query("SELECT DISTINCT delivery FROM remote_reports", emptyList()) { it.string("delivery") }
        }
        fun settle() { repeat(6) { tick(1_000); drain(); processor.pollOnce() } }
    }

    private fun stage(st: JsonObject?, key: String): String = when (val v = st?.get(key)) {
        null -> "-"; is JsonObject -> v["state"]!!.jsonPrimitive.content; else -> v.jsonPrimitive.content
    }

    @Test fun wireV13ContractWithProductWiring() {
        assumeTrue("SKIP: needs ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD and ROMLOGGER_LIVE_CONTRACT=m3",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank() && sql != null && System.getenv("ROMLOGGER_LIVE_CONTRACT") == "m3")
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("S5 synthetic M3 vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")
        val d = Device(admin, dev); d.boot()
        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val first = d.factory.create(std, d.fp)
        d.session.start(first, d.bindings(std, first)); d.tick(2_000); d.drain()
        assertEquals(201, admin.putCapabilities(dev, d.clock.now))
        d.testSession.enableByOwner()

        // #146: explicit null accepted by the v1.3 Server (422 would fail here), first apply delivered.
        val pA = admin.draftAndApprove(dev.vehicleId, "S5 M3: ECU+GNSS+IMU", "ecu.engine_speed:5", "ecu.boost:5",
            "gnss.latitude:1", "gnss.longitude:1", "imu.accel_x:20")
        admin.issue(pA, dev.deviceId)
        val rA = assertIs<PollOutcome.Processed>(d.pollUntilProcessed())
        assertEquals(CommandState.VERIFIED, rA.state, rA.reason)
        d.settle(); d.tick(3_000); d.drain(); d.processor.pollOnce()
        val qA = admin.stages(pA)!!["quality"] as JsonObject
        assertEquals("verified", stage(admin.stages(pA), "application"))
        assertEquals("observed", qA.s("state"), "$qA")
        assertEquals(3, (qA["observed_profile_revision_ids"] as JsonArray).size, "$qA")
        log("#145 ECU+GNSS+IMU: application=verified quality=$qA")

        // Applied plan in its own field: not redelivered.
        assertEquals(PollOutcome.NoCommand, d.processor.pollOnce())

        // #145 GNSS-only plan (sensor-only allowed with v1.3): reported with the derived GNSS revision only.
        val pB = admin.draftAndApprove(dev.vehicleId, "S5 M3: GNSS only", "gnss.latitude:1", "gnss.longitude:1", "gnss.speed:1")
        admin.issue(pB, dev.deviceId)
        val rB = assertIs<PollOutcome.Processed>(d.pollUntilProcessed())
        assertEquals(CommandState.VERIFIED, rB.state, rB.reason)
        d.settle(); d.tick(3_000); d.drain(); d.processor.pollOnce()
        val qB = admin.stages(pB)!!["quality"] as JsonObject
        assertEquals("observed", qB.s("state"), "$qB")
        log("#145 GNSS-only: quality=$qB")

        // #144: process death during apply -> unknown; operator resolve-unknown + local acknowledgement -> new command delivered.
        val pC = admin.draftAndApprove(dev.vehicleId, "S5 M3: restart", "ecu.engine_speed:5", "ecu.throttle:5")
        val cmdC = admin.issue(pC, dev.deviceId)
        d.die = true
        runCatching { d.pollUntilProcessed() }
        d.die = false
        d.boot()
        d.processor.reconcile()
        assertEquals("unknown", stage(admin.stages(pC), "application"))
        val cmdId = ((admin.show(pC)["commands"] as JsonArray).last().jsonObject).s("command_id")
        admin.plan("resolve-unknown", "--command-id", cmdId, "--as", "failed", "--reason", "S5 synthetic: device state checked", "--device-state-checked")
        assertTrue(d.processor.acknowledgeUnknownByUser(cmdId))
        val before = d.session.snapshot.value.profileRevisionId
        val pD = admin.draftAndApprove(dev.vehicleId, "S5 M3: after resolve", "ecu.engine_speed:5", "ecu.coolant_temp:5")
        admin.issue(pD, dev.deviceId)
        val rD = assertIs<PollOutcome.Processed>(d.pollUntilProcessed())
        assertEquals(CommandState.VERIFIED, rD.state, rD.reason)
        assertNotEquals(before, d.session.snapshot.value.profileRevisionId)
        assertEquals("failed", stage(admin.stages(pC), "application"), "resolved, never verified")
        log("#144 unknown -> resolve-unknown(failed) + local ack -> next command verified; issue=$cmdC")

        // P1-2 (#146): plan E approved while D runs, apply NOT issued, device unchanged. A suspend on E's
        // scope must reach the device: reconcile re-sent each poll, claim current = approved E, applied = D.
        d.settle()
        val pE = admin.draftAndApprove(dev.vehicleId, "S5 M3: suspend scope", "ecu.engine_speed:5", "ecu.boost:5")
        val t0 = System.currentTimeMillis()
        val suspendId = sql!!.query("""INSERT INTO v1_command_requests(command_id,vehicle_id,device_id,task_id,
            plan_revision_id,approval_scope_id,action,issued_at,expires_at)
            SELECT gen_random_uuid(), p.vehicle_id, '${dev.deviceId}', p.task_id, p.plan_revision_id,
                   d.approval_scope_id, 'suspend_ai_changes', now()-interval '1 second', now()+interval '10 minutes'
            FROM v1_measurement_plans p JOIN v1_plan_decisions d ON d.plan_revision_id=p.plan_revision_id
            WHERE p.plan_revision_id='$pE' AND d.approval_scope_id IS NOT NULL RETURNING command_id""").trim().lines().first()
        var got: PollOutcome = PollOutcome.NoCommand
        for (i in 0 until 10) {   // 2 s fast-poll cadence in the product; here back-to-back polls
            got = d.processor.pollOnce()
            if (got is PollOutcome.Processed) break
            d.tick(500); d.drain()
        }
        val ms = System.currentTimeMillis() - t0
        val ps = assertIs<PollOutcome.Processed>(got, "suspend for approved-but-unissued plan E not delivered: $got")
        assertEquals(suspendId, ps.commandId)
        assertEquals(CommandState.VERIFIED, ps.state, ps.reason)
        assertTrue(ms < 10_000, "suspend delivery took $ms ms")
        log("P1-2 suspend on approved plan E delivered while D still applied: ${ms} ms")
    }

    /** S13: the Server takes the result of a failed, undone switch after an outage, with remote changes turned off. */
    @Test fun undoneSwitchIsReportedAfterAnOutageAndPermissionOff() {
        assumeTrue("SKIP: needs ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD and ROMLOGGER_LIVE_CONTRACT=m3",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank() && System.getenv("ROMLOGGER_LIVE_CONTRACT") == "m3")
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("S13 synthetic recovery vehicle")
        admin.plan("simulated-device", "--device-id", dev.deviceId, "--on")
        val d = Device(admin, dev)
        var fail = true
        d.boot(switchReadiness = { if (fail) { d.online = false; "ecu_init_failed" } else null }, recovery = object : SwitchRecovery {
            override fun refusal(failure: String): String? = null
            override fun bindings(previous: ActiveConfiguration) = d.bindings(previous.profile, previous.revision)
            override fun awaitRestored(previous: ActiveConfiguration): String? = null
        })
        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val first = d.factory.create(std, d.fp)
        d.session.start(first, d.bindings(std, first)); d.tick(2_000); d.drain()
        assertEquals(201, admin.putCapabilities(dev, d.clock.now))
        d.testSession.enableByOwner()
        val p = admin.draftAndApprove(dev.vehicleId, "S13: undone switch", "ecu.engine_speed:5", "ecu.boost:5")
        admin.issue(p, dev.deviceId)
        val r = assertIs<PollOutcome.Processed>(d.pollUntilProcessed())
        assertEquals(CommandState.FAILED to "verification_failed:ecu_init_failed;previous_restored", r.state to r.reason)
        assertEquals(first.profileRevisionId, d.session.snapshot.value.profileRevisionId)
        assertEquals("received", stage(admin.stages(p), "application"), "the outage began during the switch")
        repeat(25) { d.processor.pollOnce() }
        d.testSession.end()
        d.online = true
        d.settle()
        assertEquals("failed", stage(admin.stages(p), "application"))
        assertTrue("previous_restored" in admin.show(p).toString(), "the Server keeps the reason")
        assertTrue(!d.processor.hasPendingResults())
        assertEquals(listOf("SENT"), d.reportDeliveries(), "the profile that read nothing was registered, no report was given up")
        // The device is settled again: a later request is delivered and verified.
        fail = false
        d.testSession.enableByOwner()
        val next = admin.draftAndApprove(dev.vehicleId, "S13: next change", "ecu.engine_speed:5", "ecu.throttle:5")
        admin.issue(next, dev.deviceId)
        val rn = assertIs<PollOutcome.Processed>(d.pollUntilProcessed())
        assertEquals(CommandState.VERIFIED, rn.state, rn.reason)
        log("S13 undone switch: failed;previous_restored delivered while OFF, next change verified")
    }
}
