package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S3-D(1) GNSS upload ON/OFF through SyncEngine (design D-2): after an OFF no new GNSS
 * observation leaves the device, including batches built before the OFF and in-memory
 * bisect copies; ON never revives withheld data; ECU/IMU/events keep flowing.
 * SqliteSpool (real state transitions) + FakeAgentServer. Synthetic values only.
 */
class GnssUploadToggleTest {
    private val server = FakeAgentServer()
    private val clock = MutableClock()
    private val tokens = MemTokenStore(server.token)
    private val settings = AppSettings(serverBaseUrl = server.baseUrl, deviceId = server.deviceId, vehicleId = server.vehicleId)
    private val driver = JdbcSqlDriver()
    private val sqlite = SqliteSpool(driver, clock)
    private val runId = uuid()

    private val ecuRev = rev(listOf(SP.ENGINE_SPEED))
    private val gnssRev = rev(listOf(SP.GNSS_LAT, SP.GNSS_LON))
    private val imuRev = rev(listOf(SP.ACC_X))
    private var seq = 0L

    @After fun tearDown() { server.close(); driver.close() }

    private fun rev(params: List<io.github.zawa356.romlogger.core.model.ParameterDef>) =
        ProfileRevision(uuid(), "driving", 1, "synthetic-fp", params, clock.now)

    init {
        sqlite.saveRun(RunInfo(runId, clock.now, null, server.deviceId, server.vehicleId))
        listOf(ecuRev, gnssRev, imuRev).forEach {
            sqlite.saveProfileRevision(it)
            sqlite.saveSegment(SegmentInfo(seg(it), runId, it.profileRevisionId, clock.now))
        }
    }

    private fun seg(r: ProfileRevision) = "00000000-0000-4000-9000-" + r.profileRevisionId.takeLast(12)

    @Synchronized private fun nextSeq() = seq++

    private fun obs(channel: ChannelKind, r: ProfileRevision, values: List<ParamValue>): StoredRecord {
        val s = nextSeq()
        return StoredRecord(uuid(), runId, seg(r), s, RecordKind.OBSERVATION, channel, Provenance.SYNTHETIC,
            clock.now + s, r.profileRevisionId, values, eligibility = SyncEligibility.SENDABLE)
    }

    private fun gnss() = obs(ChannelKind.GNSS, gnssRev,
        listOf(ParamValue(SP.GNSS_LAT.parameterId, 0.001), ParamValue(SP.GNSS_LON.parameterId, -0.002)))
    private fun ecu() = obs(ChannelKind.ECU, ecuRev, listOf(ParamValue(SP.ENGINE_SPEED.parameterId, 2000.0)))
    private fun imu() = obs(ChannelKind.IMU, imuRev, listOf(ParamValue(SP.ACC_X.parameterId, 0.1)))
    private fun gnssEvent(): StoredRecord {
        val s = nextSeq()
        return StoredRecord(uuid(), runId, seg(gnssRev), s, RecordKind.EVENT, ChannelKind.GNSS, Provenance.SYNTHETIC,
            clock.now + s, null, eventType = "source_state", dataJson = """{"channel":"GNSS","status":"RUNNING"}""",
            eligibility = SyncEligibility.SENDABLE)
    }

    /** Wraps the real API to observe/hold batch posts. */
    private open inner class HookApi(val inner: AgentApi) : AgentApi by inner {
        /** (System.nanoTime at post start, record IDs in the body). */
        val posts: MutableList<Pair<Long, List<String>>> = Collections.synchronizedList(ArrayList())
        open fun beforePost(req: WireBatchRequest) {}
        override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> {
            posts += System.nanoTime() to req.records.map { it.recordId }
            beforePost(req)
            return inner.postBatch(req)
        }
    }

    private val realApi = OkHttpAgentApi({ settings.serverBaseUrl }, { tokens.getToken() })

    private fun engine(spool: Spool, gate: GnssUploadGate, api: AgentApi = realApi, cfg: SyncConfig = SyncConfig(jitterRatio = 0.0)) =
        SyncEngine(spool, api, { settings }, tokens, clock, UuidGenerator, cfg, Random(7), gnssGate = gate)

