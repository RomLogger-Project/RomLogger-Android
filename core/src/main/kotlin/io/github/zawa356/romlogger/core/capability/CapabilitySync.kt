package io.github.zawa356.romlogger.core.capability

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.WireCapabilityParameter
import io.github.zawa356.romlogger.core.sync.WireCapabilitySnapshotRequest
import io.github.zawa356.romlogger.core.sync.WireJson
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import io.github.zawa356.romlogger.core.util.rfc3339

enum class CapabilitySyncResult {
    /** Not registered, or nothing measurable to report (no definition). */
    NOTHING,
    UP_TO_DATE,
    SENT,
    /** Kept on the device; sent again after the backoff. */
    RETRY_LATER,
    /** Refused; waits for other credentials or other content. */
    BLOCKED,
}

/**
 * Keeps the Server's capability snapshot (wire v1 IF-004) equal to what this device can measure.
 *
 * The newest snapshot is stored before it is sent, one row per registration (server + device +
 * vehicle), so a lost answer or a restart repeats the same snapshot_id and content, unchanged content
 * is never sent twice, and a row is only ever sent to the registration it was made for.
 *
 * Not thread-safe: runs inside the sync cycle (single flight). Blocks on network I/O.
 */
class CapabilitySync(
    private val db: SqlDriver,
    private val scope: () -> ConnectionScope?,
    private val apiFactory: AgentApiFactory,
    /** What can be measured under the given [ConnectionScope.registrationKey]; null = nothing to report. */
    private val view: (registrationKey: String) -> CapabilityView?,
    loggerVersion: String,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val initialBackoffMs: Long = 2_000,
    private val maxBackoffMs: Long = 5 * 60_000,
    private val maxRetryAfterMs: Long = 60 * 60_000,
) {
    private val loggerVersion = loggerVersion.ifBlank { "unknown" }.take(120)

    private class Row(val snapshotId: String, val observedAtMs: Long, val content: String, val definitionFingerprint: String,
                      val loggerVersion: String, val ecuConfirmed: Boolean, val state: String)

    /** Backoff and refusals belong to one connection; other credentials or another target start afresh. */
    private var attemptScope: ConnectionScope? = null
    private var failures = 0
    private var nextAttemptAtMs = 0L
    private var credentialsRefused = false
    private var refusedSnapshotId: String? = null

    init {
        db.execute(
            """CREATE TABLE IF NOT EXISTS capability_snapshots(
                registration_key TEXT PRIMARY KEY,
                snapshot_id TEXT NOT NULL,
                observed_at INTEGER NOT NULL,
                content TEXT NOT NULL,
                definition_fingerprint TEXT NOT NULL,
                logger_version TEXT NOT NULL,
                ecu_confirmed INTEGER NOT NULL,
                state TEXT NOT NULL)""")
    }

    fun runOnce(): CapabilitySyncResult {
        val sc = scope()?.takeIf { it.isTokenBound } ?: return CapabilitySyncResult.NOTHING
        if (sc != attemptScope) {
            attemptScope = sc
            failures = 0; nextAttemptAtMs = 0; credentialsRefused = false; refusedSnapshotId = null
        }
        val row = latestRow(sc) ?: return CapabilitySyncResult.NOTHING
        return when {
            row.state == SENT -> CapabilitySyncResult.UP_TO_DATE
            credentialsRefused || row.snapshotId == refusedSnapshotId -> CapabilitySyncResult.BLOCKED
            clock.nowMs() < nextAttemptAtMs -> CapabilitySyncResult.RETRY_LATER
            else -> send(sc, row)
        }
    }

    /** The stored row, replaced first when what can be measured has changed. */
    private fun latestRow(sc: ConnectionScope): Row? {
        val key = sc.registrationKey
        val stored = db.query("SELECT * FROM capability_snapshots WHERE registration_key=?", listOf(key)) {
            Row(it.string("snapshot_id"), it.long("observed_at"), it.string("content"), it.string("definition_fingerprint"),
                it.string("logger_version"), it.long("ecu_confirmed") == 1L, it.string("state"))
        }.firstOrNull()
        val v = view(key) ?: return stored
        val content = contentOf(sc, v)
        if (stored != null) {
            if (stored.content == content) return stored
            // The ECU has not been seen since the start of the process: what it showed earlier with this
            // definition stays the newest knowledge (its observed_at tells its age). Also after an app
            // update: the next ECU connection reports the new version.
            if (stored.ecuConfirmed && !v.ecuConfirmed && stored.definitionFingerprint == v.definitionFingerprint) return stored
        }
        // The Server takes the snapshot with the latest observed_at as current: never step back, even
        // when the head unit's clock was corrected backwards.
        val at = maxOf(clock.nowMs(), (stored?.observedAtMs ?: Long.MIN_VALUE / 2) + 1)
        val row = Row(ids.newId(), at, content, v.definitionFingerprint, loggerVersion, v.ecuConfirmed, PENDING)
        db.execute("INSERT OR REPLACE INTO capability_snapshots VALUES (?,?,?,?,?,?,?,?)",
            listOf(key, row.snapshotId, at, content, row.definitionFingerprint, loggerVersion, if (row.ecuConfirmed) 1L else 0L, PENDING))
        return row
    }

    /** Request body without observed_at (blank): the unit of comparison. */
    private fun contentOf(sc: ConnectionScope, v: CapabilityView): String = WireJson.batch.encodeToString(
        WireCapabilitySnapshotRequest.serializer(),
        WireCapabilitySnapshotRequest(
            deviceId = sc.deviceId, vehicleId = sc.vehicleId, loggerVersion = loggerVersion,
            definitionFingerprint = v.definitionFingerprint, ecuIdentity = v.ecuIdentity, observedAt = "",
            parameters = v.parameters.map { WireCapabilityParameter(it.parameterId, it.name, it.unit, it.availability.wire, it.evidence) },
        ))

    private fun send(sc: ConnectionScope, row: Row): CapabilitySyncResult {
        val req = WireJson.batch.decodeFromString(WireCapabilitySnapshotRequest.serializer(), row.content)
            .copy(observedAt = rfc3339(row.observedAtMs))
        return when (val r = apiFactory.create(sc).putCapabilitySnapshot(row.snapshotId, req)) {
            is ApiResult.Ok -> {
                // True for this registration's row even if the settings changed meanwhile.
                db.update("UPDATE capability_snapshots SET state=? WHERE registration_key=? AND snapshot_id=?",
                    listOf(SENT, sc.registrationKey, row.snapshotId))
                failures = 0; nextAttemptAtMs = 0
                CapabilitySyncResult.SENT
            }
            is ApiResult.HttpError -> when (r.httpStatus) {
                401, 403, 426 -> { credentialsRefused = true; CapabilitySyncResult.BLOCKED }
                400, 409, 413, 422 -> { refusedSnapshotId = row.snapshotId; CapabilitySyncResult.BLOCKED }
                else -> retryLater(r.retryAfterSec)
            }
            is ApiResult.NetworkError -> retryLater(null)
            is ApiResult.NotConfigured -> CapabilitySyncResult.NOTHING
        }
    }

    private fun retryLater(retryAfterSec: Long?): CapabilitySyncResult {
        failures++
        val delay = retryAfterSec?.let { (it.coerceAtMost(maxRetryAfterMs / 1000) * 1000).coerceAtLeast(0) }
            ?: (initialBackoffMs shl (failures - 1).coerceAtMost(20)).coerceAtMost(maxBackoffMs)
        nextAttemptAtMs = clock.nowMs() + delay
        return CapabilitySyncResult.RETRY_LATER
    }

    private companion object {
        const val PENDING = "pending"
        const val SENT = "sent"
    }
}
