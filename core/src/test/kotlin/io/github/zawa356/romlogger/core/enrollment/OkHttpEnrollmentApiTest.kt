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

    @Test fun onlyStatus201IsSuccess() {
        // Contract v1.0 §3: 201 only; any other 2xx is unexpected and never applied.
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
    }

    @Test fun incompleteOrInvalidSuccessBodyIsNeverApplied() {
        for (body in listOf(okBody(name = null), okBody(tok = null), okBody(dev = "not-a-uuid"), okBody(tok = "short"),
                okBody(name = " "), "not json", "")) {
            mock.enqueue(MockResponse().setResponseCode(201).setBody(body))
            assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code), body)
        }
    }

    private fun err(status: Int, code: String, retryable: Boolean = false) = MockResponse().setResponseCode(status)
        .setHeader("Cache-Control", "no-store")
        .setBody("""{"request_id":"${UUID.randomUUID()}","error":{"code":"$code","message":"fixed","retryable":$retryable,"details":{}}}""")

    /** Contract v1.0 §4 failure table / §8 examples E2–E8. */
    @Test fun failureTableFromContract() {
        val cases = listOf(
            err(400, "ENROLLMENT_CODE_REJECTED") to ExchangeResult.CodeRejected::class,   // E2/E3/E4
            err(422, "INVALID_REQUEST") to ExchangeResult.BadRequest::class,             // E5/E6
            err(413, "PAYLOAD_TOO_LARGE") to ExchangeResult.BadRequest::class,
            err(400, "SOMETHING_ELSE") to ExchangeResult.BadRequest::class,
            err(403, "HTTPS_REQUIRED") to ExchangeResult.HttpsRequired::class,           // E8
            err(503, "ENROLLMENT_UNAVAILABLE") to ExchangeResult.Unavailable::class,
            err(503, "STORAGE_UNAVAILABLE", retryable = true) to ExchangeResult.OutcomeUnknown::class,
            err(404, "NOT_FOUND") to ExchangeResult.Unavailable::class,
            err(401, "UNAUTHORIZED") to ExchangeResult.OutcomeUnknown::class,
            err(403, "FORBIDDEN") to ExchangeResult.OutcomeUnknown::class,
        )
        for ((resp, expected) in cases) {
            mock.enqueue(resp)
            val r = api.exchange(mock.url("/"), code)
            assertEquals(expected, r::class, "${resp.status}")
        }
    }

    @Test fun rateLimitCarriesRetryAfter() {
        mock.enqueue(err(429, "ENROLLMENT_RATE_LIMITED", retryable = true).setHeader("Retry-After", "42"))  // E7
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
        mock.enqueue(MockResponse().setResponseCode(201).setBody(okBody().dropLast(1) + ",\"pad\":\"" + "p".repeat(20_000) + "\"}"))
        assertIs<ExchangeResult.OutcomeUnknown>(api.exchange(mock.url("/"), code))
    }

    @Test fun slowServerTimesOutAsOutcomeUnknown() {
        val fast = OkHttpEnrollmentApi(okhttp3.OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build())
        mock.enqueue(MockResponse().setBody(okBody()).setHeadersDelay(2, TimeUnit.SECONDS))
        assertIs<ExchangeResult.OutcomeUnknown>(fast.exchange(mock.url("/"), code))
    }
}