    private fun drain(engine: SyncEngine, max: Int = 300) {
        repeat(max) {
            when (engine.runOnce()) {
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
                SyncCycleResult.BACKING_OFF -> clock.advance(10 * 60_000)
                SyncCycleResult.PROGRESS -> {}
            }
        }
    }

    private fun gate(initial: Boolean = true, spool: Spool = sqlite) = GnssUploadGate(initial, spool)

    private fun setUpload(g: GnssUploadGate, enabled: Boolean) { g.request(enabled); g.commit(enabled) }

    private fun serverGnssObservationIds(): Set<String> = synchronized(server) {
        server.records.filter { (_, v) ->
            v.second["kind"]?.jsonPrimitive?.content == "observation" &&
                v.second["profile_revision_id"]?.jsonPrimitive?.content == gnssRev.profileRevisionId
        }.keys.toSet()
    }

    private fun serverGnssProfilePuts(): Int = synchronized(server) {
        server.requests.count { (path, _) -> path.contains("profile-revisions/") && path.endsWith(gnssRev.profileRevisionId) }
    }

    private fun state(r: StoredRecord) = sqlite.stateOf(r.recordId)

    @Test fun gnssUploadOffSendsNoGnssButEcuImuAndGnssEvents() {
        val g = gate()
        val gnss = List(3) { gnss() }; val ecu = List(3) { ecu() }; val imu = List(3) { imu() }; val ev = gnssEvent()
        sqlite.append(gnss + ecu + imu + ev)
        setUpload(g, false)
        drain(engine(sqlite, g))
        assertTrue(serverGnssObservationIds().isEmpty())
        assertEquals(0, serverGnssProfilePuts(), "no GNSS profile revision is registered while nothing GNSS is pending")
        (ecu + imu + ev).forEach { assertEquals(SyncState.ACKED, state(it), "non-GNSS-observation ${it.channel} ${it.kind}") }
        gnss.forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
    }

    @Test fun reenableSendsOnlyNewGnss() {
        val g = gate()
        val e = engine(sqlite, g)
        val queuedAtOff = List(2) { gnss() }
        sqlite.append(queuedAtOff)
        setUpload(g, false)
        val duringOff = List(3) { gnss() } + ecu()
        sqlite.append(duringOff)
        drain(e)
        setUpload(g, true)
        val afterOn = List(2) { gnss() }
        sqlite.append(afterOn)
        drain(e)
        assertEquals(afterOn.map { it.recordId }.toSet(), serverGnssObservationIds())
        (queuedAtOff + duringOff.filter { it.channel == ChannelKind.GNSS }).forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        assertEquals("-", e.status.value.lastError ?: "-", "sequence gaps cause no conflict")
    }

    @Test fun initialOffWithholdsLeftoversAtStartup() {
        val leftover = gnss()
        sqlite.append(listOf(leftover))
        val g = gate(initial = false)
        assertFalse(g.enabled.value)
        assertEquals(SyncState.LOCAL_ONLY, state(leftover))
        drain(engine(sqlite, g))
        assertTrue(serverGnssObservationIds().isEmpty())
    }

    @Test fun persistFailureStillWithholdsAndIsReported() {
        val g = GnssUploadGate(true, sqlite) { false }
        val pending = gnss()
        sqlite.append(listOf(pending))
        g.request(false)
        val r = g.commit(false)
        assertFalse(r.persisted)
        assertEquals(1, r.withheld)
        assertTrue(g.failed.value)
        assertEquals(SyncState.LOCAL_ONLY, state(pending), "fail closed: OFF applies even if it was not saved")
        assertFalse(g.allowsGnss())
    }

