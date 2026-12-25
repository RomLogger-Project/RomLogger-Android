package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.WireDefinitionCheckRequest
import io.github.zawa356.romlogger.core.sync.WireDefinitionOffer
import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ServerDefinitionState {
    /** No finished check yet (since the start of the process or a new registration). */
    UNCHECKED,
    NOT_PAIRED,
    CHECKING,
    DOWNLOADING,
    /** Paired, but the owner has registered no definition on the Server. */
    NOT_REGISTERED,
    UP_TO_DATE,
    /** The owner picked another definition on the device after this Server version was taken. */
    LOCAL_CHOICE_KEPT,
    /** The registered definition is not usable here ([ServerDefinitionStatus.detail]). */
    REFUSED,
    /** This Server has no definition delivery. */
    UNSUPPORTED_BY_SERVER,
    /** Token or registration refused: needs a new pairing. */
    NOT_AUTHORIZED,
    /** Connection failure or broken transfer; repeated with a growing delay. */
    RETRYING,
}

data class ServerDefinitionStatus(val state: ServerDefinitionState = ServerDefinitionState.UNCHECKED, val detail: String? = null)

/** What the sync needs from the app; implemented by the vehicle feature. */
interface ServerDefinitionHost {
    /** No run is starting, recording or stopping: only then a definition is fetched or replaced. */
    fun idle(): Boolean
    /** sha256 of the definition in use; null = none usable. */
    fun activeFingerprint(): String?
    /**
     * Validates, stores and activates; null = a run has started meanwhile or [wanted], asked once the
     * vehicle can no longer be changed, is false: nothing was changed.
     */
    fun import(fileLabel: String, bytes: ByteArray, wanted: () -> Boolean): ImportResult?
}

/**
 * Takes the logger definition the owner registered on the Server (contract:
 * logger_definition_delivery_v1). The definition in use is replaced only by a complete, checksum-equal
 * and valid one; every failure keeps it.
 *
 * Each Server version is applied automatically once per registration, so a definition the owner picks
 * on the device afterwards stays until the Server has another version (or the owner asks, `force`).
 *
 * [runOnce] blocks on network I/O; calls are serialized (sync cycle and the button in the settings).
 */
