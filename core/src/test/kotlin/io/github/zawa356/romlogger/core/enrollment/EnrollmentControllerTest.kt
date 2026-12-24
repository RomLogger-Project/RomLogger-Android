package io.github.zawa356.romlogger.core.enrollment

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.sync.uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.HttpUrl
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic values only. */
class EnrollmentControllerTest {
    class MemSettings(initial: AppSettings = AppSettings()) : SettingsRepository {
        private val flow = MutableStateFlow(initial)
        override val settings: StateFlow<AppSettings> = flow
        var failNext = false
        override fun update(transform: (AppSettings) -> AppSettings) {
            if (failNext) { failNext = false; throw IllegalStateException("disk full") }
            flow.value = transform(flow.value)
        }
    }

    /** Persistent-store-like token store that records every write. */
    class LoggingTokens : TokenStore {
        private var token: String? = null
        private var origin: String? = null
        val ops = mutableListOf<String>()
        override fun getToken() = token
        override fun setToken(token: String?) { this.token = token; if (token == null) origin = null; ops += "set:${token != null}" }
        override fun getTokenOrigin() = origin
        override fun setTokenOrigin(origin: String?) { this.origin = origin }
        override fun setTokenFor(token: String?, origin: String?) {
            if (token.isNullOrEmpty() || origin.isNullOrEmpty()) { this.token = null; this.origin = null; ops += "clear" }
            else { this.token = token; this.origin = origin; ops += "bind:$origin" }
        }
    }

    private val url = "https://logger.example.test"
    private val oldDevice = uuid()
    private val oldVehicle = uuid()
    private val oldToken = "old-synthetic-token-0000000000"
    private val newDevice = uuid()
    private val newVehicle = uuid()
    private val newToken = "new-synthetic-token-1111111111"
    private val clock = MutableClock()
    private val settings = MemSettings()
    private val tokens = LoggingTokens()
    private val creds = ScopedCredentials(settings, tokens)
    private var recording = false

    private fun configureExisting() {
        creds.saveSettings(AppSettings(serverBaseUrl = url, deviceId = oldDevice, vehicleId = oldVehicle))
        creds.saveToken(oldToken)
        tokens.ops.clear()
    }

    private fun success(base: String = url) = ExchangeResult.Success(EnrolledCredentials(base, newDevice, newVehicle, "合成車両B", newToken))

    private fun controller(api: EnrollmentApi) = EnrollmentController(
        api,
        EnrollmentApplier { c -> creds.applyEnrollment(c.baseUrl, c.deviceId, c.vehicleId, c.vehicleDisplayName, c.deviceToken) },
        { recording }, clock,
    )

    @Test fun successSwitchesAllCredentialsTogether() {
        configureExisting()
        var seenUrl: HttpUrl? = null
        val c = controller { u, code -> seenUrl = u; assertEquals("01234567", code.digits); success() }
        assertTrue(c.submit(" https://logger.example.test/ ", "0123-4567"))
        assertEquals(EnrollmentState.Succeeded("合成車両B"), c.state.value)
        assertEquals("https://logger.example.test/", seenUrl.toString())
        val s = settings.settings.value
        assertEquals(url, s.serverBaseUrl); assertEquals(newDevice, s.deviceId); assertEquals(newVehicle, s.vehicleId)
        assertEquals("合成車両B", s.vehicleDisplayName)
        val scope = assertNotNull(creds.current())
        assertEquals(newToken, scope.token); assertTrue(scope.isTokenBound)
        assertEquals(listOf("clear", "bind:$url"), tokens.ops)
    }

    @Test fun failuresLeaveTheExistingConfigurationUntouched() {
        for (r in listOf(ExchangeResult.CodeRejected, ExchangeResult.BadRequest, ExchangeResult.NotReached,
                ExchangeResult.HttpsRequired, ExchangeResult.Unavailable,
                ExchangeResult.TlsFailure, ExchangeResult.OutcomeUnknown("x"), ExchangeResult.RateLimited(null))) {
            configureExisting()
            clock.advance(3_600_000)
            val before = settings.settings.value
            val c = controller { _, _ -> r }
            c.submit(url, "01234567")
            assertIs<EnrollmentState.Failed>(c.state.value, "$r")
            assertEquals(before, settings.settings.value)
            assertEquals(oldToken, creds.current()!!.token)
            assertTrue(tokens.ops.isEmpty(), "$r touched tokens")
        }
    }

    @Test fun invalidInputNeverCallsTheServer() {
        val calls = AtomicInteger()
        val c = controller { _, _ -> calls.incrementAndGet(); success() }
        c.submit("http://logger.example.test", "01234567")
        assertEquals(EnrollmentFailure.INVALID_URL, (c.state.value as EnrollmentState.Failed).failure)
        c.submit("http://127.0.0.1:8000", "01234567")
        assertEquals(EnrollmentFailure.INVALID_URL, (c.state.value as EnrollmentState.Failed).failure)
        c.submit(url, "1234")
        assertEquals(EnrollmentFailure.INVALID_CODE_FORMAT, (c.state.value as EnrollmentState.Failed).failure)
        assertEquals(0, calls.get())
    }

    @Test fun refusedWhileRecordingAndWhenRecordingStartsDuringTheRequest() {
        configureExisting()
        recording = true
        val calls = AtomicInteger()
        controller { _, _ -> calls.incrementAndGet(); success() }.also { c ->
            c.submit(url, "01234567")
            assertEquals(EnrollmentFailure.RECORDING_ACTIVE, (c.state.value as EnrollmentState.Failed).failure)
        }
        assertEquals(0, calls.get())
        recording = false
        controller { _, _ -> recording = true; success() }.also { c ->
            c.submit(url, "01234567")
            assertEquals(EnrollmentFailure.RECORDING_ACTIVE, (c.state.value as EnrollmentState.Failed).failure)
        }
        assertEquals(oldDevice, settings.settings.value.deviceId)
    }

