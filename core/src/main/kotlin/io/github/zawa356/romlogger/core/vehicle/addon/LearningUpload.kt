package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.WireLearningMissing
import io.github.zawa356.romlogger.core.sync.WireLearningReading
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.rfc3339

/**
 * Sends the readings of ONE vehicle, oldest first and each under the registration it was made with
 * (learning_values_v1 §5). A reading stays in the history in every case; only its mark changes.
 *
 * [runOnce] blocks on network I/O.
 */
class LearningUpload(
    private val history: LearningHistory,
    private val scope: () -> ConnectionScope?,
    private val apiFactory: AgentApiFactory,
    private val clock: Clock,
    private val onChanged: () -> Unit = {},
) {
    private var attemptScope: ConnectionScope? = null
    private var failures = 0
    /** Null = not before a restart or another connection. */
    private var nextAtMs: Long? = 0
    private var waitMs = 0L

    /** At most [PER_RUN] readings. True when there is more to do later. */
    @Synchronized
    fun runOnce(): Boolean {
        val sc = scope()?.takeIf { it.isTokenBound }
        if (sc != attemptScope) { attemptScope = sc; failures = 0; nextAtMs = 0; waitMs = 0 }
        if (sc == null) return false
        val waiting = history.all().filter { it.pending && it.registration == sc.registrationKey }
        if (waiting.isEmpty()) return false
        val left = (nextAtMs ?: return false) - clock.nowMs()
        if (left in 1..waitMs) return true
        val api = apiFactory.create(sc)
        for (r in waiting.take(PER_RUN)) {
            val body = body(r, sc)
            val result = if (body == null) LearningSent.REFUSED else when (val a = api.putLearningReading(r.id, body)) {
                is ApiResult.Ok -> LearningSent.SENT
                is ApiResult.HttpError -> when {
                    // A Server without the function, or older than this app: it may take the reading later.
                    a.httpStatus == 404 || a.httpStatus == 422 && a.error?.error?.code == "UNKNOWN_ADDON" -> return stop()
                    a.httpStatus == 401 || a.httpStatus == 403 && a.error?.error?.code != "DEVICE_SCOPE" -> return stop()
                    a.httpStatus in REFUSALS -> LearningSent.REFUSED
                    else -> return retryLater(a.retryAfterSec)
                }
                is ApiResult.NetworkError -> return retryLater(null)
                is ApiResult.NotConfigured -> return stop()
            }
            // Not stored: sent again later, which the Server answers as a duplicate.
            if (!history.mark(r.id, result)) return retryLater(null)
            failures = 0
            onChanged()
        }
        return waiting.size > PER_RUN
    }

    private fun stop(): Boolean { failures = 0; nextAtMs = null; return false }

    private fun retryLater(retryAfterSec: Long?): Boolean {
        failures++
        waitMs = retryAfterSec?.let { it.coerceIn(1, MAX_BACKOFF_MS / 1000) * 1000 } ?: (FIRST_BACKOFF_MS shl (failures - 1).coerceAtMost(8)).coerceAtMost(MAX_BACKOFF_MS)
        nextAtMs = clock.nowMs() + waitMs
        return true
    }

    companion object {
        const val PER_RUN = 5
        const val FIRST_BACKOFF_MS = 15_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
        private val REFUSALS = setOf(400, 403, 409, 413, 422, 426)
        private const val MAX_INFO = 16
        private val CONTROL = Regex("[\\u0000-\\u001f\\u007f-\\u009f]")

        private fun text(s: String, max: Int) = s.replace(CONTROL, " ").take(max)

        /** Null when the Server would refuse it for good. The identity of the ECU is not in a reading, so it is not sent either. */
        internal fun body(r: LearningReading, sc: ConnectionScope): WireLearningReading? {
            val v = r.values
            val info = v.info.filter { it.id.length in 1..120 }.distinctBy { it.id }.take(MAX_INFO)
                .map { LearningInfo(text(it.id, 120), text(it.name, 256).ifEmpty { it.id }, text(it.unit, 64), it.value?.takeIf(Double::isFinite)) }
            val usesRanges = v.knock != null || v.airFuel?.airflow != null
            val valid = !v.empty && r.atMs >= 0 && (r.runId != null) == (r.trigger == LearningTrigger.RUN_START) &&
                (v.airFuel == null) == (v.airFuelMissing != null) && (v.knock == null) == (v.knockMissing != null) &&
                (!usesRanges || v.rangesRevision != null)
            if (!valid) return null
            return WireLearningReading(deviceId = sc.deviceId, vehicleId = sc.vehicleId, addonId = r.addonId, capturedAt = rfc3339(r.atMs),
                sourceKind = if (r.synthetic) "synthetic" else "ecu", trigger = r.trigger, runId = r.runId, rangesRevision = v.rangesRevision,
                info = info, airFuel = v.airFuel, knock = v.knock, missing = WireLearningMissing(v.airFuelMissing, v.knockMissing))
        }
    }
}
