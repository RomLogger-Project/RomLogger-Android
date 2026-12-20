package io.github.zawa356.romlogger.core.enrollment

import io.github.zawa356.romlogger.core.sync.API_PREFIX
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.WireErrorResponse
import io.github.zawa356.romlogger.core.sync.WireJson
import io.github.zawa356.romlogger.core.util.isUuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Device enrollment (pairing-code exchange) client for Server contract
 * docs/interfaces/device_enrollment_v1.md v1.0 (RomRaiderServer main a1733b2, 2026-12-20):
 *
 *   POST {base}/api/agent/v1/enrollment/exchange   (no Authorization header)
 *   request  {"code":"01234567"}   (^[0-9]{8}$; client normalizes separators/full-width)
 *   success  201 only {"device_id","vehicle_id","vehicle_display_name","device_token"}
 *   failure  wire v1 error body; branch on HTTP status + error.code (see [OkHttpEnrollmentApi.classify])
 */
object EnrollmentContract {
    const val VERSION = "1.0"
    val PATH: List<String> = API_PREFIX.trim('/').split('/') + listOf("enrollment", "exchange")
}

@Serializable
data class WireEnrollmentRequest(val code: String) {
    override fun toString(): String = "WireEnrollmentRequest(code=****)"
}

@Serializable
data class WireEnrollmentResponse(
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("vehicle_id") val vehicleId: String? = null,
    @SerialName("vehicle_display_name") val vehicleDisplayName: String? = null,
    @SerialName("device_token") val deviceToken: String? = null,
) {
    override fun toString(): String = "WireEnrollmentResponse(device=$deviceId, vehicle=$vehicleId)"
}

/** Validated credentials returned by a successful exchange. Never prints the token. */
class EnrolledCredentials(
    val baseUrl: String,
    val deviceId: String,
    val vehicleId: String,
    val vehicleDisplayName: String,
    val deviceToken: String,
) {
    override fun toString(): String = "EnrolledCredentials(device=$deviceId, vehicle=$vehicleId)"
}

/** Result of one exchange attempt. No variant carries the code or the token in text form. */
sealed class ExchangeResult {
    data class Success(val credentials: EnrolledCredentials) : ExchangeResult()

    /** 400 ENROLLMENT_CODE_REJECTED: invalid, expired, used or revoked (not distinguished). Do not resend. */
    object CodeRejected : ExchangeResult()

    /** 422 / 413 / other 4xx body errors (should not happen after [PairingCode.parse]). */
    object BadRequest : ExchangeResult()

    /** 403 HTTPS_REQUIRED: the request reached the API without HTTPS (proxy setup / wrong URL). */
    object HttpsRequired : ExchangeResult()

    /** 503 ENROLLMENT_UNAVAILABLE (pairing disabled on the Server) or 404 (no such endpoint). Contact the admin. */
    object Unavailable : ExchangeResult()

    /** Too many attempts. [retryAfterSec] from Retry-After when present. */
    data class RateLimited(val retryAfterSec: Long?) : ExchangeResult()

    /** The request never reached the Server (DNS, connect refused). Same code may be retried. */
    object NotReached : ExchangeResult()

    /** TLS handshake / certificate verification failed. Never bypassed. */
    object TlsFailure : ExchangeResult()

    /**
     * The Server may or may not have consumed the code and created a device (timeout or
     * disconnect after sending, 503 STORAGE_UNAVAILABLE, other 5xx, malformed 2xx, redirect).
     * Credentials are NOT applied. Contract §6: the same code may be resent once by the user;
     * the administrator revokes an orphaned device with the existing CLI.
     */
    data class OutcomeUnknown(val reason: String) : ExchangeResult()
}

fun interface EnrollmentApi {
    fun exchange(baseUrl: HttpUrl, code: PairingCode): ExchangeResult
}

/** URL policy for enrollment: https only, no loopback/http exception (unlike the test path of wire v1). */
object EnrollmentUrlPolicy {
    const val MAX_LENGTH = 2048

    sealed class Check {
        data class Ok(val url: HttpUrl, val normalized: String) : Check()
        data class Rejected(val reason: String) : Check()
    }

    fun check(raw: String): Check {
        val s = raw.trim()
        if (s.isEmpty()) return Check.Rejected("empty")
        if (s.length > MAX_LENGTH || s.any { it.isWhitespace() || it.isISOControl() }) return Check.Rejected("malformed")
        val url = s.toHttpUrlOrNull() ?: return Check.Rejected("malformed")
        if (url.scheme != "https") return Check.Rejected("https_required")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return Check.Rejected("credentials_in_url")
        if (url.query != null || url.fragment != null) return Check.Rejected("query_or_fragment")
        if (url.pathSegments.any { it == "." || it == ".." }) return Check.Rejected("dot_segment")
        val segs = url.pathSegments.filter { it.isNotEmpty() }
        val b = url.newBuilder().encodedPath("/")
        segs.forEach { b.addPathSegment(it) }
        val clean = b.build()
        return Check.Ok(clean, clean.toString().trimEnd('/'))
    }
}

