package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.KSerializer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * wire v1 HTTP client over OkHttp.
 *
 * - `Authorization: Bearer <token>` on every call; the token is never logged or put into
 *   an error message.
 * - URL policy: https required; plain http only for loopback hosts (local mock/tests).
 *   Anything else yields [ApiResult.NotConfigured] without touching the network.
 * - TLS verification is the platform default and is never relaxed here. Redirects are not
 *   followed (a redirect must not carry the bearer token elsewhere).
 * - Responses are decoded leniently (unknown keys ignored) and read with a size cap.
 *   A 2xx whose body cannot be decoded is a [ApiResult.NetworkError]: outcome unknown.
 *
 * [baseUrlProvider] is read on every call so a settings change takes effect immediately.
 */
class OkHttpAgentApi(
    private val baseUrlProvider: () -> String?,
    private val tokenProvider: () -> String?,
    private val client: OkHttpClient = defaultClient(),
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : AgentApi {

    constructor(baseUrl: String, tokenProvider: () -> String?, client: OkHttpClient = defaultClient()) :
        this({ baseUrl }, tokenProvider, client)

    override fun putProfileRevision(req: WireProfileRevisionRequest): ApiResult<WireProfileRevisionResponse> =
        call("PUT", listOf("profile-revisions", req.profileRevisionId),
            WireJson.batch.encodeToString(WireProfileRevisionRequest.serializer(), req),
            WireProfileRevisionResponse.serializer())

    @Volatile override var announcedBatchBytes: Int? = null
        private set
    /** Whether the last batch answer below 500 announced gzip request bodies. */
    @Volatile private var gzipAnnounced = false
    /** The Server could not read a gzip body: this connection stays uncompressed, whatever is announced. */
    @Volatile private var gzipRefused = false

    /**
     * gzip (#62, wire v1 §4.6) only after a batch answer announced it (`Accept-Encoding: gzip`), so a
     * Server that cannot read it does not get it. When an answer is about the encoding, not the
     * records, nothing was stored: the same JSON goes out once more, uncompressed, and only that
     * answer reaches the caller. Otherwise the caller would split or quarantine good records.
     */
    override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> {
        val json = encodeBatch(req).toByteArray(Charsets.UTF_8)
        if (!gzipAnnounced || gzipRefused || json.size < GZIP_MIN_BYTES) return postBatchBody(json, gzip = false).result
        val answer = postBatchBody(gzip(json), gzip = true, rawBytes = json.size)
        val error = answer.result as? ApiResult.HttpError ?: return answer.result
        when {
            // An older Server or a relay answered, not one that knows gzip.
            !answer.announced && error.httpStatus in GZIP_UNAWARE_REFUSALS -> Unit
            error.httpStatus == 415 || error.httpStatus == 400 && error.error?.error?.code == GZIP_UNREADABLE -> gzipRefused = true
            else -> return error
        }
        return postBatchBody(json, gzip = false).result
    }

    private class BatchAnswer(val result: ApiResult<WireBatchResponse>, val announced: Boolean)

    private fun postBatchBody(body: ByteArray, gzip: Boolean, rawBytes: Int = body.size): BatchAnswer {
        var announced = false
        val result = exchange("POST", listOf("telemetry", "batches"), SentOnce(body.toRequestBody(JSON_MEDIA)), "application/json",
            client, contentEncoding = if (gzip) "gzip" else null, rawBytes = rawBytes) { resp ->
            announced = announcesGzip(resp.headers("Accept-Encoding"))
            if (resp.code < 500) { // a 5xx says nothing about gzip (§4.6) or the size
                gzipAnnounced = announced
                announcedBatchBytes = resp.header(BATCH_BYTES_HEADER)?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            }
            handle(resp, WireBatchResponse.serializer())
        }
        return BatchAnswer(result, announced)
    }

    override fun postStatus(req: WireStatusRequest): ApiResult<WireStatusResult> =
        call("POST", listOf("status"),
            encodeStatus(req),
            WireStatusResult.serializer())

    override fun claim(req: WireClaimRequest): ApiResult<WireClaimResponse> =
        call("POST", listOf("commands", "claim"),
            encodeClaim(req),
            WireClaimResponse.serializer())

    override fun report(req: WireReportRequest): ApiResult<WireStatusResult> =
        call("POST", listOf("commands", req.commandId, "report"),
            WireJson.keepNulls.encodeToString(WireReportRequest.serializer(), req),
            WireStatusResult.serializer())

    override fun reconcile(req: WireReconcileRequest): ApiResult<WireReconcileResponse> =
        call("POST", listOf("reconcile"),
            WireJson.keepNulls.encodeToString(WireReconcileRequest.serializer(), req),
            WireReconcileResponse.serializer())

    override fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest): ApiResult<WireStatusResult> =
        call("PUT", listOf("capability-snapshots", snapshotId),
            WireJson.batch.encodeToString(WireCapabilitySnapshotRequest.serializer(), req),
            WireStatusResult.serializer())

    override fun claimDisplay(req: WireDisplayClaimRequest): ApiResult<WireDisplayClaimResponse> =
        call("POST", listOf("display", "claim"),
            WireJson.keepNulls.encodeToString(WireDisplayClaimRequest.serializer(), req),
            WireDisplayClaimResponse.serializer())

    override fun reportDisplay(req: WireDisplayReportRequest): ApiResult<WireStatusResult> =
        call("POST", listOf("display", req.displayRequestId, "reports"),
            WireJson.keepNulls.encodeToString(WireDisplayReportRequest.serializer(), req),
            WireStatusResult.serializer())

    override fun claimRecording(req: WireRecordingClaimRequest): ApiResult<WireRecordingClaimResponse> =
        call("POST", listOf("recording", "claim"),
            WireJson.keepNulls.encodeToString(WireRecordingClaimRequest.serializer(), req),
            WireRecordingClaimResponse.serializer())

    override fun reportRecording(req: WireRecordingReportRequest): ApiResult<WireStatusResult> =
        call("POST", listOf("recording", req.recordingRequestId, "reports"),
            WireJson.keepNulls.encodeToString(WireRecordingReportRequest.serializer(), req),
            WireStatusResult.serializer())

    override fun checkDefinition(req: WireDefinitionCheckRequest): ApiResult<WireDefinitionCheckResponse> =
        call("POST", listOf("logger-definition", "check"),
            WireJson.keepNulls.encodeToString(WireDefinitionCheckRequest.serializer(), req),
            WireDefinitionCheckResponse.serializer())

    override fun checkLearningRanges(req: WireLearningRangesCheckRequest): ApiResult<WireLearningRangesCheckResponse> =
        call("POST", listOf("learning-ranges", "check"),
            WireJson.keepNulls.encodeToString(WireLearningRangesCheckRequest.serializer(), req),
            WireLearningRangesCheckResponse.serializer())

    override fun putLearningReading(readingId: String, req: WireLearningReading): ApiResult<WireStatusResult> =
        call("PUT", listOf("learning-values", readingId),
            WireJson.keepNulls.encodeToString(WireLearningReading.serializer(), req),
            WireStatusResult.serializer())

    /** gzip is negotiated and undone by OkHttp; [sizeBytes] is the size after that. */
    override fun downloadDefinition(sha256: String, sizeBytes: Long, aborted: () -> Boolean): ApiResult<ByteArray> =
        exchange("GET", listOf("logger-definition", sha256, "content"), null, "application/xml",
            client.newBuilder().callTimeout(DOWNLOAD_TIMEOUT_MIN, TimeUnit.MINUTES).build()) { resp ->
            if (resp.code !in 200..299) return@exchange httpError(resp)
            val source = resp.body?.source() ?: return@exchange ApiResult.NetworkError("HTTP ${resp.code}: response body missing")
            val out = Buffer()
            while (true) {
                if (aborted()) return@exchange ApiResult.NetworkError("download aborted")
                if (source.read(out, DOWNLOAD_CHUNK_BYTES) == -1L) break
                if (out.size > sizeBytes) return@exchange ApiResult.NetworkError("response body larger than announced")
            }
            ApiResult.Ok(resp.code, out.readByteArray())
        }

    private fun <T> call(
        method: String,
        segments: List<String>,
        json: String,
        serializer: KSerializer<T>,
    ): ApiResult<T> = exchange(method, segments, SentOnce(json.toRequestBody(JSON_MEDIA)), "application/json", client) { handle(it, serializer) }

    private fun <T> exchange(
        method: String,
        segments: List<String>,
        body: RequestBody?,
        accept: String,
        http: OkHttpClient,
        contentEncoding: String? = null,
        rawBytes: Int = 0,
        handle: (Response) -> ApiResult<T>,
    ): ApiResult<T> {
        val base = when (val v = validateBaseUrl(baseUrlProvider())) {
            is UrlCheck.Ok -> v.url
            is UrlCheck.Rejected -> return ApiResult.NotConfigured(v.reason)
        }
        val token = tokenProvider()
        if (token.isNullOrEmpty()) return ApiResult.NotConfigured("device token not set")
        if (!isValidToken(token)) return ApiResult.NotConfigured("device token has invalid characters or length")

        val url = base.newBuilder().apply {
            API_PREFIX.trim('/').split('/').forEach { addPathSegment(it) }
            segments.forEach { addPathSegment(it) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", accept)
            .apply {
                contentEncoding?.let {
                    header("Content-Encoding", it)
                    tag(UncompressedSize::class.java, UncompressedSize(rawBytes))
                }
            }
            .method(method, body)
            .build()

        return try {
            http.newCall(request).execute().use(handle)
        } catch (e: IOException) {
            ApiResult.NetworkError("I/O failure: ${e.javaClass.simpleName}")
        } catch (e: IllegalStateException) {
            ApiResult.NetworkError("HTTP client failure: ${e.javaClass.simpleName}")
        }
    }

    private fun <T> handle(resp: Response, serializer: KSerializer<T>): ApiResult<T> {
        val code = resp.code
        if (code in 200..299) {
            val text = readCapped(resp)
            if (text == null) return ApiResult.NetworkError("HTTP $code: response body missing or too large")
            return try {
                ApiResult.Ok(code, WireJson.response.decodeFromString(serializer, text))
            } catch (e: Exception) {
                ApiResult.NetworkError("HTTP $code: unparseable response body")
            }
        }
        return httpError(resp)
    }

    private fun httpError(resp: Response): ApiResult.HttpError {
        val error = readCapped(resp)?.let {
            try {
                WireJson.response.decodeFromString(WireErrorResponse.serializer(), it)
            } catch (e: Exception) {
                null
            }
        }
        return ApiResult.HttpError(resp.code, error, parseRetryAfter(resp.header("Retry-After"), nowMs()))
    }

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
        /** `logger_state_reason` is left out when there is none: Servers before recording start v1 refuse unknown keys. */
        fun encodeStatus(req: WireStatusRequest): String {
            val all = WireJson.keepNulls.encodeToJsonElement(WireStatusRequest.serializer(), req).jsonObject
            return (if (req.loggerStateReason == null) JsonObject(all - "logger_state_reason") else all).toString()
        }

        /**
         * Claim JSON. `applied_plan_revision_id` is present only when [WireClaimRequest.includeAppliedPlan]
         * (wire v1.3), then as a UUID or an explicit null; otherwise the key is absent (legacy).
         */
        fun encodeClaim(req: WireClaimRequest): String {
            val base = WireJson.keepNulls.encodeToJsonElement(WireClaimRequest.serializer(), req).jsonObject
            if (!req.includeAppliedPlan) return JsonObject(base - "applied_plan_revision_id").toString()
            return JsonObject(base + ("applied_plan_revision_id" to (req.appliedPlanRevisionId?.let { JsonPrimitive(it) } ?: JsonNull))).toString()
        }

        /**
         * Factory for scope-pinned clients: URL and token always come from the same
         * [ConnectionScope], so one server's token is never sent to another server.
         */
        fun factory(client: OkHttpClient = defaultClient()): AgentApiFactory =
            AgentApiFactory { scope -> OkHttpAgentApi({ scope.baseUrl }, { scope.token }, client) }

        const val DEFAULT_MAX_RESPONSE_BYTES: Long = 256L * 1024
        /** A definition is a few MiB: longer than any JSON call on a slow mobile link. */
        private const val DOWNLOAD_TIMEOUT_MIN = 5L
        private const val DOWNLOAD_CHUNK_BYTES = 64L * 1024
        /** Proposed with docs/progress/upload-backlog.md; sent by a Server without the limit of 128 records. */
        internal const val BATCH_BYTES_HEADER = "RomLogger-Max-Batch-Bytes"
        /** Below this a batch is one packet either way. */
        internal const val GZIP_MIN_BYTES = 1024
        private val GZIP_UNAWARE_REFUSALS = setOf(400, 413, 415, 422)
        private const val GZIP_UNREADABLE = "INVALID_CONTENT_ENCODING"

        private fun gzip(body: ByteArray): ByteArray =
            ByteArrayOutputStream(body.size / 8).also { out -> GZIPOutputStream(out).use { it.write(body) } }.toByteArray()

        /** `gzip` listed and not switched off with `q=0`. */
        internal fun announcesGzip(acceptEncoding: List<String>): Boolean =
            acceptEncoding.flatMap { it.split(',') }.any { item ->
                val parts = item.split(';').map { it.trim().lowercase() }
                parts[0] == "gzip" && parts.drop(1).none { it.startsWith("q=") && it.removePrefix("q=").toDoubleOrNull() == 0.0 }
            }

        /** One-shot: OkHttp never transmits it a second time; the caller decides about resending. */
        private class SentOnce(private val body: RequestBody) : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }

        private val JSON_MEDIA = "application/json".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            // Lets a call go on to the host's next address when one cannot be connected. Without it, one
            // dropped connection to a host with a reachable and an unreachable address (e.g. IPv4 + dead
            // IPv6) makes every later call try only the unreachable one. [SentOnce] keeps it from
            // repeating a request that may already have reached the Server.
            .retryOnConnectionFailure(true)
            .build()

        fun encodeBatch(req: WireBatchRequest): String =
            WireJson.batch.encodeToString(WireBatchRequest.serializer(), req)

        /** Retry-After as delta-seconds or HTTP-date; null if absent/unparseable. */
        fun parseRetryAfter(value: String?, nowMs: Long): Long? {
            val v = value?.trim()
            if (v.isNullOrEmpty()) return null
            v.toLongOrNull()?.let { return if (it >= 0) it else null }
            return try {
                val at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                ((at - nowMs) / 1000).coerceAtLeast(0)
            } catch (e: Exception) {
                null
            }
        }

        private fun isValidToken(token: String): Boolean =
            token.length <= 512 && token.all { it in '\u0021'..'\u007e' }

        fun isLoopbackHost(host: String): Boolean {
            val h = host.lowercase().removePrefix("[").removeSuffix("]")
            if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
            val parts = h.split('.')
            return parts.size == 4 && parts[0] == "127" && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }

        sealed class UrlCheck {
            data class Ok(val url: HttpUrl) : UrlCheck()
            data class Rejected(val reason: String) : UrlCheck()
        }

        fun validateBaseUrl(raw: String?): UrlCheck {
            if (raw.isNullOrBlank()) return UrlCheck.Rejected("server URL not set")
            val url = raw.trim().toHttpUrlOrNull() ?: return UrlCheck.Rejected("server URL invalid")
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return UrlCheck.Rejected("server URL must not contain credentials")
            if (url.query != null || url.fragment != null) return UrlCheck.Rejected("server URL must not contain query or fragment")
            return when {
                url.scheme == "https" -> UrlCheck.Ok(url.withoutTrailingSlash())
                url.scheme == "http" && isLoopbackHost(url.host) -> UrlCheck.Ok(url.withoutTrailingSlash())
                else -> UrlCheck.Rejected("https required (http only for loopback)")
            }
        }

        private fun HttpUrl.withoutTrailingSlash(): HttpUrl {
            val segs = pathSegments.filter { it.isNotEmpty() }
            val b = newBuilder().encodedPath("/")
            segs.forEach { b.addPathSegment(it) }
            return b.build()
        }
    }
}
