package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import kotlin.random.Random

/** Which unsent records a [SyncEngine] sends. */
enum class SendOrder {
    /** Newest and oldest in turn: the only sender of its records. */
    BOTH_ENDS,
    /** Always the newest: keeps the Server current while [BACKLOG] runs beside it. */
    NEWEST,
    /** Only what has waited for a while, oldest first. Runs beside [NEWEST], which may take the last of them too: the Server ignores repeats. */
    BACKLOG,
}

data class SyncConfig(
    /** wire v1 §7 initial value; the server accepts at most 128. */
    val maxRecords: Int = 128,
    /** Serialized request body budget (server hard limit is 512 KiB). */
    val maxBytes: Int = 256 * 1024,
    val initialBackoffMs: Long = 2_000,
    val maxBackoffMs: Long = 5 * 60_000,
    /** Fraction of the delay that is randomized downwards (0 = no jitter). */
    val jitterRatio: Double = 0.2,
    /** Upper bound for a server Retry-After. */
    val maxRetryAfterMs: Long = 60 * 60_000,
    /** Consecutive UNKNOWN_PROFILE_REVISION answers tolerated without backoff. */
    val unknownProfileRetries: Int = 3,
    /** Once the newest records fit a batch, they are taken first again after this time; until then the oldest are. */
    val newestIntervalMs: Long = SyncPacing.INTERVAL_MS,
    /** [SendOrder.BACKLOG] leaves younger records to [SendOrder.NEWEST]. */
    val backlogAgeMs: Long = 30_000,
    /** Largest backlog batch for a Server that limits only the size; it grows to this while answers are quick. */
    val maxBacklogRecords: Int = 1_000,
    val maxBacklogBytes: Int = 512 * 1024,
)

/**
 * wire v1 sender (§3, §4, §7). One [runOnce] = register pending profile revisions, then
 * send at most one batch. Never deletes data: records are only ACKed (after a strictly
 * verified `committed` response) or quarantined (server proved them invalid).
 *
 * Not thread-safe; the caller (WorkManager worker / service loop) runs cycles serially.
 * The device token is only ever hashed into an in-memory fingerprint; it is never logged
 * or stored in [status].
 */
