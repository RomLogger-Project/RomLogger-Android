package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.util.isUuid
import java.net.URI

/**
 * One indivisible connection target: server URL, the token bound to that server, and the
 * device/vehicle assignment. A sync cycle pins one scope; every request of the cycle uses
 * it, and results are only applied while the live scope is still identical.
 */
class ConnectionScope(
    val baseUrl: String,
    val token: String,
    val deviceId: String,
    val vehicleId: String,
    /** Origin the token was provisioned for; null only on the legacy unbound path. */
    val tokenOrigin: String? = null,
) {
    val origin: String = ConnectionScopes.originOf(baseUrl) ?: baseUrl

    /** True when the token was provisioned for exactly this scope's server origin. */
    val isTokenBound: Boolean get() = tokenOrigin != null && tokenOrigin == ConnectionScopes.originOf(baseUrl)

    /** Profile registration key: server origin + assignment (token rotation keeps it). */
    val registrationKey: String get() = "$origin|$deviceId|$vehicleId"

    override fun equals(other: Any?): Boolean = other is ConnectionScope && baseUrl == other.baseUrl &&
        token == other.token && deviceId == other.deviceId && vehicleId == other.vehicleId &&
        tokenOrigin == other.tokenOrigin

    override fun hashCode(): Int = listOf(baseUrl, token, deviceId, vehicleId, tokenOrigin).hashCode()

    /** Never prints the token. */
    override fun toString(): String = "ConnectionScope($origin, device=$deviceId, vehicle=$vehicleId)"
}

/** Builds an [AgentApi] that talks only to [ConnectionScope.baseUrl] with [ConnectionScope.token]. */
fun interface AgentApiFactory {
    fun create(scope: ConnectionScope): AgentApi
}

object ConnectionScopes {
    /** Normalized scheme://host[:port] (lowercase, default ports dropped), or null if unparseable. */
    fun originOf(url: String?): String? {
        val u = url?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        return try {
            val uri = URI(u)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val port = uri.port.takeUnless { it == -1 || (scheme == "https" && it == 443) || (scheme == "http" && it == 80) }
            if (port == null) "$scheme://$host" else "$scheme://$host:$port"
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Current live scope, or null when not fully configured. With [requireTokenBinding] the
     * token is only used if it was entered for the configured server origin, so changing the
     * URL can never forward the old server's token to the new host.
     */
    fun current(settings: AppSettings, tokens: TokenStore, requireTokenBinding: Boolean = true): ConnectionScope? {
        val url = settings.serverBaseUrl?.trim()
        val device = settings.deviceId
        val vehicle = settings.vehicleId
        if (url.isNullOrEmpty() || !isUuid(device) || !isUuid(vehicle)) return null
        // One consistent (token, origin) pair; see TokenStore.getBoundToken.
        val bound = tokens.getBoundToken() ?: return null
        if (bound.token.isEmpty()) return null
        val scope = ConnectionScope(url, bound.token, device!!, vehicle!!, bound.origin)
        if (requireTokenBinding && !scope.isTokenBound) return null
        return scope
    }
}

/**
 * [AgentApi] for callers outside the SyncEngine (status, remote commands): each call takes
 * the live scope atomically, refuses requests whose body names another device/vehicle than
 * the scope, and never combines one server's URL with another server's token.
 */
class LiveScopedAgentApi(
    private val scope: () -> ConnectionScope?,
    private val factory: AgentApiFactory,
    private val requireTokenBinding: Boolean = true,
) : AgentApi {
    private inline fun <T> call(deviceId: String, vehicleId: String, block: (AgentApi) -> ApiResult<T>): ApiResult<T> {
        val s = scope() ?: return ApiResult.NotConfigured("not_configured")
        // Last line of defence: never send a token to an origin it was not provisioned for.
        if (requireTokenBinding && !s.isTokenBound) return ApiResult.NotConfigured("token_unbound")
        if (s.deviceId != deviceId || s.vehicleId != vehicleId) return ApiResult.NotConfigured("scope_changed")
        return block(factory.create(s))
    }

    override fun putProfileRevision(req: WireProfileRevisionRequest) = call(req.deviceId, req.vehicleId) { it.putProfileRevision(req) }
    override fun postBatch(req: WireBatchRequest) = call(req.deviceId, req.vehicleId) { it.postBatch(req) }
    override fun postStatus(req: WireStatusRequest) = call(req.deviceId, req.vehicleId) { it.postStatus(req) }
    override fun claim(req: WireClaimRequest) = call(req.deviceId, req.vehicleId) { it.claim(req) }
    override fun report(req: WireReportRequest) = call(req.deviceId, req.vehicleId) { it.report(req) }
    override fun reconcile(req: WireReconcileRequest) = call(req.deviceId, req.vehicleId) { it.reconcile(req) }
    override fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest) =
        call(req.deviceId, req.vehicleId) { it.putCapabilitySnapshot(snapshotId, req) }
    override fun claimDisplay(req: WireDisplayClaimRequest) = call(req.deviceId, req.vehicleId) { it.claimDisplay(req) }
    override fun reportDisplay(req: WireDisplayReportRequest) = call(req.deviceId, req.vehicleId) { it.reportDisplay(req) }
    override fun checkLearningRanges(req: WireLearningRangesCheckRequest) = call(req.deviceId, req.vehicleId) { it.checkLearningRanges(req) }
    override fun putLearningReading(readingId: String, req: WireLearningReading) = call(req.deviceId, req.vehicleId) { it.putLearningReading(readingId, req) }
    override fun claimRecording(req: WireRecordingClaimRequest) = call(req.deviceId, req.vehicleId) { it.claimRecording(req) }
    override fun reportRecording(req: WireRecordingReportRequest) = call(req.deviceId, req.vehicleId) { it.reportRecording(req) }
}