    @Test fun batchBuiltBeforeOffIsNotSentAfterOff() {
        lateinit var g: GnssUploadGate
        val tapOnce = AtomicBoolean(true)
        val hooked = object : Spool by sqlite {
            override fun nextBatchCandidates(
                maxRecords: Int, preferNewest: Boolean, deviceId: String, vehicleId: String, registrationScope: String,
            ): List<StoredRecord> {
                val c = sqlite.nextBatchCandidates(maxRecords, preferNewest, deviceId, vehicleId, registrationScope)
                if (c.isNotEmpty() && tapOnce.getAndSet(false)) g.request(false) // user taps OFF right after the batch was built
                return c
            }
        }
        g = gate(spool = hooked)
        val api = HookApi(realApi)
        val recs = listOf(gnss(), ecu(), gnss(), imu(), gnss())
        sqlite.append(recs)
        val e = engine(hooked, g, api)
        e.runOnce()
        assertTrue(api.posts.isNotEmpty())
        val gnssIds = recs.filter { it.channel == ChannelKind.GNSS }.map { it.recordId }.toSet()
        api.posts.forEach { (_, ids) -> assertTrue(ids.none { it in gnssIds }, "GNSS posted after OFF tap: $ids") }
        g.commit(false)
        drain(e)
        api.posts.forEach { (_, ids) -> assertTrue(ids.none { it in gnssIds }) }
        recs.filter { it.channel == ChannelKind.GNSS }.forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        recs.filter { it.channel != ChannelKind.GNSS }.forEach { assertEquals(SyncState.ACKED, state(it)) }
    }

    @Test fun offTappedBetweenBuildAndSendIsHonored() {
        // The tap lands after the batch passed the build-time filter (here: while a locally invalid
        // record of the same batch is quarantined) and before the send check under the permit.
        lateinit var g: GnssUploadGate
        val hooked = object : Spool by sqlite {
            override fun quarantine(recordIds: Collection<String>, reason: String, atMs: Long) {
                sqlite.quarantine(recordIds, reason, atMs)
                g.request(false)
            }
        }
        g = gate(spool = hooked)
        val api = HookApi(realApi)
        val bad = gnssEvent().copy(dataJson = "not json")
        val recs = listOf(gnss(), ecu(), bad, gnss(), imu())
        sqlite.append(recs)
        val e = engine(hooked, g, api)
        repeat(3) { e.runOnce() }
        val gnssIds = recs.filter { it.channel == ChannelKind.GNSS && it.kind == RecordKind.OBSERVATION }.map { it.recordId }.toSet()
        assertTrue(api.posts.isNotEmpty())
        api.posts.forEach { (_, ids) -> assertTrue(ids.none { it in gnssIds }, "GNSS posted after OFF tap: $ids") }
        assertEquals(SyncState.QUARANTINED, state(bad))
        recs.filter { it.channel != ChannelKind.GNSS }.forEach { assertEquals(SyncState.ACKED, state(it)) }
    }

    @Test fun offTappedDuringPendingRecheckIsHonored() {
        // The tap lands while the send check reads the stored state under the permit.
        lateinit var g: GnssUploadGate
        val tapOnce = AtomicBoolean(true)
        val hooked = object : Spool by sqlite {
            override fun pendingSubset(recordIds: Collection<String>): Set<String> {
                val r = sqlite.pendingSubset(recordIds)
                if (tapOnce.getAndSet(false)) g.request(false)
                return r
            }
        }
        g = gate(spool = hooked)
        val api = HookApi(realApi)
        val recs = listOf(gnss(), ecu(), gnss(), imu())
        sqlite.append(recs)
        val e = engine(hooked, g, api)
        e.runOnce()
        val gnssIds = recs.filter { it.channel == ChannelKind.GNSS }.map { it.recordId }.toSet()
        assertTrue(api.posts.isNotEmpty())
        api.posts.forEach { (_, ids) -> assertTrue(ids.none { it in gnssIds }, "GNSS posted after OFF tap: $ids") }
        g.commit(false)
        drain(e)
        api.posts.forEach { (_, ids) -> assertTrue(ids.none { it in gnssIds }) }
        recs.filter { it.channel == ChannelKind.GNSS }.forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        recs.filter { it.channel != ChannelKind.GNSS }.forEach { assertEquals(SyncState.ACKED, state(it)) }
    }

