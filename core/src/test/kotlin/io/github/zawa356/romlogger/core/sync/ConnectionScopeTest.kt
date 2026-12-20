package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.TokenStore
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
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review P1 regressions (PR #12): one cycle uses one indivisible target (URL + bound token +
 * assignment); profile registration is bound to that target. Two real HTTP fake servers.
 */
class ConnectionScopeTest {
    private class BoundTokens : TokenStore {
        private var tok: String? = null
        private var org: String? = null
        override fun getToken() = tok
        override fun setToken(token: String?) { tok = token; if (token == null) org = null }
        override fun getTokenOrigin() = org
        override fun setTokenOrigin(origin: String?) { org = origin }
        fun bind(server: FakeAgentServer) { tok = server.token; org = ConnectionScopes.originOf(server.baseUrl) }
    }

    private val a = FakeAgentServer()
    private val b = FakeAgentServer()
    private val clock = MutableClock()
    private val db = JdbcSqlDriver()
    private val spool = SqliteSpool(db, clock)
    private val tokens = BoundTokens()
    private var settings = AppSettings()

    @AfterTest fun close() { a.close(); b.close(); db.close() }

    private fun target(s: FakeAgentServer) = AppSettings(serverBaseUrl = s.baseUrl, deviceId = s.deviceId, vehicleId = s.vehicleId)

    private fun engine(factory: AgentApiFactory = OkHttpAgentApi.factory()) = SyncEngine(
        spool, factory, { ConnectionScopes.current(settings, tokens) }, clock, UuidGenerator,
        SyncConfig(jitterRatio = 0.0), Random(1))

    private fun revision(id: Int) = ProfileRevision("00000000-0000-4000-8000-%012d".format(id), "standard", 1, "fp",
        listOf(StandardParameters.ENGINE_SPEED, StandardParameters.GNSS_LAT), clock.now)

    private var seqs = HashMap<String, Long>()
    private fun run(device: String?, vehicle: String?, rev: ProfileRevision): String {
        val runId = UuidGenerator.newId()
        spool.saveRun(RunInfo(runId, clock.now, null, device, vehicle))
        spool.saveProfileRevision(rev)
        spool.saveSegment(SegmentInfo("seg-$runId".take(4) + UuidGenerator.newId().drop(4), runId, rev.profileRevisionId, clock.now))
        return runId
    }

    private fun ecu(runId: String, rev: ProfileRevision, seg: String? = null): StoredRecord {
        val seq = seqs.getOrDefault(runId, 0L); seqs[runId] = seq + 1
        return StoredRecord(UuidGenerator.newId(), runId, seg ?: segOf(runId), seq, RecordKind.OBSERVATION, ChannelKind.ECU,
            Provenance.SYNTHETIC, clock.now + seq, rev.profileRevisionId,
            listOf(ParamValue(StandardParameters.ENGINE_SPEED.parameterId, 1000.0 + seq)), eligibility = SyncEligibility.SENDABLE)
    }

    private val segs = HashMap<String, String>()
    private fun segOf(runId: String) = segs.getOrPut(runId) {
        db.query("SELECT segment_id FROM segments WHERE run_id = ?", listOf(runId)) { it.string("segment_id") }.single()
    }

    private fun drain(e: SyncEngine) = repeat(50) {
        when (e.runOnce()) {
            SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
            SyncCycleResult.BACKING_OFF -> clock.advance(10 * 60_000)
            SyncCycleResult.PROGRESS -> {}
        }
    }

    private fun profilePuts(s: FakeAgentServer) = s.requests.filter { it.first.contains("/profile-revisions/") }.map { it.first.substringAfterLast('/') }

