package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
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
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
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
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * S6-C: the daily SYNTHETIC_SSM product path (bundled synthetic definition -> product preset ->
 * SyntheticSsmEcu -> SsmEcuSource(SYNTHETIC) -> SessionManager -> SqliteSpool -> SyncEngine)
 * against a disposable REAL RomRaiderServer (docs/testing/scripts/live-server-up.sh, PG16,
 * loopback, synthetic device). Skipped unless ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD are set.
 */
class LiveDailyProductE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val db = File.createTempFile("s6c-live", ".db").also { it.delete() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest fun cleanup() { scope.cancel(); db.delete() }

    @Test fun productPresetOverSyntheticSsmIsAckedByTheRealServer() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD not set", !url.isNullOrBlank() && !adminCmd.isNullOrBlank())
        val admin = LiveAdmin(adminCmd!!, url!!)
        val dev = admin.newDevice("s6c-daily-synthetic")
        val settings = AppSettings(serverBaseUrl = url, deviceId = dev.deviceId, vehicleId = dev.vehicleId)
        val clock = SystemClock
        val driver = JdbcSqlDriver(db.path)
        val spool = SqliteSpool(driver, clock)
        val session = SessionManager(spool, clock, UuidGenerator, { settings })
        try {
            val store = DefinitionCatalogStore(InMemoryDefinitionFiles(), clock)
            val cat = assertIs<ImportResult.Imported>(store.import("synthetic", SyntheticProductDefinition.bytes(), synthetic = true)).catalog
            val preset = BuiltInProfiles.byId(BuiltInProfiles.VEHICLE_BOOST)!!
            val rev = ProfileRevisionFactory(UuidGenerator, clock, cat.vocabulary()).create(preset, cat.summary.fingerprint)
            val ids = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
            val inner = SyntheticSsmEcu.transportFactory(clock, KLineSetting()) { ms -> if (ms > 0) Thread.sleep(ms) }
            val src = SsmEcuSource({ AllowlistedSsmTransport(inner.open()) }, cat.bind(ids, null).addresses, scope, clock,
                SsmEcuSourceConfig(), Provenance.SYNTHETIC, rebindAfterInit = { init -> cat.bind(ids, init).addresses })
            session.start(rev, listOf(SourceBinding(src, AcquisitionRequest(ids, preset.ecuTargetHz))))
            val run = session.snapshot.value.runId!!
            Thread.sleep(3_000)
            session.stop()
            val engine = SyncEngine(spool, OkHttpAgentApi({ url }, { dev.token }), { settings }, MemTokenStore(dev.token), clock, UuidGenerator)
            for (i in 0 until 100) {
                val r = engine.runOnce()
                if (r == SyncCycleResult.NOTHING_TO_DO || r == SyncCycleResult.BLOCKED || r == SyncCycleResult.BACKING_OFF) break
            }
            val recs = spool.records(run, 100_000, -1)
            val obs = recs.filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.ECU && it.values.isNotEmpty() }
            println("LIVE-DAILY records=${recs.size} ecu_obs=${obs.size} items=${ids.size} states=${recs.groupingBy { spool.stateOf(it.recordId) }.eachCount()}")
            assertTrue(obs.size >= 5 && obs.all { it.provenance == Provenance.SYNTHETIC })
            for (r in recs) assertEquals(SyncState.ACKED, spool.stateOf(r.recordId), "${r.kind} ${r.channel}")
            val (status, recent) = admin.recent(dev)
            println("LIVE-DAILY server_recent status=$status rows=${recent.size}")
            assertEquals(200, status)
            assertTrue(recent.size >= obs.size, "Server stored the observations (${recent.size} of ${obs.size})")
        } finally {
            session.close(); driver.close()
        }
    }
}