/** Response validation shared by the client and tests. */
object EnrollmentResponseValidator {
    const val MAX_DISPLAY_NAME = 100
    const val MIN_TOKEN = 16
    const val MAX_TOKEN = 512

    fun validate(baseUrl: String, r: WireEnrollmentResponse): EnrolledCredentials? {
        val device = r.deviceId?.lowercase()?.takeIf { isUuid(it) } ?: return null
        val vehicle = r.vehicleId?.lowercase()?.takeIf { isUuid(it) } ?: return null
        val name = r.vehicleDisplayName?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= MAX_DISPLAY_NAME && it.none { c -> c.isISOControl() }
        } ?: return null
        val token = r.deviceToken?.takeIf { t ->
            t.length in MIN_TOKEN..MAX_TOKEN && t.all { it in '\u0021'..'\u007e' }
        } ?: return null
        return EnrolledCredentials(baseUrl, device, vehicle, name, token)
    }
}

/**
 * OkHttp implementation. Redirects are never followed (a 3xx would otherwise carry the code
 * to another host), responses are size-capped, no cache is used, and exception texts are
 * reduced to their class names so neither code nor token can leak into messages.
 */
class OkHttpEnrollmentApi(
    private val client: OkHttpClient = OkHttpAgentApi.defaultClient(),
    private val maxResponseBytes: Long = 16L * 1024,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : EnrollmentApi {

    private val safeClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .cache(null)
        .build()

    override fun exchange(baseUrl: HttpUrl, code: PairingCode): ExchangeResult {
        val url = baseUrl.newBuilder().apply { EnrollmentContract.PATH.forEach { addPathSegment(it) } }.build()
        val body = WireJson.batch.encodeToString(WireEnrollmentRequest.serializer(), WireEnrollmentRequest(code.digits))
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val base = baseUrl.toString().trimEnd('/')
        return try {
            safeClient.newCall(request).execute().use { classify(base, it) }
        } catch (e: UnknownHostException) {
            ExchangeResult.NotReached
        } catch (e: ConnectException) {
            ExchangeResult.NotReached
        } catch (e: NoRouteToHostException) {
            ExchangeResult.NotReached
        } catch (e: SSLException) {
            ExchangeResult.TlsFailure
        } catch (e: IOException) {
            // Sent (or possibly sent) but no answer: the Server may have consumed the code.
            ExchangeResult.OutcomeUnknown("io_${e.javaClass.simpleName}")
        } catch (e: IllegalStateException) {
            ExchangeResult.OutcomeUnknown("client_${e.javaClass.simpleName}")
        }
    }

    internal fun classify(base: String, resp: Response): ExchangeResult {
        val status = resp.code
        val text = readCapped(resp)
        val errorCode = if (status in 200..299) null else text?.let { parseError(it) }?.error?.code
        return when {
            status == 201 -> {
                val parsed = text?.let {
                    try { WireJson.response.decodeFromString(WireEnrollmentResponse.serializer(), it) } catch (e: Exception) { null }
                }
                val creds = parsed?.let { EnrollmentResponseValidator.validate(base, it) }
                if (creds != null) ExchangeResult.Success(creds) else ExchangeResult.OutcomeUnknown("invalid_success_body")
            }
            status in 200..299 -> ExchangeResult.OutcomeUnknown("unexpected_$status")
            status in 300..399 -> ExchangeResult.OutcomeUnknown("redirect_refused")
            status == 400 && errorCode == E_CODE_REJECTED -> ExchangeResult.CodeRejected
            status == 400 || status == 413 || status == 422 -> ExchangeResult.BadRequest
            status == 429 -> ExchangeResult.RateLimited(OkHttpAgentApi.parseRetryAfter(resp.header("Retry-After"), nowMs()))
            status == 403 && errorCode == E_HTTPS_REQUIRED -> ExchangeResult.HttpsRequired
            status == 503 && errorCode == E_UNAVAILABLE -> ExchangeResult.Unavailable
            status == 404 -> ExchangeResult.Unavailable
            // 503 STORAGE_UNAVAILABLE, other 5xx and anything unexpected: the code may have been consumed.
            else -> ExchangeResult.OutcomeUnknown("http_$status")
        }
    }

    private fun parseError(text: String): WireErrorResponse? =
        try { WireJson.response.decodeFromString(WireErrorResponse.serializer(), text) } catch (e: Exception) { null }

    private fun readCapped(resp: Response): String? {
        val body = resp.body ?: return null
        return try {
            val source = body.source()
            source.request(maxResponseBytes + 1)
            if (source.buffer.size > maxResponseBytes) null else source.buffer.readUtf8()
        } catch (e: IOException) {
            null
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()
        const val E_CODE_REJECTED = "ENROLLMENT_CODE_REJECTED"
        const val E_HTTPS_REQUIRED = "HTTPS_REQUIRED"
        const val E_UNAVAILABLE = "ENROLLMENT_UNAVAILABLE"
    }
}
