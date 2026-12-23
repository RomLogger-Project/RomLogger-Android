package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.enrollment.EnrollmentApplier
import io.github.zawa356.romlogger.core.enrollment.EnrollmentController
import io.github.zawa356.romlogger.core.enrollment.EnrollmentControllerTest
import io.github.zawa356.romlogger.core.enrollment.EnrollmentFailure
import io.github.zawa356.romlogger.core.enrollment.EnrollmentState
import io.github.zawa356.romlogger.core.enrollment.OkHttpEnrollmentApi
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncTestFixture
import io.github.zawa356.romlogger.core.sync.uuid
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Optional end-to-end check against a disposable, isolated RomRaiderServer (contract
 * device_enrollment_v1 v1.0) over real HTTPS. Skipped unless all env vars are set:
 *
 * - ROMLOGGER_LIVE_ENROLL_URL         https://localhost:<port> (loopback, test CA)
 * - ROMLOGGER_LIVE_ENROLL_CA          PEM of the private test CA (trusted explicitly; hostname still verified)
 * - ROMLOGGER_LIVE_ENROLL_ISSUE_CMD   shell command printing `enrollment issue` JSON for a synthetic vehicle
 * - ROMLOGGER_LIVE_ENROLL_REVOKE_CMD  shell command; the device_id is appended (credentials revoke)
 *
 * Codes and tokens are only held in memory and are never printed. Synthetic data only.
 */
class LiveEnrollmentTest {
    private val url = System.getenv("ROMLOGGER_LIVE_ENROLL_URL")
    private val caPath = System.getenv("ROMLOGGER_LIVE_ENROLL_CA")
    private val issueCmd = System.getenv("ROMLOGGER_LIVE_ENROLL_ISSUE_CMD")
    private val revokeCmd = System.getenv("ROMLOGGER_LIVE_ENROLL_REVOKE_CMD")
    private val fx = SyncTestFixture()

    @AfterTest fun close() = fx.close()

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("bash", "-c", cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "command failed" }
        return out
    }

    private fun issueCode(): String =
        Json.parseToJsonElement(sh(issueCmd!!)).jsonObject["pairing_code"]!!.jsonPrimitive.content

    private fun client(): OkHttpClient {
        val cert = File(caPath!!).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("test-ca", cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpAgentApi.defaultClient().newBuilder().sslSocketFactory(ctx.socketFactory, tm).build()
    }

    @Test fun enrollSendAckRejectAndRevoke() {
        assumeTrue("live enrollment env not set", listOf(url, caPath, issueCmd, revokeCmd).all { !it.isNullOrBlank() })
        val http = client()
        val settings = EnrollmentControllerTest.MemSettings()
        val tokens = EnrollmentControllerTest.LoggingTokens()
        val creds = ScopedCredentials(settings, tokens)
        val controller = EnrollmentController(
            OkHttpEnrollmentApi(http),
            EnrollmentApplier { c -> creds.applyEnrollment(c.baseUrl, c.deviceId, c.vehicleId, c.vehicleDisplayName, c.deviceToken) },
            { false }, fx.clock,
        )

        // Without the test CA the certificate is not trusted: refused before any code is sent.
        val untrusted = EnrollmentController(OkHttpEnrollmentApi(), EnrollmentApplier { error("must not apply") }, { false }, fx.clock)
        untrusted.submit(url!!, "00000000")
        assertEquals(EnrollmentState.Failed(EnrollmentFailure.TLS), untrusted.state.value)

        // Existing (manual, synthetic) configuration survives a rejected code.
        val oldDevice = uuid(); val oldVehicle = uuid()
        creds.saveSettings(AppSettings(serverBaseUrl = url, deviceId = oldDevice, vehicleId = oldVehicle))
        creds.saveToken("synthetic-old-token-0000000000")
        controller.submit(url, "9999-9999")
        assertEquals(EnrollmentState.Failed(EnrollmentFailure.CODE_REJECTED), controller.state.value)
        assertEquals(oldDevice, settings.settings.value.deviceId)
        assertEquals("synthetic-old-token-0000000000", creds.current()!!.token)

        // E1: grouped input of a fresh code -> 201 -> atomic switch.
        val code = issueCode()
        controller.submit("$url/", code.substring(0, 4) + "-" + code.substring(4))
        val ok = assertIs<EnrollmentState.Succeeded>(controller.state.value)
        assertEquals("合成テスト車両", ok.vehicleDisplayName)
        val scope = creds.current()!!
        assertTrue(scope.isTokenBound)
        val device = scope.deviceId; val vehicle = scope.vehicleId

        // E2: same code again -> rejected; new credentials kept.
        controller.submit(url, code)
        assertEquals(EnrollmentState.Failed(EnrollmentFailure.CODE_REJECTED), controller.state.value)
        assertEquals(device, creds.current()!!.deviceId)

        // Old-assignment run must stay local; new-assignment run is sent and ACKed over HTTPS.
        val oldRun = fx.newRun(deviceId = oldDevice, vehicleId = oldVehicle)
        fx.addEcu(oldRun, 4)
        val run = fx.newRun(deviceId = device, vehicleId = vehicle)
        fx.addEcu(run, 10)
        val engine = SyncEngine(fx.spool, OkHttpAgentApi.factory(http), creds::current, fx.clock, UuidGenerator)
        fx.drain(engine)
        assertEquals(SyncPhase.IDLE, engine.status.value.phase, "status ${engine.status.value.phase}")
        val stats = fx.spool.stats()
        assertEquals(4L, stats.pendingRecords) // only the old-assignment run remains
        assertTrue(fx.spool.count(SyncState.ACKED) >= 10)

        // E10: after revocation the token is refused; nothing more is ACKed.
        sh("$revokeCmd $device >/dev/null")
        fx.addEcu(run, 3)
        fx.drain(engine)
        assertEquals(SyncPhase.AUTH_FAILED, engine.status.value.phase)
        assertEquals(7L, fx.spool.stats().pendingRecords)
    }
}
