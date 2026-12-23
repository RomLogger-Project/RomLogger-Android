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
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Integrator E2E (S1 §6-2/3): mock ECU+GNSS+IMU -> SessionManager -> SqliteSpool (file DB)
 * -> SyncEngine -> wire-v1 fake server, including outage, process restart and lost ACK.
 * Real components everywhere except the server (MockWebServer fake) and the clock.
 */
class VerticalSliceE2ETest {
    private val dbFile = File.createTempFile("s1-e2e", ".db").also { it.delete() }
    private val server = FakeAgentServer()
    private val clock = MutableClock()

    @AfterTest fun cleanup() { server.close(); dbFile.delete() }

    private val settings = AppSettings(
        serverBaseUrl = server.baseUrl.trimEnd('/'),
        deviceId = server.deviceId, vehicleId = server.vehicleId,
    )

    private fun engine(spool: SqliteSpool) = SyncEngine(
        spool, OkHttpAgentApi({ settings.serverBaseUrl }, { server.token }),
        { settings }, MemTokenStore(server.token), clock, UuidGenerator)

    private fun drain(engine: SyncEngine) {
        repeat(300) {
            when (engine.runOnce()) {
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
                SyncCycleResult.BACKING_OFF -> clock.advance(10 * 60_000)
                SyncCycleResult.PROGRESS -> {}
            }
        }
    }

    @Test fun mockLoggingPersistsSendsAndSurvivesOutageAndRestart() {
        val ticker = ManualTicker(clock.now)
        var driver = JdbcSqlDriver(dbFile.path)
        var spool = SqliteSpool(driver, clock)
        val session = SessionManager(spool, clock, UuidGenerator, { settings })
        val rev = ProfileRevisionFactory(UuidGenerator, clock).create(BuiltInProfiles.byId(BuiltInProfiles.DRIVING)!!, "test-def")
        val ecuIds = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val gnssIds = rev.parameters.filter { it.channel == ChannelKind.GNSS }.map { it.parameterId }
        val imuIds = rev.parameters.filter { it.channel == ChannelKind.IMU }.map { it.parameterId }
        session.start(rev, listOf(
            SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ecuIds, 10.0)),
            SourceBinding(MockGnssSource(ticker), AcquisitionRequest(gnssIds, 1.0)),
            SourceBinding(MockImuSource(ticker), AcquisitionRequest(imuIds, 20.0)),
        ))
        ticker.advanceBy(3_000)
        session.flush()

        // Latest values for the meter are populated and labelled synthetic.
        val snap = session.snapshot.value
        assertTrue(snap.latest.isNotEmpty())
        assertTrue(snap.latest.values.all { it.provenance == Provenance.SYNTHETIC })
        val runId = snap.runId!!

        // Network outage: everything stays PENDING, nothing ACKed.
        server.faults.addAll(List(20) { FakeAgentServer.Fault.DisconnectBeforeCommit })
        val e1 = engine(spool)
        repeat(5) { e1.runOnce(); clock.advance(10 * 60_000) }
        assertEquals(0, spool.count(SyncState.ACKED))
        server.faults.clear()

        ticker.advanceBy(2_000)
        session.stop()
        val before = spool.records(runId, limit = 100_000)
        driver.close()

        // "Process restart": reopen the file DB, new engine; one lost ACK after commit.
        driver = JdbcSqlDriver(dbFile.path)
        spool = SqliteSpool(driver, clock)
        assertEquals(before.map { it.recordId }, spool.records(runId, limit = 100_000).map { it.recordId })
        server.batchFaults.add(FakeAgentServer.Fault.CommitThenDisconnect)
        drain(engine(spool))

        val after = spool.records(runId, limit = 100_000)
        val seqs = after.map { it.sequence }
        assertEquals(seqs.size, seqs.toSet().size, "run-wide sequence unique")
        // S2-B: GNSS/IMU are sent too (Server #78 / wire v1 §4.5); everything is ACKed once.
        for (r in after) assertEquals(SyncState.ACKED, spool.stateOf(r.recordId), "${r.kind} ${r.channel} ${r.recordId}")
        assertEquals(after.map { it.recordId }.toSet(), server.records.keys)
        val obs = server.records.values.map { it.second }.filter { it["kind"]?.jsonPrimitive?.content == "observation" }
        assertTrue(obs.isNotEmpty() && obs.all { it["source_kind"] == JsonPrimitive("synthetic") }, "mock data stays synthetic")
        assertEquals(setOf("ecu", "gnss", "imu"), server.sensorKindsSeen)
        // One profile revision per sensor kind; each observation segment is bound to exactly one of them.
        val kindsByProfile = server.profiles.mapValues { (_, p) -> p["sensor_kind"]?.jsonPrimitive?.content ?: "ecu" }
        assertEquals(listOf("ecu", "gnss", "imu"), kindsByProfile.values.sorted())
        val byChannel = after.filter { it.kind == RecordKind.OBSERVATION }.groupBy { it.channel }
        assertEquals(setOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU), byChannel.keys)
        val segs = byChannel.mapValues { (_, l) -> l.map { it.segmentId }.toSet().single() }
        assertEquals(3, segs.values.toSet().size, "separate segment per sensor in one run")
        assertEquals("gnss", kindsByProfile[byChannel.getValue(ChannelKind.GNSS).first().profileRevisionId])
        assertEquals("imu", kindsByProfile[byChannel.getValue(ChannelKind.IMU).first().profileRevisionId])
        assertEquals("ecu", kindsByProfile[byChannel.getValue(ChannelKind.ECU).first().profileRevisionId])
        assertEquals(rev.profileRevisionId, byChannel.getValue(ChannelKind.ECU).first().profileRevisionId, "ECU keeps the S1 revision")
        driver.close()
    }
}