    @Test fun scopeChangedDuringPendingRecheckStartsNoPostWithOldTarget() {
        // Settings change while the send check reads the stored state: no POST with the old scope.
        var live = settings
        val changeOnce = AtomicBoolean(true)
        val hooked = object : Spool by sqlite {
            override fun pendingSubset(recordIds: Collection<String>): Set<String> {
                val r = sqlite.pendingSubset(recordIds)
                if (changeOnce.getAndSet(false)) live = live.copy(vehicleId = uuid())
                return r
            }
        }
        val g = gate(spool = hooked)
        val api = HookApi(realApi)
        val recs = listOf(ecu(), imu())
        sqlite.append(recs)
        val e = SyncEngine(hooked, api, { live }, tokens, clock, UuidGenerator, SyncConfig(jitterRatio = 0.0), Random(7), gnssGate = g)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertFalse(changeOnce.get(), "hook not reached")
        assertTrue(api.posts.isEmpty(), "POST started with the old scope: ${api.posts}")
        recs.forEach { assertEquals(SyncState.PENDING, state(it)) }
    }

    @Test fun offCommitWaitsForInFlightBatch() {
        val g = gate()
        val postStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val api = object : HookApi(realApi) {
            val first = AtomicBoolean(true)
            override fun beforePost(req: WireBatchRequest) {
                if (first.getAndSet(false)) { postStarted.countDown(); release.await(10, TimeUnit.SECONDS) }
            }
        }
        val recs = List(6) { listOf(gnss(), ecu()) }.flatten()
        sqlite.append(recs)
        val e = engine(sqlite, g, api, SyncConfig(jitterRatio = 0.0, maxRecords = 4))
        // Register profiles first so the held post is a batch with GNSS in it.
        val sender = thread { e.runOnce() }
        assertTrue(postStarted.await(10, TimeUnit.SECONDS))
        val inFlight = api.posts.single().second.toSet()
        assertTrue(recs.any { it.channel == ChannelKind.GNSS && it.recordId in inFlight })

        g.request(false)
        val committed = CountDownLatch(1)
        val toggler = thread { g.commit(false); committed.countDown() }
        assertFalse(committed.await(300, TimeUnit.MILLISECONDS), "OFF commit must wait for the in-flight send")
        assertTrue(g.committing.value)
        release.countDown()
        sender.join(10_000); toggler.join(10_000)
        assertFalse(g.committing.value)

        // In-flight records were accepted and are ACKED (consistent with the server); the rest of GNSS stays local.
        recs.filter { it.recordId in inFlight }.forEach { assertEquals(SyncState.ACKED, state(it)) }
        recs.filter { it.channel == ChannelKind.GNSS && it.recordId !in inFlight }
            .forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        val postsBefore = api.posts.size
        drain(e)
        api.posts.drop(postsBefore).forEach { (_, ids) ->
            assertTrue(recs.filter { it.channel == ChannelKind.GNSS }.none { it.recordId in ids })
        }
        recs.filter { it.channel == ChannelKind.ECU }.forEach { assertEquals(SyncState.ACKED, state(it)) }
        assertEquals(recs.filter { it.channel == ChannelKind.GNSS && it.recordId in inFlight }.map { it.recordId }.toSet(),
            serverGnssObservationIds())
    }

    @Test fun noGnssPostStartsAfterOffIsCommitted() {
        repeat(25) { iteration ->
            val d = JdbcSqlDriver()
            try {
                val s = SqliteSpool(d, clock)
                s.saveRun(RunInfo(runId, clock.now, null, server.deviceId, server.vehicleId))
                listOf(ecuRev, gnssRev, imuRev).forEach {
                    s.saveProfileRevision(it); s.saveSegment(SegmentInfo(seg(it), runId, it.profileRevisionId, clock.now))
                }
                val g = gate(spool = s)
                val api = HookApi(realApi)
                val e = engine(s, g, api, SyncConfig(jitterRatio = 0.0, maxRecords = 8))
                val stop = AtomicBoolean(false)
                val allGnss = Collections.synchronizedSet(HashSet<String>())
                val writer = thread {
                    while (!stop.get()) {
                        val gn = gnss(); allGnss += gn.recordId
                        s.append(listOf(gn, ecu(), imu()))
                        Thread.sleep(1)
                    }
                }
                val sender = thread {
                    while (!stop.get()) {
                        if (e.runOnce() == SyncCycleResult.BACKING_OFF) clock.advance(10 * 60_000)
                    }
                }
                Thread.sleep(Random.nextLong(5, 40))
                g.request(false)
                g.commit(false)
                val committedAt = System.nanoTime()
                Thread.sleep(30)
                stop.set(true); writer.join(); sender.join()

                api.posts.filter { it.first > committedAt }.forEach { (_, ids) ->
                    assertTrue(ids.none { it in allGnss }, "iteration $iteration: GNSS posted after OFF was committed")
                }
                val gnssStates = allGnss.map { s.stateOf(it) }
                assertTrue(SyncState.PENDING !in gnssStates, "iteration $iteration: GNSS left PENDING")
                // Local state matches the server: every GNSS on the server is ACKED locally and vice versa.
                val acked = allGnss.filter { s.stateOf(it) == SyncState.ACKED }.toSet()
                val onServer = serverGnssObservationIds().filter { it in allGnss }.toSet()
                assertEquals(acked, onServer, "iteration $iteration")
            } finally {
                d.close()
            }
        }
    }