    @Test fun doubleTapSendsOneRequest() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val c = controller { _, _ -> calls.incrementAndGet(); entered.countDown(); release.await(5, TimeUnit.SECONDS); success() }
        val t = thread { c.submit(url, "01234567") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(EnrollmentState.InProgress, c.state.value)
        assertFalse(c.submit(url, "01234567"))
        release.countDown(); t.join(5000)
        assertEquals(1, calls.get())
        assertIs<EnrollmentState.Succeeded>(c.state.value)
    }

    @Test fun rateLimitBlocksLocallyUntilRetryAfter() {
        val calls = AtomicInteger()
        var next: ExchangeResult = ExchangeResult.RateLimited(60)
        val c = controller { _, _ -> calls.incrementAndGet(); next }
        c.submit(url, "01234567")
        assertEquals(EnrollmentState.Failed(EnrollmentFailure.RATE_LIMITED, 60), c.state.value)
        next = success()
        clock.advance(30_000)
        c.submit(url, "01234567")
        assertEquals(EnrollmentFailure.RATE_LIMITED, (c.state.value as EnrollmentState.Failed).failure)
        assertEquals(1, calls.get())
        clock.advance(31_000)
        c.submit(url, "01234567")
        assertIs<EnrollmentState.Succeeded>(c.state.value)
        assertEquals(2, calls.get())
    }

    @Test fun retryAfterNetworkFailureUsesTheSameFlow() {
        var next: ExchangeResult = ExchangeResult.NotReached
        val c = controller { _, _ -> next }
        c.submit(url, "01234567")
        assertEquals(EnrollmentFailure.NOT_REACHED, (c.state.value as EnrollmentState.Failed).failure)
        next = success()
        c.submit(url, "01234567")
        assertIs<EnrollmentState.Succeeded>(c.state.value)
    }

    @Test fun outcomeUnknownAllowsExactlyOneResendOfTheSameCode() {
        configureExisting()
        val calls = AtomicInteger()
        var next: ExchangeResult = ExchangeResult.OutcomeUnknown("io")
        val c = controller { _, _ -> calls.incrementAndGet(); next }
        c.submit(url, "01234567")
        assertEquals(EnrollmentFailure.OUTCOME_UNKNOWN, (c.state.value as EnrollmentState.Failed).failure)
        c.submit(url, "0123 4567") // same code, normalized
        assertEquals(EnrollmentFailure.OUTCOME_UNKNOWN_FINAL, (c.state.value as EnrollmentState.Failed).failure)
        next = success()
        c.submit(url, "01234567") // refused locally: no third send
        assertEquals(EnrollmentFailure.OUTCOME_UNKNOWN_FINAL, (c.state.value as EnrollmentState.Failed).failure)
        assertEquals(2, calls.get())
        assertEquals(oldDevice, settings.settings.value.deviceId) // existing credentials kept
        assertEquals(oldToken, creds.current()!!.token)
        c.submit(url, "76543210") // a new code works
        assertIs<EnrollmentState.Succeeded>(c.state.value)
        assertEquals(3, calls.get())
    }

    @Test fun resendAfterUnknownCanSucceedOrBeRejected() {
        var next: ExchangeResult = ExchangeResult.OutcomeUnknown("io")
        val c = controller { _, _ -> next }
        c.submit(url, "01234567")
        next = success()
        c.submit(url, "01234567")
        assertIs<EnrollmentState.Succeeded>(c.state.value)

        val d = controller { _, _ -> next }
        next = ExchangeResult.OutcomeUnknown("503")
        d.submit(url, "11112222")
        next = ExchangeResult.CodeRejected // already committed on the Server
        d.submit(url, "11112222")
        assertEquals(EnrollmentFailure.CODE_REJECTED, (d.state.value as EnrollmentState.Failed).failure)
    }

    @Test fun applyFailureNeverLeavesNewIdsWithOldToken() {
        configureExisting()
        settings.failNext = true
        val c = controller { _, _ -> success() }
        c.submit(url, "01234567")
        assertEquals(EnrollmentFailure.APPLY_FAILED, (c.state.value as EnrollmentState.Failed).failure)
        // Old token was cleared first; settings write failed: nothing is configured, nothing is sent.
        assertNull(creds.current())
        assertEquals(oldDevice, settings.settings.value.deviceId)
    }

    @Test fun messagesNeverContainSecrets() {
        val states = EnrollmentFailure.entries.map { EnrollmentState.Failed(it, 5) } +
            listOf(EnrollmentState.InProgress, EnrollmentState.Succeeded("合成車両B"))
        for (s in states) {
            val m = assertNotNull(EnrollmentMessages.text(s))
            assertFalse(m.contains("01234567") || m.contains(newToken))
        }
        assertNull(EnrollmentMessages.text(EnrollmentState.Idle))
    }

    @Test fun manualAssignmentChangeDropsTheEnrolledVehicleName() {
        creds.applyEnrollment(url, newDevice, newVehicle, "合成車両B", newToken)
        // Unrelated change keeps the name.
        creds.saveSettings(settings.settings.value.copy(ackedRetentionDays = 3))
        assertEquals("合成車両B", settings.settings.value.vehicleDisplayName)
        creds.saveSettings(settings.settings.value.copy(vehicleId = uuid()))
        assertNull(settings.settings.value.vehicleDisplayName)
        assertEquals(ConnectionScopes.originOf(url), tokens.getTokenOrigin())
    }
}
