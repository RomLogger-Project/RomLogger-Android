package io.github.zawa356.romlogger.core.enrollment

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wire behaviour against MockWebServer (plain http on loopback is only possible here because
 * the client takes an already validated URL; the controller refuses non-https URLs).
 * All values are synthetic.
 */
class OkHttpEnrollmentApiTest {
    private val mock = MockWebServer().also { it.start() }
    private val api = OkHttpEnrollmentApi()
    private val code = PairingCode.parse("01234567")!!
    private val device = UUID.randomUUID().toString()
    private val vehicle = UUID.randomUUID().toString()
    private val token = "synthetic-token-" + "x".repeat(48)

    @After fun tearDown() = mock.shutdown()

    private fun okBody(name: String? = "合成テスト車両", tok: String? = token, dev: String? = device) =
        buildString {
            append("{")
            listOfNotNull(
                dev?.let { "\"device_id\":\"$it\"" }, "\"vehicle_id\":\"$vehicle\"",
                name?.let { "\"vehicle_display_name\":\"$it\"" }, tok?.let { "\"device_token\":\"$it\"" },
                "\"extra\":1",
            ).joinTo(this, ",")
            append("}")
        }

    @Test fun successSendsOnlyCodeWithoutAuthorization() {
        mock.enqueue(MockResponse().setResponseCode(201).setBody(okBody()))
        val r = api.exchange(mock.url("/base/"), code)
        val c = assertIs<ExchangeResult.Success>(r).credentials
        assertEquals(device, c.deviceId); assertEquals(vehicle, c.vehicleId)
        assertEquals("合成テスト車両", c.vehicleDisplayName); assertEquals(token, c.deviceToken)
        assertTrue(!c.toString().contains(token))
        val req = mock.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/base/api/agent/v1/enrollment/exchange", req.path)
        assertNull(req.getHeader("Authorization"))
        assertEquals("no-store", req.getHeader("Cache-Control"))
        assertEquals(JsonObject(mapOf("code" to JsonPrimitive("01234567"))), Json.parseToJsonElement(req.body.readUtf8()))
    }

    @Test fun status200AlsoAccepted() {
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        assertIs<ExchangeResult.Success>(api.exchange(mock.url("/"), code))
    }

    @Test fun incompleteOrInvalidSuccessBodyIsNeverApplied() {
        for (body in listOf(okBody(name = null), okBody(tok = null), okBody(dev = "not-a-uuid"), okBody(tok = "short"),
                okBody(name = " "), "not json", "")) {
            mock.enqueue(MockResponse().setResponseCode(200).setBody(body))
            assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code), body)
        }
    }

    @Test fun rejectedCodesMapToOneResult() {
        for (s in listOf(401, 403, 404, 409, 410)) {
            mock.enqueue(MockResponse().setResponseCode(s).setBody("""{"request_id":"r","error":{"code":"X","message":"m","retryable":false}}"""))
            assertIs<ExchangeResult.CodeRejected>(api.exchange(mock.url("/"), code), "status $s")
        }
        mock.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"ENROLLMENT_CODE_INVALID","message":"m","retryable":false}}"""))
        assertIs<ExchangeResult.CodeRejected>(api.exchange(mock.url("/"), code))
        mock.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":{"code":"INVALID_REQUEST","message":"m","retryable":false}}"""))
        assertIs<ExchangeResult.BadRequest>(api.exchange(mock.url("/"), code))
    }

    @Test fun rateLimitCarriesRetryAfter() {
        mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "42"))
        assertEquals(42L, assertIs<ExchangeResult.RateLimited>(api.exchange(mock.url("/"), code)).retryAfterSec)
    }

    @Test fun serverErrorIsOutcomeUnknown() {
        mock.enqueue(MockResponse().setResponseCode(500))
        assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
    }

    @Test fun redirectIsNotFollowedSoTheCodeStaysOnTheServer() {
        val other = MockWebServer().also { it.start() }
        try {
            mock.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/steal").toString()))
            assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
            assertEquals(0, other.requestCount)
        } finally { other.shutdown() }
    }

    @Test fun disconnectAfterSendIsOutcomeUnknown() {
        mock.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
    }

    @Test fun refusedConnectionIsNotReached() {
        val url = mock.url("/")
        mock.shutdown()
        assertIs<ExchangeResult.NotReached>(api.exchange(url, code))
    }

    @Test fun oversizedBodyIsRejected() {
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okBody().dropLast(1) + ",\"pad\":\"" + "p".repeat(20_000) + "\"}"))
        assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
    }

    @Test fun slowServerTimesOutAsOutcomeUnknown() {
        val fast = OkHttpEnrollmentApi(okhttp3.OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build())
        mock.enqueue(MockResponse().setBody(okBody()).setHeadersDelay(2, TimeUnit.SECONDS))
        assertIs<ExchangeResult.OutcomeUnknown>(fast.exchange(mock.url("/"), code))
    }
}