    @Test fun bisectCopiesDoNotResendWithheldGnss() {
        val g = gate()
        val recs = listOf(ecu(), gnss(), ecu(), gnss(), ecu(), gnss(), ecu(), gnss())
        sqlite.append(recs)
        server.opaqueRejectIds += recs[0].recordId // 422 without details -> bisection with in-memory copies
        val e = engine(sqlite, g)
        e.runOnce()
        assertTrue(serverGnssObservationIds().isEmpty())
        setUpload(g, false)
        setUpload(g, true) // OFF -> ON must not revive the bisect copies
        drain(e)
        assertTrue(serverGnssObservationIds().isEmpty(), "withheld GNSS resent from bisect copies")
        recs.filter { it.channel == ChannelKind.GNSS }.forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        assertEquals(SyncState.QUARANTINED, state(recs[0]))
        recs.filter { it.channel == ChannelKind.ECU }.drop(1).forEach { assertEquals(SyncState.ACKED, state(it)) }
    }

    @Test fun staleBisectCopyOfAckedRecordIsNotResent() {
        val recs = List(8) { ecu() }
        sqlite.append(recs)
        server.opaqueRejectIds += recs[0].recordId
        val e = engine(sqlite, gate())
        e.runOnce() // 422 -> bisect queue holds copies of all 8
        sqlite.markAcked(listOf(recs[5].recordId), clock.now) // e.g. acknowledged through another path
        drain(e)
        assertFalse(server.records.containsKey(recs[5].recordId), "stale bisect copy of an ACKED record was resent")
        recs.drop(1).filter { it != recs[5] }.forEach { assertEquals(SyncState.ACKED, state(it)) }
    }
    /** Issue #31(2): an OFF requested but not yet committed must not hold back IMU/ECU behind GNSS-only batches. */
    @Test fun requestedOffNotYetCommittedDoesNotStallOtherChannels() {
        val g = gate()
        val others = listOf(ecu(), imu(), ecu(), imu())
        val newerGnss = List(6) { gnss() } // newest-first batch of 4 is GNSS only
        sqlite.append(others + newerGnss)
        g.request(false) // commit still queued (e.g. waiting behind the commit executor)
        val first = engine(sqlite, g, cfg = SyncConfig(jitterRatio = 0.0, maxRecords = 4))
        // One drain only: before the fix it stopped with NOTHING_TO_DO on the GNSS-only batch.
        drain(first)
        others.forEach { assertEquals(SyncState.ACKED, state(it), "${it.channel} held back by GNSS-only batch") }
        assertTrue(serverGnssObservationIds().isEmpty())
        newerGnss.forEach { assertEquals(SyncState.LOCAL_ONLY, state(it)) }
        // The queued commit later persists the same OFF (idempotent, nothing more to withhold).
        assertEquals(0, g.commit(false).withheld)
    }

    @Test fun applyRequestedOffDoesNothingOnceOnIsRequested() {
        val g = gate()
        val pending = gnss()
        sqlite.append(listOf(pending))
        g.request(false)
        g.request(true) // OFF -> ON before either commit ran
        assertFalse(g.applyRequestedOff())
        assertEquals(SyncState.PENDING, state(pending))
        g.request(false)
        assertTrue(g.applyRequestedOff())
        assertFalse(g.applyRequestedOff(), "second call: spool already OFF")
        assertEquals(SyncState.LOCAL_ONLY, state(pending))
    }
}