class ServerDefinitionSync(
    private val db: SqlDriver,
    private val scope: () -> ConnectionScope?,
    private val apiFactory: AgentApiFactory,
    private val host: ServerDefinitionHost,
    /** A refused version is tried again after an app update: a later parser may accept it. */
    private val appVersion: String,
    private val clock: Clock,
) {
    private val _status = MutableStateFlow(ServerDefinitionStatus())
    val status: StateFlow<ServerDefinitionStatus> = _status.asStateFlow()

    /** The Server's version as of the last finished check. */
    @Volatile private var serverSha: String? = null
    private var attemptScope: ConnectionScope? = null
    private var failures = 0
    /** Next automatic check; null = not before a restart, another connection or the button. */
    private var nextAtMs: Long? = 0
    /** Longest wait ever set, so that a clock corrected backwards cannot stop the checks. */
    private var waitMs = 0L

    private class Handled(val sha256: String, val refusedBy: String?, val refusal: String?)

    init {
        db.execute(
            """CREATE TABLE IF NOT EXISTS server_definitions(
                registration_key TEXT PRIMARY KEY,
                sha256 TEXT NOT NULL,
                refused_by TEXT,
                refusal TEXT)""")
    }

    /** True when a failed attempt is waiting to be repeated. */
    @Synchronized
    fun runOnce(force: Boolean = false): Boolean {
        val sc = scope()?.takeIf { it.isTokenBound }
        if (sc != attemptScope) {
            attemptScope = sc
            failures = 0; nextAtMs = 0; waitMs = 0
            set(ServerDefinitionState.UNCHECKED)
        }
        if (sc == null) { set(ServerDefinitionState.NOT_PAIRED); return false }
        if (!host.idle()) return false
        if (!force) {
            val at = nextAtMs ?: return false
            val left = at - clock.nowMs()
            if (left in 1..waitMs) return failures > 0
        }
        val before = _status.value
        set(ServerDefinitionState.CHECKING)
        val finished = runCatching { check(sc, force) }.getOrElse { retryLater(null); true }
        if (!finished) _status.value = before // a run has started: checked again after it
        return failures > 0
    }

    /**
     * The definition in use was changed on the device: corrects the shown state without waiting for the
     * next check. Not serialized with [runOnce], which may be waiting for the network.
     */
    fun localDefinitionChanged() {
        val active = host.activeFingerprint()
        _status.update {
            when {
                it.state != ServerDefinitionState.UP_TO_DATE && it.state != ServerDefinitionState.LOCAL_CHOICE_KEPT -> it
                active == null -> ServerDefinitionStatus()
                active == serverSha -> ServerDefinitionStatus(ServerDefinitionState.UP_TO_DATE)
                else -> ServerDefinitionStatus(ServerDefinitionState.LOCAL_CHOICE_KEPT)
            }
        }
    }

    /** Another vehicle: what was known belongs to the registration of the previous one. */
    fun registrationChanged() {
        serverSha = null
        set(ServerDefinitionState.UNCHECKED)
    }

    /** False = interrupted by a run. */
    private fun check(sc: ConnectionScope, force: Boolean): Boolean {
        val api = apiFactory.create(sc)
        val offer = when (val r = api.checkDefinition(WireDefinitionCheckRequest(deviceId = sc.deviceId, vehicleId = sc.vehicleId))) {
            is ApiResult.Ok -> when {
                r.body.status == "none" -> { done(ServerDefinitionState.NOT_REGISTERED); return true }
                r.body.status == "available" && r.body.definition?.let(::plausible) == true -> r.body.definition
                else -> { retryLater(null); return true }
            }
            is ApiResult.HttpError -> {
                if (r.httpStatus == 404) stop(ServerDefinitionState.UNSUPPORTED_BY_SERVER) else failed(r)
                return true
            }
            is ApiResult.NetworkError -> { retryLater(null); return true }
            is ApiResult.NotConfigured -> { stop(ServerDefinitionState.UNSUPPORTED_BY_SERVER); return true }
        }
        serverSha = offer.sha256
        val key = sc.registrationKey
        val active = host.activeFingerprint()
        if (active == offer.sha256) {
            recordHandled(key, offer.sha256)
            done(ServerDefinitionState.UP_TO_DATE)
            return true
        }
        val last = handled(key)?.takeIf { it.sha256 == offer.sha256 && !force }
        if (last != null && last.refusedBy == appVersion) { done(ServerDefinitionState.REFUSED, last.refusal); return true }
        if (last != null && last.refusedBy == null && active != null) { done(ServerDefinitionState.LOCAL_CHOICE_KEPT); return true }

        set(ServerDefinitionState.DOWNLOADING)
        val bytes = when (val r = api.downloadDefinition(offer.sha256, offer.sizeBytes) { !host.idle() }) {
            is ApiResult.Ok -> r.body
            // 404 here = replaced since the check: the next check names the new version.
            is ApiResult.HttpError -> { if (r.httpStatus == 404) retryLater(null) else failed(r); return true }
            is ApiResult.NetworkError -> { if (!host.idle()) return false; retryLater(null); return true }
            is ApiResult.NotConfigured -> { retryLater(null); return true }
        }
        if (bytes.size.toLong() != offer.sizeBytes || LoggerDefinitionParser.sha256Hex(bytes) != offer.sha256) {
            retryLater(null)
            return true
        }
        // Paired elsewhere meanwhile: this definition belongs to the old registration.
        if (scope() != sc) return false
        if (host.activeFingerprint() != active) { // picked on the device during the download: that choice is newer
            recordHandled(key, offer.sha256)
            done(ServerDefinitionState.LOCAL_CHOICE_KEPT)
            return true
        }
        when (val r = host.import(offer.fileLabel, bytes) { scope() == sc }) {
            null -> return false
            is ImportResult.Imported -> { recordHandled(key, offer.sha256); done(ServerDefinitionState.UP_TO_DATE) }
            is ImportResult.Rejected -> if (r.storageFailed) retryLater(null, r.reason) else { recordHandled(key, offer.sha256, r.reason); done(ServerDefinitionState.REFUSED, r.reason) }
        }
        return true
    }

    private fun plausible(o: WireDefinitionOffer) =
        SHA_RE.matches(o.sha256) && o.sizeBytes in 1..DefinitionCatalogStore.MAX_DEFINITION_BYTES

    private fun failed(r: ApiResult.HttpError) = when (r.httpStatus) {
        401, 403 -> stop(ServerDefinitionState.NOT_AUTHORIZED)
        400, 422, 426 -> stop(ServerDefinitionState.UNSUPPORTED_BY_SERVER)
        else -> retryLater(r.retryAfterSec)
    }

    private fun handled(key: String): Handled? =
        db.query("SELECT * FROM server_definitions WHERE registration_key=?", listOf(key)) {
            Handled(it.string("sha256"), it.stringOrNull("refused_by"), it.stringOrNull("refusal"))
        }.firstOrNull()

    private fun recordHandled(key: String, sha256: String, refusal: String? = null) =
        db.execute("INSERT OR REPLACE INTO server_definitions VALUES (?,?,?,?)",
            listOf(key, sha256, refusal?.let { appVersion }, refusal))

    private fun set(state: ServerDefinitionState, detail: String? = null) { _status.value = ServerDefinitionStatus(state, detail) }

    private fun done(state: ServerDefinitionState, detail: String? = null) {
        failures = 0
        next(if (host.activeFingerprint() == null) MISSING_INTERVAL_MS else INTERVAL_MS)
        set(state, detail)
    }

    private fun stop(state: ServerDefinitionState) {
        failures = 0
        nextAtMs = null
        set(state)
    }

    private fun retryLater(retryAfterSec: Long?, detail: String? = null) {
        failures++
        next(retryAfterSec?.let { it.coerceAtMost(MAX_BACKOFF_MS / 1000) * 1000 }
            ?: (FIRST_BACKOFF_MS shl (failures - 1).coerceAtMost(8)).coerceAtMost(MAX_BACKOFF_MS))
        set(ServerDefinitionState.RETRYING, detail)
    }

    private fun next(delayMs: Long) {
        waitMs = delayMs
        nextAtMs = clock.nowMs() + delayMs
    }

    companion object {
        /** Automatic checks: while a definition is in use, and while the device has none. */
        const val INTERVAL_MS = 15 * 60_000L
        const val MISSING_INTERVAL_MS = 60_000L
        const val FIRST_BACKOFF_MS = 15_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
        private val SHA_RE = Regex("^[0-9a-f]{64}$")
    }
}
