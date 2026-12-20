package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.BoundToken
import io.github.zawa356.romlogger.core.config.SettingsRepository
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Re-review P1 (PR #12): token and origin must be read as one pair, and settings changes must
 * be serialized with scope snapshots, so server B never receives server A's token. Each test
 * forces the dangerous interleaving explicitly (no sleeps, no timing luck) against two real
 * HTTP fake servers that record every Authorization header they receive.
 */
class TokenOriginRaceTest {
    /** Token store whose separate getters let a test inject a switch between the two reads. */
    private class HookedTokens : TokenStore {
        private var tok: String? = null
        private var org: String? = null
        /** Runs once, after a token read (getToken or getBoundToken) took its value and before it returns. */
        var afterTokenRead: (() -> Unit)? = null

        @Synchronized override fun getToken(): String? {
            val t = tok
            afterTokenRead?.also { afterTokenRead = null }?.invoke()
            return t
        }
        @Synchronized override fun getTokenOrigin() = if (tok == null) null else org
        @Synchronized override fun setToken(token: String?) { tok = token; org = null }
        @Synchronized override fun setTokenOrigin(origin: String?) { if (tok != null) org = origin }
        @Synchronized override fun setTokenFor(token: String?, origin: String?) {
            if (token.isNullOrEmpty() || origin.isNullOrEmpty()) { tok = null; org = null } else { tok = token; org = origin }
        }
        /** One consistent snapshot; the injected switch lands after it, not inside it. */
        @Synchronized override fun getBoundToken(): BoundToken? {
            val pair = tok?.let { BoundToken(it, org) }
            afterTokenRead?.also { afterTokenRead = null }?.invoke()
            return pair
        }

        fun bind(s: FakeAgentServer) = setTokenFor(s.token, ConnectionScopes.originOf(s.baseUrl))
    }

    private class MemSettings(initial: AppSettings) : SettingsRepository {
        private val flow = MutableStateFlow(initial)
        override val settings: StateFlow<AppSettings> = flow
        /** Runs inside update(), after the new value is published. */
        var duringUpdate: (() -> Unit)? = null
        override fun update(transform: (AppSettings) -> AppSettings) {
            flow.value = transform(flow.value)
            duringUpdate?.also { duringUpdate = null }?.invoke()
        }
        fun setDirect(s: AppSettings) { flow.value = s }
    }

    private val a = FakeAgentServer()
    private val b = FakeAgentServer()
    private val clock = MutableClock()
    private val db = JdbcSqlDriver()
    private val spool = SqliteSpool(db, clock)
    private val tokens = HookedTokens()
    private val repo = MemSettings(AppSettings())
    private val creds = ScopedCredentials(repo, tokens)

    @AfterTest fun close() { a.close(); b.close(); db.close() }

    private fun target(s: FakeAgentServer) = AppSettings(serverBaseUrl = s.baseUrl, deviceId = s.deviceId, vehicleId = s.vehicleId)

    private fun assertNeverSentAToB() {
        assertTrue(b.authHeaders.none { it == "Bearer ${a.token}" }, "server A's token reached server B")
    }

    private fun status(s: FakeAgentServer) = WireStatusRequest(deviceId = s.deviceId, vehicleId = s.vehicleId,
        reportedAt = "2026-01-01T00:00:00.000Z", agentVersion = "t", loggerState = "logging",
        acquisition = WireAcquisitionStatus(null, null, 0), spool = WireSpoolStatus(0, 0))

    @Test fun switchBetweenTokenAndOriginReadsCannotPairATokenWithBOrigin() {
        // Exact interleaving from the review: settings already say B, the stored token is still
        // A's (saveSettings has not cleared it yet), and the UI stores B's token+origin between
        // a reader's token read and its origin read.
        tokens.bind(a)
        repo.setDirect(target(b))
        tokens.afterTokenRead = { tokens.bind(b) }

        // The hazard is real: the two-call read yields A's token with B's origin.
        val legacyToken = tokens.getToken()
        val legacyOrigin = tokens.getTokenOrigin()
        assertEquals(a.token, legacyToken)
        assertEquals(ConnectionScopes.originOf(b.baseUrl), legacyOrigin)

        // Scope building uses the atomic pair, so the same interleaving cannot leak.
        tokens.bind(a)
        tokens.afterTokenRead = { tokens.bind(b) }
        val api = LiveScopedAgentApi(creds::current, OkHttpAgentApi.factory())
        val first = api.postStatus(status(b))
        // The snapshot was A's pair, which does not match B's URL: refused, nothing sent.
        assertEquals(ApiResult.NotConfigured("not_configured"), first)
        assertEquals(0, b.requests.size)
        assertEquals(ConnectionScopes.originOf(b.baseUrl), tokens.getBoundToken()?.origin, "switch did happen mid-read")

        // After the switch completed, B is reached with B's token only.
        assertTrue(api.postStatus(status(b)) is ApiResult.Ok, "B reachable with its own token")
        assertNeverSentAToB()
        assertTrue(b.authHeaders.isNotEmpty() && b.authHeaders.all { it == "Bearer ${b.token}" })
        assertEquals(0, a.requests.size)
    }

    @Test fun saveSettingsNeverExposesNewUrlWithOldToken() {
        creds.saveSettings(target(a)); creds.saveToken(a.token)
        assertEquals(a.token, creds.current()?.token)

        var unlockedView: ConnectionScope? = null
        var readerState: Thread.State? = null
        var reader: Thread? = null
        var readerResult: ConnectionScope? = ConnectionScope("x", "x", "x", "x")
        repo.duringUpdate = {
            // Mid-save, the new URL is already published. (1) Even a reader that bypasses the
            // lock sees no token, because the A token was cleared before the URL changed.
            unlockedView = ConnectionScopes.current(repo.settings.value, tokens, requireTokenBinding = false)
            // (2) A background reader that uses the lock must wait for the whole save.
            reader = Thread { readerResult = creds.current() }.also { it.start() }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (reader!!.state != Thread.State.BLOCKED && reader!!.isAlive) {
                if (System.nanoTime() > deadline) fail("reader was not blocked by the credentials lock")
                Thread.onSpinWait()
            }
            readerState = reader!!.state
        }
        creds.saveSettings(target(b))
        reader!!.join(10_000)

        assertNull(unlockedView, "new URL was visible together with the old token")
        assertEquals(Thread.State.BLOCKED, readerState)
        assertNull(readerResult, "no token is bound to B yet")
        assertNull(tokens.getBoundToken(), "A's token was discarded")
    }

    @Test fun engineAcrossServerSwitchSendsOnlyTheMatchingToken() {
        val rev = ProfileRevision("00000000-0000-4000-8000-000000000101", "standard", 1, "fp",
            listOf(StandardParameters.ENGINE_SPEED), clock.now)
        fun runWithRecord(s: FakeAgentServer): StoredRecord {
            val runId = UuidGenerator.newId(); val segId = UuidGenerator.newId()
            spool.saveRun(RunInfo(runId, clock.now, null, s.deviceId, s.vehicleId))
            spool.saveProfileRevision(rev)
            spool.saveSegment(SegmentInfo(segId, runId, rev.profileRevisionId, clock.now))
            val r = StoredRecord(UuidGenerator.newId(), runId, segId, 0, RecordKind.OBSERVATION, ChannelKind.ECU,
                Provenance.SYNTHETIC, clock.now, rev.profileRevisionId,
                listOf(ParamValue(StandardParameters.ENGINE_SPEED.parameterId, 1000.0)), eligibility = SyncEligibility.SENDABLE)
            spool.append(listOf(r)); return r
        }
        val e = SyncEngine(spool, OkHttpAgentApi.factory(), creds::current, clock, UuidGenerator,
            SyncConfig(jitterRatio = 0.0), Random(1))
        fun drain() = repeat(50) {
            when (e.runOnce()) {
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
                SyncCycleResult.BACKING_OFF -> clock.advance(10 * 60_000)
                SyncCycleResult.PROGRESS -> {}
            }
        }

        creds.saveSettings(target(a)); creds.saveToken(a.token)
        val recA = runWithRecord(a)
        drain()
        assertEquals(SyncState.ACKED, spool.stateOf(recA.recordId))

        // Switch to B; the next scope read happens with the review's mid-read interleaving.
        creds.saveSettings(target(b))
        val recB = runWithRecord(b)
        tokens.afterTokenRead = { tokens.bind(b) }
        drain()
        assertNeverSentAToB()
        creds.saveToken(b.token)
        drain()
        assertEquals(SyncState.ACKED, spool.stateOf(recB.recordId))
        assertNeverSentAToB()
        assertTrue(b.authHeaders.all { it == "Bearer ${b.token}" })
        assertTrue(a.authHeaders.all { it == "Bearer ${a.token}" })
    }

    @Test fun unboundScopeIsRefusedBeforeAnyRequest() {
        val leaked = ConnectionScope(b.baseUrl, a.token, b.deviceId, b.vehicleId, ConnectionScopes.originOf(a.baseUrl))
        val api = LiveScopedAgentApi({ leaked }, OkHttpAgentApi.factory())
        assertEquals(ApiResult.NotConfigured("token_unbound"), api.postStatus(status(b)))
        val e = SyncEngine(spool, OkHttpAgentApi.factory(), { leaked }, clock, UuidGenerator)
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(0, b.requests.size)
    }
}
