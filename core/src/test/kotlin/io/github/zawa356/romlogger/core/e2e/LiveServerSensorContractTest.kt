package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.MockGnssSource
import io.github.zawa356.romlogger.core.acquisition.MockImuSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Optional contract test against a REAL, isolated RomRaiderServer (product_v1) on loopback.
 * Skipped unless ROMLOGGER_LIVE_SERVER_URL / _TOKEN / _DEVICE_ID / _VEHICLE_ID are set.
 * Never point it at production: it writes synthetic runs (points near 0°N 0°E, open sea).
 * Start/stop a throwaway Server + PostgreSQL with docs/testing/scripts/live-server-up.sh / -down.sh
 * (docs/testing/s3-live-server-test.md).
 *
 * Flow: mock ECU + synthetic GNSS/IMU + "measured" fake GNSS/IMU -> SessionManager ->
 * SqliteSpool (file) -> offline attempts -> process restart -> SyncEngine -> real Server ->
 * ACK; then GET telemetry/recent shows sensor_kind/source_kind as the Server stored them.
 */
class LiveServerSensorContractTest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")
    private val token = System.getenv("ROMLOGGER_LIVE_SERVER_TOKEN")
    private val deviceId = System.getenv("ROMLOGGER_LIVE_SERVER_DEVICE_ID")
    private val vehicleId = System.getenv("ROMLOGGER_LIVE_SERVER_VEHICLE_ID")
    private val dbFile = File.createTempFile("s2b-live", ".db").also { it.delete() }
    private val clock = MutableClock(System.currentTimeMillis())

    @AfterTest fun cleanup() { dbFile.delete() }

    private class Fake(override val channel: ChannelKind) : AcquisitionSource {
        override val provenance = Provenance.MEASURED
        val st = MutableStateFlow(SourceState(SourceStatus.IDLE))
        override val state: StateFlow<SourceState> = st
        @Volatile var sink: ObservationSink? = null
        override fun start(request: AcquisitionRequest, sink: ObservationSink) { this.sink = sink; st.value = SourceState(SourceStatus.RUNNING) }
        override fun stop() { sink = null }
        fun emit(at: Long, vararg v: Pair<String, Double>) =
            sink?.onObservation(RawObservation(channel, provenance, at, v.map { ParamValue(it.first, it.second) }))
    }

    @Test fun androidCoreTalksToRealServerSensorContract() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_TOKEN/_DEVICE_ID/_VEHICLE_ID not set " +
            "(see docs/testing/s3-live-server-test.md)", listOf(url, token, deviceId, vehicleId).all { !it.isNullOrBlank() })
        var settings = AppSettings(serverBaseUrl = "http://127.0.0.1:9", deviceId = deviceId, vehicleId = vehicleId) // offline
        fun engine(sp: SqliteSpool) = SyncEngine(sp, OkHttpAgentApi({ settings.serverBaseUrl }, { token }),
            { settings }, MemTokenStore(token), clock, UuidGenerator)

        var driver = JdbcSqlDriver(dbFile.path)
        var spool = SqliteSpool(driver, clock)
        val ticker = ManualTicker(clock.now)
        val session = SessionManager(spool, clock, UuidGenerator, { settings })
        val rev = ProfileRevisionFactory(UuidGenerator, clock).create(BuiltInProfiles.byId(BuiltInProfiles.DRIVING)!!, "live-def")
        fun ids(c: ChannelKind) = rev.parameters.filter { it.channel == c }.map { it.parameterId }
        session.start(rev, listOf(
            SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ids(ChannelKind.ECU), 10.0)),
            SourceBinding(MockGnssSource(ticker), AcquisitionRequest(ids(ChannelKind.GNSS), 1.0)),
            SourceBinding(MockImuSource(ticker), AcquisitionRequest(ids(ChannelKind.IMU), 20.0)),
        ))
        ticker.advanceBy(3_000)
        session.flush()
        val runA = session.snapshot.value.runId!!
        session.stop()

        // A second run with "measured" fakes: device_sensor classification on the real Server.
        val g = Fake(ChannelKind.GNSS); val i = Fake(ChannelKind.IMU)
        session.start(rev.copy(profileRevisionId = UuidGenerator.newId()), listOf(
            SourceBinding(g, AcquisitionRequest(SP.GNSS_ALL.map { it.parameterId }, 1.0)),
            SourceBinding(i, AcquisitionRequest(SP.IMU_ALL.map { it.parameterId }, 20.0)),
        ))
        g.emit(clock.now, SP.GNSS_LAT.parameterId to 0.0005, SP.GNSS_LON.parameterId to 0.0007, SP.GNSS_BEARING.parameterId to 359.5)
        i.emit(clock.now + 1, SP.ACC_Z.parameterId to 9.81, SP.GYRO_Z.parameterId to 0.02)
        session.flush()
        val runB = session.snapshot.value.runId!!
        session.close()

        val offline = engine(spool)
        repeat(3) { offline.runOnce(); clock.advance(10 * 60_000) }
        assertEquals(0, spool.count(SyncState.ACKED), "offline: nothing acknowledged")
        driver.close()

        // Process restart, network back.
        driver = JdbcSqlDriver(dbFile.path)
        spool = SqliteSpool(driver, clock)
        settings = settings.copy(serverBaseUrl = url!!.trimEnd('/'))
        val e = engine(spool)
        var lastResult: SyncCycleResult? = null
        repeat(300) {
            lastResult = e.runOnce()
            if (lastResult == SyncCycleResult.NOTHING_TO_DO || lastResult == SyncCycleResult.BLOCKED) return@repeat
            if (lastResult == SyncCycleResult.BACKING_OFF) clock.advance(10 * 60_000)
        }
        val all = spool.records(runA, limit = 100_000) + spool.records(runB, limit = 100_000)
        val notAcked = all.filter { spool.stateOf(it.recordId) != SyncState.ACKED }
        assertTrue(notAcked.isEmpty(), "not acked: ${notAcked.size} (${e.status.value.lastError})")
        assertTrue(all.count { it.channel == ChannelKind.GNSS } > 0 && all.count { it.channel == ChannelKind.IMU } > 0)

        // Re-send everything once more as a fresh engine would after a lost ACK: duplicates, no conflict.
        // (Covered by SyncEngine idempotency tests; here only the Server's stored view is checked.)
        val body = OkHttpClient().newCall(Request.Builder().url("${url.trimEnd('/')}/api/agent/v1/telemetry/recent?limit=500")
            .header("Authorization", "Bearer $token").build()).execute().use { it.body!!.string() }
        val recent = Json.parseToJsonElement(body).let { el ->
            (el as? JsonArray) ?: ((el as JsonObject).values.first { it is JsonArray } as JsonArray)
        }.map { it as JsonObject }
        val pairs = recent.map { it["sensor_kind"]!!.jsonPrimitive.content to it["source_kind"]!!.jsonPrimitive.content }.toSet()
        println("LIVE recent sensor_kind/source_kind pairs: $pairs (records=${recent.size}, local=${all.size})")
        assertTrue(("gnss" to "device_sensor") in pairs && ("imu" to "device_sensor") in pairs, "$pairs")
        assertTrue(("gnss" to "synthetic") in pairs && ("imu" to "synthetic") in pairs && ("ecu" to "synthetic") in pairs, "$pairs")
        driver.close()
    }
}
