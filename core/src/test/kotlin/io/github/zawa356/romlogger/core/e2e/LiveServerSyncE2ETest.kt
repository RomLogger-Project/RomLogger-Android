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
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.GnssUploadGate
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.WireBatchRequest
import io.github.zawa356.romlogger.core.sync.WireMapper
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * S4-A3: sync/assignment/auth/GNSS-OFF/#36 behaviour against a REAL disposable RomRaiderServer
 * (b2c46fc, PostgreSQL 16, loopback). Skipped unless ROMLOGGER_LIVE_SERVER_URL and
 * ROMLOGGER_LIVE_ADMIN_CMD are set (docs/testing/scripts/live-server-up.sh). Each scenario
 * uses fresh synthetic vehicles/devices created with the Server's own admin CLI.
 */
class LiveServerSyncE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val files = mutableListOf<File>()
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private val sessions = mutableListOf<SessionManager>()
    private val clock = MutableClock(System.currentTimeMillis())
    private val ticker = ManualTicker(clock.now)
    private val factory = ProfileRevisionFactory(UuidGenerator, clock)

    @AfterTest fun cleanup() {
        sessions.forEach { runCatching { it.close() } }
        drivers.forEach { runCatching { it.close() } }
        files.forEach { it.delete() }
    }

    private fun dbPath() = File.createTempFile("s4a3-sync", ".db").also { it.delete(); files += it }.path
    private fun spool(path: String) = SqliteSpool(JdbcSqlDriver(path).also { drivers += it }, clock)
    private fun settings(d: LiveAdmin.Device, base: String = url!!) = AppSettings(serverBaseUrl = base, deviceId = d.deviceId, vehicleId = d.vehicleId)
    private fun engine(sp: SqliteSpool, d: LiveAdmin.Device, base: () -> String = { url!! }, gnss: GnssUploadGate = GnssUploadGate(true, sp)) =
        SyncEngine(sp, OkHttpAgentApi(base, { d.token }), { settings(d, base()) }, MemTokenStore(d.token), clock, UuidGenerator, gnssGate = gnss)

    private fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now) }

    /** One synthetic run (mock ECU + GNSS + IMU) recorded under [d]'s assignment. Returns the run id. */
    private fun record(sp: SqliteSpool, d: LiveAdmin.Device, ms: Long = 2_000): String {
        ticker.advanceTo(clock.now) // idle time (e.g. skipped backoff) produces no samples
        val s = SessionManager(sp, clock, UuidGenerator, { settings(d) }).also { sessions += it }
        val p = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val rev = factory.create(p, "romlogger-standard-parameters-v1")
        fun ids(c: ChannelKind) = rev.parameters.filter { it.channel == c }.map { it.parameterId }
        s.start(rev, listOf(
            SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ids(ChannelKind.ECU), p.ecuTargetHz)),
            SourceBinding(MockGnssSource(ticker), AcquisitionRequest(ids(ChannelKind.GNSS), p.gnssHz)),
            SourceBinding(MockImuSource(ticker), AcquisitionRequest(ids(ChannelKind.IMU), p.imuHz))))
        tick(ms); s.flush()
        val run = s.snapshot.value.runId!!
        s.stop(); s.close()
        return run
    }

    private fun drain(e: SyncEngine): Pair<SyncCycleResult, Int> {
        var backoffs = 0
        var last = SyncCycleResult.NOTHING_TO_DO
        for (i in 0 until 300) {
            last = e.runOnce()
            if (last == SyncCycleResult.NOTHING_TO_DO || last == SyncCycleResult.BLOCKED) break
            if (last == SyncCycleResult.BACKING_OFF) { backoffs++; clock.advance(10 * 60_000) }
        }
        return last to backoffs
    }

    private fun states(sp: SqliteSpool, run: String) = sp.records(run, 100_000, -1).groupingBy { sp.stateOf(it.recordId) }.eachCount()

    private fun log(msg: String) = println("LIVE-SYNC $msg")

    @Test fun syncAuthAssignmentGnssOffAndPermanentConflict() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD not set (docs/progress/S4-A3-server-e2e.md)",
            !url.isNullOrBlank() && !adminCmd.isNullOrBlank())
        val admin = LiveAdmin(adminCmd!!, url!!)
        val a = admin.newDevice("S4-A3 synthetic sync A")
        val b = admin.newDevice("S4-A3 synthetic sync B")

        // 1. offline -> restart -> resend -> ACK; sequences; Server count.
        val pathA = dbPath()
        var spA = spool(pathA)
        val run1 = record(spA, a)
        val off = engine(spA, a, { "http://127.0.0.1:9" })
        repeat(3) { off.runOnce(); clock.advance(10 * 60_000) }
        assertEquals(0L, spA.count(SyncState.ACKED))
        drivers.last().close(); spA = spool(pathA) // process restart
        val (r1, _) = drain(engine(spA, a))
        assertEquals(SyncCycleResult.NOTHING_TO_DO, r1)
        val local1 = spA.records(run1, 100_000, -1)
        assertEquals<Map<SyncState?, Int>>(mapOf(SyncState.ACKED to local1.size), states(spA, run1))
        assertEquals((0L until local1.size).toList(), local1.map { it.sequence }.sorted(), "contiguous run-wide sequence")
        val obs1 = local1.filter { it.kind == RecordKind.OBSERVATION }
        val server1 = admin.recent(a).second.filter { it.s("run_id") == run1 }
        assertEquals(obs1.size, server1.size)
        assertEquals(obs1.map { it.recordId }.toSet(), server1.map { it.s("record_id") }.toSet())
        val pairs = server1.map { it.s("sensor_kind") to it.s("source_kind") }.toSet()
        assertEquals(setOf("ecu" to "synthetic", "gnss" to "synthetic", "imu" to "synthetic"), pairs)
        log("1 offline x3 ACK=0 -> restart -> ACK all: local=${local1.size} (obs=${obs1.size}) server obs=${server1.size} pairs=$pairs")

        // 2. duplicate re-send (lost ACK): committed, duplicate only.
        val apiA = OkHttpAgentApi({ url }, { a.token })
        val wire = local1.take(100).map { assertIs<WireMapper.Mapping.Mapped>(WireMapper.toWire(it)).record }
        val dup = assertIs<ApiResult.Ok<io.github.zawa356.romlogger.core.sync.WireBatchResponse>>(apiA.postBatch(WireBatchRequest(batchId = UuidGenerator.newId(), deviceId = a.deviceId,
            vehicleId = a.vehicleId, runId = run1, records = wire)))
        val body = dup.body
        assertEquals(Triple("committed", 0, wire.size), Triple(body.status, body.insertedCount, body.duplicateCount))
        assertEquals(obs1.size, admin.recent(a).second.count { it.s("run_id") == run1 }, "no duplicate rows")
        log("2 re-send ${wire.size} records: inserted=0 duplicate=${body.duplicateCount}")

        // 3. definition first: an observation before its profile is registered is refused, data kept, then sent.
        val run2 = record(spA, a)
        val first = spA.records(run2, 100_000, -1).first { it.kind == RecordKind.OBSERVATION }
        val early = apiA.postBatch(WireBatchRequest(batchId = UuidGenerator.newId(), deviceId = a.deviceId, vehicleId = a.vehicleId,
            runId = run2, records = listOf(assertIs<WireMapper.Mapping.Mapped>(WireMapper.toWire(first)).record)))
        val err = assertIs<ApiResult.HttpError>(early)
        assertEquals(422 to "UNKNOWN_PROFILE_REVISION", err.httpStatus to err.error?.error?.code)
        assertEquals(SyncState.PENDING, spA.stateOf(first.recordId))
        assertEquals(SyncCycleResult.NOTHING_TO_DO, drain(engine(spA, a)).first)
        assertEquals(setOf(SyncState.ACKED), states(spA, run2).keys)
        log("3 observation before profile: 422 UNKNOWN_PROFILE_REVISION, kept PENDING; after registration all ACKed")

        // 4. reassignment: a run recorded under A is never sent with B's credentials; B's own run is.
        val run3 = record(spA, a)
        val run4 = record(spA, b)
        val eB = engine(spA, b)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, drain(eB).first)
        assertEquals(setOf(SyncState.PENDING), states(spA, run3).keys, "A's unacknowledged run kept, not sent to B")
        assertEquals(setOf(SyncState.ACKED), states(spA, run4).keys)
        val bRuns = admin.recent(b).second.map { it.s("run_id") }.toSet()
        assertEquals(setOf(run4), bRuns)
        assertTrue(admin.recent(a).second.none { it.s("run_id") == run3 || it.s("run_id") == run4 })
        // back to A: the held run goes to A.
        assertEquals(SyncCycleResult.NOTHING_TO_DO, drain(engine(spA, a)).first)
        assertEquals(setOf(SyncState.ACKED), states(spA, run3).keys)
        log("4 reassignment: A-run held PENDING under B, B-run ACKed to B only; back on A the held run ACKed to A")

        // 5. #36 permanent 409: B holds a copy of A's run_id -> RUN_CONFLICT; isolated, B's other run unaffected.
        val spC = spool(dbPath())
        val rev = ProfileRevision(UuidGenerator.newId(), "s4a3-conflict", 1, "romlogger-standard-parameters-v1",
            listOf(StandardParameters.ENGINE_SPEED), clock.now)
        spC.saveProfileRevision(rev)
        fun fakeRun(runId: String, n: Int): List<StoredRecord> {
            val seg = UuidGenerator.newId()
            spC.saveRun(RunInfo(runId, clock.now, null, b.deviceId, b.vehicleId))
            spC.saveSegment(SegmentInfo(seg, runId, rev.profileRevisionId, clock.now))
            return List(n) { i ->
                StoredRecord(UuidGenerator.newId(), runId, seg, i.toLong(), RecordKind.OBSERVATION, ChannelKind.ECU, Provenance.SYNTHETIC,
                    clock.now + i, rev.profileRevisionId, listOf(ParamValue("ecu.engine_speed", 1000.0 + i)), eligibility = SyncEligibility.SENDABLE)
            }.also { spC.append(it) }
        }
        val conflicting = fakeRun(run1, 5)
        val okRun = UuidGenerator.newId()
        fakeRun(okRun, 5)
        val eC = engine(spC, b)
        val (rc, backoffs) = drain(eC)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, rc)
        assertEquals(0, backoffs, "no backoff loop")
        assertEquals(setOf(SyncState.ACKED), states(spC, okRun).keys)
        assertTrue(conflicting.all { spC.stateOf(it.recordId) == SyncState.QUARANTINED })
        assertEquals(5, spC.records(run1, 100, -1).size, "isolated records kept")
        val ra = admin.recent(a)
        assertEquals(obs1.size, ra.second.count { it.s("run_id") == run1 }, "A's run untouched on the Server (${ra.first}, ${ra.second.size}, ${ra.second.map { it.s("run_id") }.toSet()}, run1=$run1)")
        log("5 RUN_CONFLICT: 5 records quarantined (kept), other run ACKed, backoffs=$backoffs, quarantined=${eC.status.value.quarantined}")

        // 6. GNSS upload OFF: GNSS stays local; ECU/IMU are sent.
        val spD = spool(dbPath())
        val gate = GnssUploadGate(false, spD)
        val run6 = record(spD, b)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, drain(engine(spD, b, gnss = gate)).first)
        val rows6 = admin.recent(b).second.filter { it.s("run_id") == run6 }
        val kinds6 = rows6.map { it.s("sensor_kind") }.toSet()
        assertEquals(setOf("ecu", "imu"), kinds6)
        val gnssLocal = spD.records(run6, 100_000, -1).filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.GNSS }
        assertTrue(gnssLocal.isNotEmpty() && gnssLocal.all { spD.stateOf(it.recordId) == SyncState.LOCAL_ONLY })
        log("6 GNSS OFF: server kinds=$kinds6, local GNSS=${gnssLocal.size} LOCAL_ONLY")

        // 7. revoke B: 401 -> AUTH_FAILED, data kept, nothing more stored.
        admin.revoke(b.deviceId)
        val run7 = record(spD, b)
        val e7 = engine(spD, b, gnss = gate)
        assertEquals(SyncCycleResult.BLOCKED, e7.runOnce())
        assertEquals(SyncPhase.AUTH_FAILED, e7.status.value.phase)
        assertTrue(states(spD, run7).keys.none { it == SyncState.ACKED })
        assertEquals(401, admin.recent(b).first)
        log("7 revoked B: AUTH_FAILED, run kept (${states(spD, run7)}), Server 401")
    }
}