class SyncEngine(
    private val spool: Spool,
    private val apiFactory: AgentApiFactory,
    /** Live connection scope (URL + bound token + assignment); pinned once per cycle. */
    private val scope: () -> ConnectionScope?,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val config: SyncConfig = SyncConfig(),
    private val random: Random = Random.Default,
    /** Refuse scopes whose token was not provisioned for the scope's origin (app wiring). */
    private val requireTokenBinding: Boolean = true,
    /** S3-D(1) device-local GNSS upload switch; default always ON. */
    private val gnssGate: GnssUploadGate = GnssUploadGate(true, spool),
    /** S13: profiles to register without waiting for observations (named by unsent results); input = registration key. */
    private val requiredProfiles: (String) -> List<String> = { emptyList() },
    private val order: SendOrder = SendOrder.BOTH_ENDS,
) : SyncRunner {

    /** Test/compat constructor: a fixed [api] and an unbound token. App wiring uses the primary one. */
    constructor(
        spool: Spool,
        api: AgentApi,
        settings: () -> AppSettings,
        tokenStore: TokenStore,
        clock: Clock,
        ids: IdGenerator,
        config: SyncConfig = SyncConfig(),
        random: Random = Random.Default,
        gnssGate: GnssUploadGate = GnssUploadGate(true, spool),
    ) : this(spool, AgentApiFactory { api },
        { ConnectionScopes.current(settings(), tokenStore, requireTokenBinding = false) },
        clock, ids, config, random, requireTokenBinding = false, gnssGate = gnssGate)

    private var cachedApiScope: ConnectionScope? = null
    private var cachedApi: AgentApi? = null

    private val _status = MutableStateFlow(SyncStatus(SyncPhase.NOT_CONFIGURED))
    override val status: StateFlow<SyncStatus> = _status

    private var preferNewest = true
    /** When the newest records were last found to be fewer than a batch: the recording is keeping up. */
    private var newestCaughtUpAtMs: Long? = null
    /** The run of the last batch taken from the oldest end, if that was full: it probably has more. */
    private var olderRunWaiting: String? = null
    private var batchLimit = config.maxRecords.coerceIn(1, 128)
    /** Records per backlog batch. Above 128 only for a Server that allows it: one vehicle's batches are stored one at a time, so a slow one holds up the new records. */
    private var backlogRecords = MAX_RECORDS
    private var consecutiveFailures = 0
    private var nextAttemptAtMs: Long? = null
    /** The current delay follows a failed connection, not an answer of the Server. */
    private var waitsForConnection = false
    private var lastAckAtMs: Long? = null
    private var ackedBatch = false

    /** Fingerprint (token+settings) under which auth failed / server was incompatible. */
    private var blockedFingerprint: String? = null
    private var blockedPhase: SyncPhase? = null
    private var blockedReason: String? = null
    private var lastFingerprint: String? = null

    /** Profiles the server refused (409/422): never retried in this process. */
    private val refusedProfiles = mutableSetOf<String>()
    /** Profiles to (re-)register although the spool says registered (server forgot them). */
    private val forceRegister = linkedSetOf<String>()
    private var unknownProfileStreak = 0

    /** Bisect work after an unattributable 422: groups sent before new candidates. */
    private val bisectQueue = ArrayDeque<List<StoredRecord>>()

    private class Ctx(val scope: ConnectionScope, val api: AgentApi, val fingerprint: String) {
        val deviceId: String get() = scope.deviceId
        val vehicleId: String get() = scope.vehicleId
        val registrationKey: String get() = scope.registrationKey
    }

    /** True while the live scope is still the one this cycle pinned. */
    private fun current(ctx: Ctx): Boolean = scope() == ctx.scope

    /** Settings/credentials changed mid-cycle: apply nothing, restart with the new scope. */
    private fun scopeChanged(): Step.Stop {
        bisectQueue.clear()
        publish(SyncPhase.IDLE, "connection settings changed; restarting with the new target")
        return Step.Stop(SyncCycleResult.PROGRESS)
    }

    @Volatile override var lastBatchFull = false
        private set

    override fun runOnce(): SyncCycleResult {
        lastBatchFull = false
        val now = clock.nowMs()
        val ctx = context() ?: run {
            publish(SyncPhase.NOT_CONFIGURED, "server URL, token, device or vehicle not configured")
            return SyncCycleResult.BLOCKED
        }
        if (ctx.fingerprint != lastFingerprint) {
            // Credentials or target changed: drop every in-memory decision tied to the old one.
            lastFingerprint = ctx.fingerprint
            bisectQueue.clear()
            refusedProfiles.clear()
            forceRegister.clear()
            consecutiveFailures = 0
            nextAttemptAtMs = null
        }
        blockedPhase?.let { phase ->
            if (blockedFingerprint == ctx.fingerprint) {
                publish(phase, blockedReason)
                return SyncCycleResult.BLOCKED
            }
            blockedPhase = null; blockedFingerprint = null; blockedReason = null
        }
        nextAttemptAtMs?.let {
            if (now < it) {
                val phase = if (_status.value.phase == SyncPhase.ERROR) SyncPhase.ERROR else SyncPhase.BACKOFF
                publish(phase, _status.value.lastError)
                return SyncCycleResult.BACKING_OFF
            }
        }

        publish(SyncPhase.SENDING, _status.value.lastError)
        var progress = false

        when (val r = registerProfiles(ctx)) {
            is Step.Stop -> return r.result
            is Step.Continue -> progress = progress || r.progress
        }

        return when (val r = sendOneBatch(ctx)) {
            is Step.Stop -> if (progress && r.result == SyncCycleResult.NOTHING_TO_DO) SyncCycleResult.PROGRESS else r.result
            is Step.Continue -> {
                progress = progress || r.progress
                consecutiveFailures = 0
                nextAttemptAtMs = null
                if (refusedProfiles.isNotEmpty()) {
                    publish(SyncPhase.ERROR, "profile revision refused by server (${refusedProfiles.size}); its data is kept locally")
                } else {
                    // Keep the diagnostic of a split/re-register step that made no progress yet.
                    publish(SyncPhase.IDLE, if (r.keepError) _status.value.lastError else null)
                }
                if (progress) SyncCycleResult.PROGRESS else SyncCycleResult.NOTHING_TO_DO
            }
        }
    }

    private sealed class Step {
        /** [keepError]: a split/re-register step; more work is pending but the diagnostic stays. */
        data class Continue(val progress: Boolean, val keepError: Boolean = false) : Step()
        data class Stop(val result: SyncCycleResult) : Step()
    }

    // ---------------------------------------------------------------- profiles

    private fun registerProfiles(ctx: Ctx): Step {
        val revisions = buildList {
            addAll(spool.unregisteredProfileRevisionsWithPending(ctx.deviceId, ctx.vehicleId, ctx.registrationKey))
            forceRegister.forEach { id -> spool.profileRevision(id)?.let { add(it) } }
            requiredProfiles(ctx.registrationKey).filterNot { spool.isProfileRegistered(it, ctx.registrationKey) }
                .forEach { id -> spool.profileRevision(id)?.let { add(it) } }
        }.distinctBy { it.profileRevisionId }.filter { it.profileRevisionId !in refusedProfiles }

        var progress = false
        for (rev in revisions) {
            val req = WireMapper.toProfileRequest(rev, ctx.deviceId, ctx.vehicleId)
            if (req == null) {
                // No ECU parameter: nothing the server could accept; its records are local-only.
                forceRegister.remove(rev.profileRevisionId)
                continue
            }
            if (!current(ctx)) return scopeChanged()
            when (val res = ctx.api.putProfileRevision(req)) {
                is ApiResult.Ok -> {
                    if (!current(ctx)) return scopeChanged()
                    val okStatus = res.body.status == "registered" || res.body.status == "already_registered"
                    if ((res.httpStatus == 200 || res.httpStatus == 201) && okStatus &&
                        res.body.profileRevisionId == rev.profileRevisionId
                    ) {
                        spool.markProfileRegistered(rev.profileRevisionId, ctx.registrationKey, clock.nowMs())
                        forceRegister.remove(rev.profileRevisionId)
                        progress = true
                    } else {
                        return Step.Stop(fail("unexpected profile registration response (HTTP ${res.httpStatus})", null))
                    }
                }
                is ApiResult.HttpError -> when (res.httpStatus) {
                    409, 422 -> {
                        refusedProfiles += rev.profileRevisionId
                        forceRegister.remove(rev.profileRevisionId)
                        _status.value = _status.value.copy(lastError = "profile ${res.httpStatus} ${code(res)}")
                    }
                    else -> return Step.Stop(handleGenericHttp(ctx, res, "profile registration"))
                }
                is ApiResult.NetworkError -> return Step.Stop(fail("profile registration: ${res.message}", null, connection = true))
                is ApiResult.NotConfigured -> {
                    publish(SyncPhase.NOT_CONFIGURED, res.reason)
                    return Step.Stop(SyncCycleResult.BLOCKED)
                }
            }
        }
        return Step.Continue(progress)
    }

    // ---------------------------------------------------------------- batches

    private fun sendOneBatch(ctx: Ctx): Step {
        val fromBisect = bisectQueue.isNotEmpty()
        val newest = !fromBisect && when (order) {
            SendOrder.NEWEST -> true
            SendOrder.BACKLOG -> false
            // A handful of new records every other time would halve what is sent of a backlog.
            SendOrder.BOTH_ENDS -> preferNewest && newestCaughtUpAtMs?.let { clock.nowMs() - it in 0 until config.newestIntervalMs } != true
        }
        val large = order == SendOrder.BACKLOG && batchLimit == MAX_RECORDS && ctx.api.announcedBatchBytes != null
        val limit = if (large) backlogRecords else batchLimit
        val candidates: List<StoredRecord> = if (fromBisect) {
            bisectQueue.removeFirst()
        } else {
            preferNewest = !newest
            spool.nextBatchCandidates(limit, newest, ctx.deviceId, ctx.vehicleId, ctx.registrationKey).let { found ->
                if (order != SendOrder.BACKLOG) found else (clock.nowMs() - config.backlogAgeMs).let { until -> found.filter { it.capturedAtMs <= until } }
            }.also {
                val full = it.size >= limit
                if (newest) newestCaughtUpAtMs = if (full) null else clock.nowMs() else olderRunWaiting = if (full) it.first().runId else null
            }
        }
        if (candidates.isEmpty()) return Step.Stop(idle(SyncCycleResult.NOTHING_TO_DO))

        // One run per batch; never send a run assigned elsewhere (bisect groups are rechecked).
        val runId = candidates.first().runId
        val run = spool.run(runId)
        if (run == null || run.deviceId != ctx.deviceId || run.vehicleId != ctx.vehicleId) {
            return Step.Stop(idle(SyncCycleResult.NOTHING_TO_DO))
        }

        val mapped = ArrayList<Pair<StoredRecord, WireRecord>>()
        val invalid = ArrayList<Pair<StoredRecord, String>>()
        val gnssAllowed = gnssGate.allowsGnss()
        var gnssSkipped = false
        for (r in candidates.take(maxOf(limit, if (fromBisect) candidates.size else 0))) {
            if (r.runId != runId) continue
            if (!gnssAllowed && isGnssObservation(r)) { gnssSkipped = true; continue } // upload OFF: stays local (spool withholds it)
            when (val m = WireMapper.toWire(r)) {
                is WireMapper.Mapping.Mapped -> mapped += r to m.record
                is WireMapper.Mapping.NotSendable -> Unit // never leaves the device
                is WireMapper.Mapping.Invalid -> invalid += r to m.reason
            }
        }
        if (invalid.isNotEmpty()) {
            invalid.groupBy({ it.second }, { it.first.recordId }).forEach { (reason, idsForReason) ->
                spool.quarantine(idsForReason, "local: $reason", clock.nowMs())
            }
        }
        if (mapped.isEmpty()) {
            // #31(2): a GNSS-only batch while an OFF is not yet applied must not hold back IMU/ECU.
            if (invalid.isEmpty() && gnssSkipped && gnssGate.applyRequestedOff()) return Step.Continue(true)
            return if (invalid.isNotEmpty()) Step.Continue(true) else Step.Stop(idle(SyncCycleResult.NOTHING_TO_DO))
        }

        val fitted = fitToBudget(ctx, runId, mapped, if (large) minOf(ctx.api.announcedBatchBytes ?: config.maxBytes, config.maxBacklogBytes) else config.maxBytes)
        if (!current(ctx)) return scopeChanged()
        // A GNSS upload OFF waits on this permit, so it never lands between the check and the send.
        ackedBatch = false
        val step = gnssGate.withSendPermit { allowed -> postChecked(ctx, runId, fitted, fromBisect, allowed) }
        lastBatchFull = ackedBatch && !fromBisect && (candidates.size >= limit || newest && olderRunWaiting.let { it != null && it != runId })
        return step
    }

    private fun isGnssObservation(r: StoredRecord) = r.kind == RecordKind.OBSERVATION && r.channel == ChannelKind.GNSS

    /**
     * Re-check the stored state right before sending: a batch built earlier or an in-memory bisect
     * copy must not (re)send records that meanwhile became ACKED/QUARANTINED/LOCAL_ONLY (e.g. GNSS
     * withheld by an OFF, which must not reappear after ON), nor GNSS while upload is OFF.
     *
     * The connection scope and the latest GNSS request are checked again after the DB read and
     * immediately before the POST, because either may change while waiting for the permit or the
     * DB. Boundary: once [AgentApi.postBatch] has started, that request is in flight and is not
     * recalled; a later OFF commit waits for it (the permit) and its ACK is applied as usual.
     */
    private fun postChecked(
        ctx: Ctx,
        runId: String,
        fitted: List<Pair<StoredRecord, WireRecord>>,
        fromBisect: Boolean,
        gnssAllowed: Boolean,
    ): Step {
        val stillPending = spool.pendingSubset(fitted.map { it.first.recordId })
        if (!current(ctx)) return scopeChanged()
        val gnssNow = gnssAllowed && gnssGate.allowsGnss() // an OFF tapped during the DB read wins
        val ready = fitted.filter { (r, _) -> r.recordId in stillPending && (gnssNow || !isGnssObservation(r)) }
        if (ready.isEmpty()) return Step.Continue(true)
        val batchId = ids.newId() // new ID for every send; never reused with another body
        val req = WireBatchRequest(batchId = batchId, deviceId = ctx.deviceId, vehicleId = ctx.vehicleId,
            runId = runId, records = ready.map { it.second })
        val sent = ready.map { it.first }

        val postedAt = clock.nowMs()
        val res = ctx.api.postBatch(req)
        if (ctx.api.announcedBatchBytes == null) backlogRecords = MAX_RECORDS
        else if (order == SendOrder.BACKLOG && !fromBisect) adjustBacklogBatch(res, sent.size, clock.nowMs() - postedAt)
        return when (res) {
            is ApiResult.Ok -> {
                // A commit ACK is applied only if the target did not change meanwhile; otherwise
                // the records stay PENDING and are offered to the new target (at-least-once).
                if (!current(ctx)) return scopeChanged()
                val b = res.body
                val n = req.records.size
                if (res.httpStatus == 200 && b.status == "committed" && b.batchId == batchId &&
                    b.recordCount == n && b.insertedCount >= 0 && b.duplicateCount >= 0 &&
                    b.insertedCount + b.duplicateCount == n
                ) {
                    val at = clock.nowMs()
                    spool.markAcked(sent.map { it.recordId }, at)
                    lastAckAtMs = at
                    ackedBatch = true
                    unknownProfileStreak = 0
                    Step.Continue(true)
                } else {
                    if (fromBisect) bisectQueue.addFirst(sent)
                    Step.Stop(fail("batch response not a valid commit ACK; records kept pending", null))
                }
            }
            is ApiResult.HttpError -> handleBatchError(ctx, res, sent, fromBisect)
            is ApiResult.NetworkError -> {
                if (fromBisect) bisectQueue.addFirst(sent)
                Step.Stop(fail("batch outcome unknown: ${res.message}", null, connection = true))
            }
            is ApiResult.NotConfigured -> {
                publish(SyncPhase.NOT_CONFIGURED, res.reason)
                Step.Stop(SyncCycleResult.BLOCKED)
            }
        }
    }

    private fun adjustBacklogBatch(res: ApiResult<*>, sent: Int, tookMs: Long) {
        backlogRecords = when {
            res !is ApiResult.Ok -> MAX_RECORDS
            tookMs > SLOW_BATCH_MS -> maxOf(MAX_RECORDS, backlogRecords / 2)
            tookMs < QUICK_BATCH_MS && sent >= backlogRecords -> minOf(backlogRecords * 2, config.maxBacklogRecords)
            else -> backlogRecords
        }
    }

    /** Keep a prefix of [mapped] whose serialized batch fits [maxBytes] (at least one). */
    private fun fitToBudget(
        ctx: Ctx,
        runId: String,
        mapped: List<Pair<StoredRecord, WireRecord>>,
        maxBytes: Int,
    ): List<Pair<StoredRecord, WireRecord>> {
        fun size(list: List<Pair<StoredRecord, WireRecord>>): Int = OkHttpAgentApi.encodeBatch(
            WireBatchRequest(batchId = PLACEHOLDER_ID, deviceId = ctx.deviceId, vehicleId = ctx.vehicleId,
                runId = runId, records = list.map { it.second }),
        ).toByteArray(Charsets.UTF_8).size

        if (size(mapped) <= maxBytes) return mapped
        val envelope = size(emptyList())
        var total = envelope
        var n = 0
        for ((_, w) in mapped) {
            val s = WireJson.batch.encodeToString(WireRecord.serializer(), w).toByteArray(Charsets.UTF_8).size + 1
            if (n > 0 && total + s > maxBytes) break
            total += s
            n++
        }
        var list = mapped.subList(0, n.coerceAtLeast(1))
        while (list.size > 1 && size(list) > maxBytes) list = list.subList(0, list.size - 1)
        return list
    }

    private fun handleBatchError(
        ctx: Ctx,
        res: ApiResult.HttpError,
        sent: List<StoredRecord>,
        fromBisect: Boolean,
    ): Step {
        // #59 P2 (S5): a response is only acted on (quarantine, bisection, backoff) while the
        // scope this cycle pinned is still live; after a settings/assignment change it says
        // nothing about the records under the new scope.
        if (!current(ctx)) return scopeChanged()
        val code = code(res)
        when (res.httpStatus) {
            413 -> {
                if (sent.size == 1) {
                    spool.quarantine(listOf(sent[0].recordId), "server 413: single record exceeds body limit", clock.nowMs())
                    return Step.Continue(true)
                }
                // A large backlog batch: back to 128 records (adjustBacklogBatch), which is no reason to go below.
                if (sent.size <= MAX_RECORDS) batchLimit = (minOf(batchLimit, sent.size) / 2).coerceAtLeast(1)
                if (fromBisect) {
                    val half = sent.size / 2
                    bisectQueue.addFirst(sent.subList(half, sent.size))
                    bisectQueue.addFirst(sent.subList(0, half))
                }
                _status.value = _status.value.copy(lastError = "batch too large; limit now $batchLimit records")
                return Step.Continue(true, keepError = true)
            }
            422 -> {
                if (code == "UNKNOWN_PROFILE_REVISION") {
                    val profiles = profilesNamed(res, sent)
                    if (profiles.isEmpty()) {
                        sent.mapNotNull { it.profileRevisionId }.toSet().forEach { forceRegister += it }
                    } else {
                        forceRegister += profiles
                    }
                    if (fromBisect) bisectQueue.addFirst(sent)
                    unknownProfileStreak++
                    if (unknownProfileStreak > config.unknownProfileRetries) {
                        unknownProfileStreak = 0
                        return Step.Stop(fail("server keeps reporting unknown profile revision", res.retryAfterSec))
                    }
                    _status.value = _status.value.copy(lastError = "server does not know a profile revision; re-registering")
                    return Step.Continue(true, keepError = true)
                }
                unknownProfileStreak = 0
                val named = recordsNamed(res, sent)
                if (named.isNotEmpty()) {
                    spool.quarantine(named, "server 422 $code", clock.nowMs())
                    return Step.Continue(true)
                }
                if (hasOnlyEnvelopeIssues(res)) {
                    // The request envelope (device/vehicle/run IDs) is wrong: no record is at fault.
                    return Step.Stop(fail("server rejected batch envelope (422 $code)", null, phase = SyncPhase.ERROR))
                }
                if (sent.size == 1) {
                    spool.quarantine(listOf(sent[0].recordId), "server 422 $code (isolated by bisection)", clock.nowMs())
                    return Step.Continue(true)
                }
                val half = sent.size / 2
                bisectQueue.addFirst(sent.subList(half, sent.size))
                bisectQueue.addFirst(sent.subList(0, half))
                _status.value = _status.value.copy(lastError = "422 $code; isolating invalid record")
                return Step.Continue(true, keepError = true)
            }
            409 -> {
                if (code == "RECORD_ID_CONFLICT" || code == "SEQUENCE_CONFLICT") {
                    val named = recordsNamed(res, sent)
                    if (named.isNotEmpty()) {
                        spool.quarantine(named, "server 409 $code", clock.nowMs())
                        return Step.Continue(true)
                    }
                }
                if (code in PERMANENT_409) {
                    // #36: a conflict the Server will repeat forever for these records. Isolate them
                    // (kept locally, never deleted) instead of backing off, which would also stall
                    // every other run. RUN_CONFLICT concerns the whole run, so the batch is isolated
                    // as is; other codes concern a segment/profile, so bisect down to the records.
                    if (code == "RUN_CONFLICT" || sent.size == 1) {
                        spool.quarantine(sent.map { it.recordId }, "server 409 $code; kept locally", clock.nowMs())
                        _status.value = _status.value.copy(lastError = "server 409 $code; ${sent.size} records isolated locally")
                        return Step.Continue(true, keepError = true)
                    }
                    val half = sent.size / 2
                    bisectQueue.addFirst(sent.subList(half, sent.size))
                    bisectQueue.addFirst(sent.subList(0, half))
                    _status.value = _status.value.copy(lastError = "409 $code; isolating conflicting records")
                    return Step.Continue(true, keepError = true)
                }
                if (fromBisect) bisectQueue.addFirst(sent)
                return Step.Stop(fail("server 409 $code; data kept", res.retryAfterSec, phase = SyncPhase.ERROR))
            }
        }
        if (fromBisect) bisectQueue.addFirst(sent)
        return Step.Stop(handleGenericHttp(ctx, res, "batch"))
    }

    /** 401/403/426/429/503/5xx/other: shared by profile registration and batches. */
    private fun handleGenericHttp(ctx: Ctx, res: ApiResult.HttpError, what: String): SyncCycleResult {
        val code = code(res)
        return when (res.httpStatus) {
            401, 403 -> block(ctx, SyncPhase.AUTH_FAILED, "$what: HTTP ${res.httpStatus} $code; waiting for new token or settings")
            426 -> block(ctx, SyncPhase.INCOMPATIBLE, "$what: server does not support protocol v$PROTOCOL_VERSION")
            429, 503 -> fail("$what: HTTP ${res.httpStatus} $code", res.retryAfterSec)
            in 500..599 -> fail("$what: HTTP ${res.httpStatus} $code (outcome unknown)", res.retryAfterSec)
            else -> fail("$what: HTTP ${res.httpStatus} $code", res.retryAfterSec, phase = SyncPhase.ERROR)
        }
    }

    // ---------------------------------------------------------------- error details

    private fun code(res: ApiResult.HttpError): String = res.error?.error?.code ?: "-"

    private fun details(res: ApiResult.HttpError): JsonObject? = res.error?.error?.details

    /** record_id / record_ids in details, or Pydantic-style issue locations ["body","records","<i>",...]. */
    private fun recordsNamed(res: ApiResult.HttpError, sent: List<StoredRecord>): List<String> {
        val inBatch = sent.map { it.recordId }.toSet()
        val out = linkedSetOf<String>()
        val d = details(res) ?: return emptyList()
        (d["record_id"] as? JsonPrimitive)?.contentOrNull?.let { out += it }
        (d["record_ids"] as? JsonArray)?.forEach { e -> (e as? JsonPrimitive)?.contentOrNull?.let { out += it } }
        recordIssueIndexes(d).forEach { i -> sent.getOrNull(i)?.let { out += it.recordId } }
        return out.filter { it in inBatch }
    }

    private fun profilesNamed(res: ApiResult.HttpError, sent: List<StoredRecord>): Set<String> {
        val out = linkedSetOf<String>()
        val d = details(res) ?: return out
        (d["profile_revision_id"] as? JsonPrimitive)?.contentOrNull?.let { out += it }
        val ids = recordsNamed(res, sent).toSet()
        sent.filter { it.recordId in ids }.mapNotNull { it.profileRevisionId }.forEach { out += it }
        return out
    }

    private fun issueLocs(d: JsonObject): List<List<String>> =
        (d["issues"] as? JsonArray)?.mapNotNull { issue ->
            ((issue as? JsonObject)?.get("loc") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        } ?: emptyList()

    private fun recordIssueIndexes(d: JsonObject): List<Int> =
        issueLocs(d).mapNotNull { loc ->
            if (loc.size >= 3 && loc[0] == "body" && loc[1] == "records") loc[2].toIntOrNull() else null
        }

    private fun hasOnlyEnvelopeIssues(res: ApiResult.HttpError): Boolean {
        val d = details(res) ?: return false
        val locs = issueLocs(d)
        if (locs.isEmpty()) return false
        return locs.all { loc -> !(loc.size >= 2 && loc[0] == "body" && loc[1] == "records") }
    }

    // ---------------------------------------------------------------- state helpers

    private fun context(): Ctx? {
        val sc = scope() ?: return null
        if (requireTokenBinding && !sc.isTokenBound) return null
        val api = if (sc == cachedApiScope) cachedApi!! else apiFactory.create(sc).also {
            cachedApiScope = sc; cachedApi = it
        }
        return Ctx(sc, api, fingerprint(sc.token, sc.baseUrl, sc.deviceId, sc.vehicleId))
    }

    private fun fingerprint(vararg parts: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it.toByteArray(Charsets.UTF_8)); md.update(0) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun block(ctx: Ctx, phase: SyncPhase, reason: String): SyncCycleResult {
        blockedFingerprint = ctx.fingerprint
        blockedPhase = phase
        blockedReason = reason
        publish(phase, reason)
        return SyncCycleResult.BLOCKED
    }

    /** Count a failure and schedule the next attempt (Retry-After wins when given). */
    private fun fail(reason: String, retryAfterSec: Long?, phase: SyncPhase = SyncPhase.BACKOFF, connection: Boolean = false): SyncCycleResult {
        consecutiveFailures++
        waitsForConnection = connection
        val delay = if (retryAfterSec != null) {
            (retryAfterSec * 1000).coerceIn(0, config.maxRetryAfterMs)
        } else {
            val exp = config.initialBackoffMs * (1L shl (consecutiveFailures - 1).coerceAtMost(20))
            val capped = exp.coerceAtMost(config.maxBackoffMs)
            (capped - (capped * config.jitterRatio * random.nextDouble()).toLong()).coerceAtLeast(1)
        }
        nextAttemptAtMs = clock.nowMs() + delay
        publish(phase, reason)
        return SyncCycleResult.BACKING_OFF
    }

    override fun onServerReachableAgain(): Boolean {
        if (nextAttemptAtMs == null || !waitsForConnection) return false
        nextAttemptAtMs = null // the failure count stays: the next failure waits as long as before
        return true
    }

    private fun idle(result: SyncCycleResult): SyncCycleResult {
        consecutiveFailures = 0
        nextAttemptAtMs = null
        if (refusedProfiles.isNotEmpty()) {
            publish(SyncPhase.ERROR, "profile revision refused by server (${refusedProfiles.size}); its data is kept locally")
        } else {
            publish(SyncPhase.IDLE, null)
        }
        return result
    }

    private fun publish(phase: SyncPhase, error: String?) {
        val quarantined = try {
            spool.stats().quarantinedRecords
        } catch (e: Exception) {
            _status.value.quarantined
        }
        _status.value = SyncStatus(
            phase = phase,
            lastAckAtMs = lastAckAtMs,
            lastError = error,
            nextAttemptAtMs = if (phase == SyncPhase.BACKOFF || phase == SyncPhase.ERROR) nextAttemptAtMs else null,
            quarantined = quarantined,
        )
    }

    private companion object {
        /** wire v1 §4.6, unless the Server announces a size instead. */
        const val MAX_RECORDS = 128
        const val QUICK_BATCH_MS = 1_000L
        const val SLOW_BATCH_MS = 3_000L
        const val PLACEHOLDER_ID = "00000000-0000-4000-8000-000000000000"

        /**
         * Server b2c46fc `store.ingest_batch` 409 codes that never resolve by retrying the same
         * records (wire v1 §2.3: keep the originals, do not overwrite). RECORD_ID/SEQUENCE
         * conflicts normally name the record and are handled above; without a name they are
         * bisected like the others. Unknown 409 codes keep the conservative backoff.
         */
        val PERMANENT_409 = setOf("RUN_CONFLICT", "PROFILE_SCOPE", "SEGMENT_CONFLICT", "SEGMENT_PROFILE_CONFLICT",
            "RECORD_ID_CONFLICT", "SEQUENCE_CONFLICT")
    }
}
