package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncTestFixture
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #62 against a REAL disposable RomRaiderServer (docs/testing/scripts/live-server-up.sh); skipped without it.
 * Works with a Server before and after gzip support (#148): what was stored must be what was recorded.
 */
class LiveGzipUploadE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")

    private data class Sent(val gzip: Boolean, val bytes: Long, val status: Int)

    /** Sends 400 records; [pretendSupport] adds the announcement a Server before #148 does not make. */
    private fun upload(pretendSupport: Boolean): List<Sent> {
        val admin = LiveAdmin(adminCmd!!, url!!)
        val d = admin.newDevice("synthetic gzip upload")
        val sent = ArrayList<Sent>()
        val client = OkHttpAgentApi.defaultClient().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val resp = chain.proceed(req)
            if (!req.url.encodedPath.endsWith("/telemetry/batches")) return@addInterceptor resp
            sent += Sent(req.header("Content-Encoding") == "gzip", req.body!!.contentLength(), resp.code)
            if (pretendSupport && resp.isSuccessful) resp.newBuilder().header("Accept-Encoding", "gzip").build() else resp
        }.build()
        SyncTestFixture(FakeAgentServer(d.token, d.deviceId, d.vehicleId)).use { f ->
            f.settings = AppSettings(serverBaseUrl = url, deviceId = d.deviceId, vehicleId = d.vehicleId)
            val run = f.newRun()
            val local = List(400) { i -> f.ecu(run, rpm = 800.0 + i * 1.25) }.also { f.spool.append(it) }
            val engine = io.github.zawa356.romlogger.core.sync.SyncEngine(f.spool,
                OkHttpAgentApi({ url }, { d.token }, client), { f.settings }, f.tokens, f.clock,
                io.github.zawa356.romlogger.core.util.UuidGenerator)
            f.drain(engine)
            assertTrue(local.all { f.spool.stateOf(it.recordId) == SyncState.ACKED }, "all acknowledged")
            val stored = admin.recent(d).second.associateBy { it.s("record_id") }
            assertEquals(local.map { it.recordId }.toSet(), stored.keys)
            for (r in local) assertEquals(r.values.associate { it.parameterId to it.value }, values(stored.getValue(r.recordId)))
        }
        println("LIVE-GZIP pretendSupport=$pretendSupport $sent")
        return sent
    }

    private fun values(row: JsonObject): Map<String, Double> = (row["values"] as JsonArray).associate {
        val v = it as JsonObject
        v.s("parameter_id")!! to (v["value"] as JsonPrimitive).double
    }

    @Test fun storedDataEqualsRecordedData() {
        assumeTrue("SKIP: ROMLOGGER_LIVE_SERVER_URL/_ADMIN_CMD not set", !url.isNullOrBlank() && !adminCmd.isNullOrBlank())
        val sent = upload(pretendSupport = false)
        assertTrue(sent.all { it.status == 200 }, "$sent")
        assertEquals(false, sent.first().gzip)
        // All later batches alike: gzip if this Server announces it, else none.
        assertEquals(1, sent.drop(1).map { it.gzip }.toSet().size, "$sent")

        val forced = upload(pretendSupport = true)
        if (sent[1].gzip) assertTrue(forced.drop(1).all { it.gzip && it.status == 200 }, "$forced")
        else assertEquals(400, forced[1].status, "a Server before #148 refuses gzip, and the data still arrived: $forced")
    }
}