    @Test fun urlChangeNeverForwardsOldTokenAndTokenUpdateRebinds() {
        val revA = revision(1)
        val runA = run(a.deviceId, a.vehicleId, revA)
        spool.append(listOf(ecu(runA, revA)))
        settings = target(a); tokens.bind(a)
        val e = engine()
        drain(e)
        assertEquals(1, a.records.size)

        // URL (and assignment) changed to B, token still A's: nothing is sent anywhere.
        settings = target(b)
        val runB = run(b.deviceId, b.vehicleId, revA)
        spool.append(listOf(ecu(runB, revA)))
        val aRequests = a.requests.size
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(SyncPhase.NOT_CONFIGURED, e.status.value.phase)
        assertEquals(0, b.requests.size, "old token must never reach the new host")
        assertEquals(aRequests, a.requests.size)

        // Token entered for B: B receives B's run (with B's token, else its auth check would 401).
        tokens.bind(b)
        drain(e)
        assertEquals(1, b.records.size)
        assertEquals(1, a.records.size)
        assertTrue(spool.records(runB).all { spool.stateOf(it.recordId) == SyncState.ACKED })
    }

    @Test fun targetChangeDuringRequestIsNotAppliedAndRecordsStayPending() {
        val rev = revision(2)
        val runA = run(a.deviceId, a.vehicleId, rev)
        val rec = ecu(runA, rev)
        spool.append(listOf(rec))
        settings = target(a); tokens.bind(a)
        val real = OkHttpAgentApi.factory()
        // While the batch is in flight, the user switches to server B (URL + token + IDs).
        val switching = AgentApiFactory { scope ->
            val inner = real.create(scope)
            object : AgentApi by inner {
                override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> =
                    inner.postBatch(req).also { settings = target(b); tokens.bind(b) }
            }
        }
        val e = engine(switching)
        e.runOnce() // registers profile at A
        e.runOnce() // batch committed at A, but the target changed before the ACK was applied
        assertEquals(1, a.records.size)
        assertEquals(SyncState.PENDING, spool.stateOf(rec.recordId), "ACK from the old target is not applied")
        // New target B: run A is assigned elsewhere, so it is not sent to B either.
        drain(e)
        assertEquals(0, b.records.size)
        assertEquals(SyncState.PENDING, spool.stateOf(rec.recordId))
    }

    @Test fun profileRegistrationFollowsAssignmentAcrossABA() {
        val revA = revision(3); val revB = revision(4); val revU = revision(5)
        val runA = run(a.deviceId, a.vehicleId, revA)
        val runB = run(b.deviceId, b.vehicleId, revB)
        val runU = run(null, null, revU)
        spool.append(listOf(ecu(runA, revA), ecu(runB, revB), ecu(runU, revU)))
        val e = engine()

        settings = target(a); tokens.bind(a)
        drain(e)
        assertEquals(listOf(revA.profileRevisionId), profilePuts(a), "only A's revision registered at A")

        settings = target(b); tokens.bind(b)
        drain(e)
        assertEquals(listOf(revB.profileRevisionId), profilePuts(b), "only B's revision registered at B")

        settings = target(a); tokens.bind(a)
        spool.append(listOf(ecu(runA, revA)))
        drain(e)
        assertEquals(listOf(revA.profileRevisionId), profilePuts(a), "A's registration is still valid, no re-PUT")
        assertEquals(2, a.records.size)
        assertEquals(1, b.records.size)
        // Unassigned run: neither registered nor sent anywhere.
        assertTrue(spool.records(runU).all { spool.stateOf(it.recordId) == SyncState.PENDING })
        assertTrue(revU.profileRevisionId !in profilePuts(a) + profilePuts(b))
    }

    @Test fun liveScopedApiRefusesBodiesForAnotherAssignment() {
        settings = target(a); tokens.bind(a)
        val api = LiveScopedAgentApi({ ConnectionScopes.current(settings, tokens) }, OkHttpAgentApi.factory())
        val req = WireStatusRequest(deviceId = b.deviceId, vehicleId = b.vehicleId, reportedAt = "2026-01-01T00:00:00.000Z",
            agentVersion = "t", loggerState = "logging", acquisition = WireAcquisitionStatus(null, null, 0),
            spool = WireSpoolStatus(0, 0))
        assertEquals(ApiResult.NotConfigured("scope_changed"), api.postStatus(req))
        assertEquals(0, a.requests.size)
        assertNull(ConnectionScopes.current(settings.copy(serverBaseUrl = b.baseUrl), tokens))
        assertEquals("https://h.example", ConnectionScopes.originOf("HTTPS://H.example:443/x"))
    }
}
