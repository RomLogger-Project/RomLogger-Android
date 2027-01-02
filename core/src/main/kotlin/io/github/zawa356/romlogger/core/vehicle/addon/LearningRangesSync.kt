package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.WireLearningRangesCheckRequest
import io.github.zawa356.romlogger.core.util.Clock

enum class LearningRangesState { UNCHECKED, NOT_PAIRED, NOT_REGISTERED, AVAILABLE,
    /** Registered, but not usable with this version of the app. */
    REFUSED, UNSUPPORTED_BY_SERVER, NOT_AUTHORIZED, RETRYING }

/** What the sync needs from the app. */
interface LearningRangesHost {
    /** The vehicle in use is read in a way an add-on works with. */
    fun wanted(): Boolean
    fun current(): LearningRanges?
    /** Stores (null = deletes) them for the vehicle of [scope]; false when it failed or another vehicle is in use by now. */
    fun replace(scope: ConnectionScope, ranges: LearningRanges?): Boolean
    fun onState(state: LearningRangesState)
}

/**
 * Takes the ranges the owner registered on the Server. Unlike the definition also while recording: the answer
 * is small, and with automatic recording there is hardly any other time. A reading takes the ranges once at
 * its start, so new ones count from the next reading.
 *
 * [runOnce] blocks on network I/O.
 */
class LearningRangesSync(
    private val scope: () -> ConnectionScope?,
    private val apiFactory: AgentApiFactory,
    private val host: LearningRangesHost,
    private val clock: Clock,
) {
    private var attemptScope: ConnectionScope? = null
    private var failures = 0
    /** Null = not before a restart or another connection. */
    private var nextAtMs: Long? = 0
    private var waitMs = 0L

    /** True when a failed attempt is waiting to be repeated. */
    @Synchronized
    fun runOnce(): Boolean {
        if (!host.wanted()) return false
        val sc = scope()?.takeIf { it.isTokenBound }
        if (sc != attemptScope) { attemptScope = sc; failures = 0; nextAtMs = 0; waitMs = 0 }
        if (sc == null) { host.onState(LearningRangesState.NOT_PAIRED); return false }
        val left = (nextAtMs ?: return false) - clock.nowMs()
        if (left in 1..waitMs) return failures > 0
        try { check(sc) } catch (_: Exception) { retryLater(null) }
        return failures > 0
    }

    private fun check(sc: ConnectionScope) {
        when (val r = apiFactory.create(sc).checkLearningRanges(WireLearningRangesCheckRequest(deviceId = sc.deviceId, vehicleId = sc.vehicleId))) {
            is ApiResult.Ok -> {
                val offered = r.body.ranges?.let { it.copy(romId = it.romId.uppercase()) }
                when {
                    r.body.status == "none" -> take(sc, null)
                    r.body.status != "available" || offered == null -> retryLater(null)
                    // For a newer app: this one has no such function.
                    VehicleAddons.find(offered.addonId) == null -> take(sc, null)
                    // Not usable here: what the device has stays.
                    !offered.valid || offered.revision == null -> done(LearningRangesState.REFUSED)
                    else -> take(sc, offered)
                }
            }
            is ApiResult.HttpError -> when (r.httpStatus) {
                404, 400, 422, 426 -> stop(LearningRangesState.UNSUPPORTED_BY_SERVER)
                401, 403 -> stop(LearningRangesState.NOT_AUTHORIZED)
                else -> retryLater(r.retryAfterSec)
            }
            is ApiResult.NetworkError -> retryLater(null)
            is ApiResult.NotConfigured -> stop(LearningRangesState.UNSUPPORTED_BY_SERVER)
        }
    }

    private fun take(sc: ConnectionScope, ranges: LearningRanges?) {
        if (host.current() == ranges || host.replace(sc, ranges)) {
            done(if (ranges == null) LearningRangesState.NOT_REGISTERED else LearningRangesState.AVAILABLE)
        } else retryLater(null)
    }

    private fun done(state: LearningRangesState) {
        failures = 0
        next(if (host.current() == null) MISSING_INTERVAL_MS else INTERVAL_MS)
        host.onState(state)
    }

    private fun stop(state: LearningRangesState) { failures = 0; nextAtMs = null; host.onState(state) }

    private fun retryLater(retryAfterSec: Long?) {
        failures++
        next(retryAfterSec?.let { it.coerceIn(1, MAX_BACKOFF_MS / 1000) * 1000 } ?: (FIRST_BACKOFF_MS shl (failures - 1).coerceAtMost(8)).coerceAtMost(MAX_BACKOFF_MS))
        host.onState(LearningRangesState.RETRYING)
    }

    private fun next(delayMs: Long) { waitMs = delayMs; nextAtMs = clock.nowMs() + delayMs }

    companion object {
        const val INTERVAL_MS = 15 * 60_000L
        const val MISSING_INTERVAL_MS = 60_000L
        const val FIRST_BACKOFF_MS = 15_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
    }
}
