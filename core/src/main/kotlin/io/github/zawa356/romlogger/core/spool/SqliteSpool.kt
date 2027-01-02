package io.github.zawa356.romlogger.core.spool

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * SQLite implementation of [Spool] over the platform-neutral [SqlDriver].
 *
 * - Schema is versioned with `PRAGMA user_version` and migrated on construction.
 * - Every database access holds this monitor because [SqlDriver] is not thread-safe. The recording waits
 *   for it, so nothing may hold it for a time that grows with the number of stored records.
 * - Records are immutable: only `state`, `acked_at_ms` and quarantine columns ever change.
 * - Rows are deleted only by [purgeAcked], and only in state ACKED.
 *
 * [clock] is used by [purgeAcked] to turn the retention age into a cutoff.
 */
class SqliteSpool(
    private val driver: SqlDriver,
    private val clock: Clock,
    /** Called without the monitor between two steps of [purgeAcked], so that waiting threads get their turn. */
    private val betweenPurgeSteps: () -> Unit = { Thread.sleep(PURGE_PAUSE_MS) },
) : Spool {

    /** Guarded by this monitor together with [append], so no GNSS observation can slip in as PENDING after OFF. */
    private var gnssUploadEnabled = true
    /** An OFF was applied but its withhold UPDATE has not succeeded yet. */
    private var gnssWithholdPending = false

    /**
     * PENDING records and their bytes by run, kept up to date by every write; null = to be counted again.
     * Counting them for every batch and every look of the screen read the whole backlog each time: with
     * 200,000 unsent records a batch took about 15 s (X10, 2027-01-02).
     */
    private var pendingByRun: HashMap<String, PendingCount>? = null

    private data class PendingCount(val records: Long, val bytes: Long)

    private fun pending(): HashMap<String, PendingCount> = pendingByRun ?: driver.query(
        "SELECT run_id, COUNT(*) AS n, SUM(approx_bytes) AS b FROM records WHERE state = 'PENDING' GROUP BY run_id", mapper = ::runCount,
    ).toMap(HashMap()).also { pendingByRun = it }

    private fun runCount(r: SqlRow) = r.string("run_id") to PendingCount(r.long("n"), r.long("b"))

    private fun addPending(changes: List<Pair<String, PendingCount>>, sign: Int) {
        val all = pendingByRun ?: return // counted when asked for
        for ((run, c) in changes) {
            val old = all[run] ?: PendingCount(0, 0)
            val new = PendingCount(old.records + sign * c.records, old.bytes + sign * c.bytes)
            if (new.records == 0L) all.remove(run) else all[run] = new
        }
    }

    /** Takes [recordIds] out of PENDING: [set] names the new state, [args] are its values. */
    private fun leavePending(recordIds: Collection<String>, set: String, args: List<Any?>) {
        val left = ArrayList<Pair<String, PendingCount>>()
        driver.transaction {
            recordIds.distinct().chunked(IN_CHUNK).forEach { chunk ->
                left += driver.query(
                    "SELECT run_id, COUNT(*) AS n, SUM(approx_bytes) AS b FROM records WHERE ${pendingAmong(chunk.size)} GROUP BY run_id",
                    chunk, ::runCount,
                )
                driver.update("UPDATE records SET $set WHERE ${pendingAmong(chunk.size)}", args + chunk)
            }
        }
        addPending(left, -1)
    }

    init {
        synchronized(this) { migrate() }
    }

    // ---------------------------------------------------------------- schema

    private fun migrate() {
        val version = driver.query("PRAGMA user_version") { it.long("user_version") }.firstOrNull() ?: 0L
        if (version > SCHEMA_VERSION) {
            throw SpoolWriteException("spool schema version $version is newer than supported $SCHEMA_VERSION")
        }
        if (version < 1L) {
            driver.transaction {
                SCHEMA_V1.forEach { driver.execute(it) }
                driver.execute("PRAGMA user_version = 1")
            }
        }
        if (version < 2L) {
            // v2: profile registration is per (revision, server origin + device + vehicle).
            // The v1 global registered_at_ms flag is ignored (re-registration is idempotent).
            driver.transaction {
                SCHEMA_V2.forEach { driver.execute(it) }
                driver.execute("PRAGMA user_version = 2")
            }
        }
    }

    // ---------------------------------------------------------------- runs / segments / profiles

    @Synchronized
    override fun saveRun(run: RunInfo) = write("saveRun") {
        driver.execute(
            "INSERT OR IGNORE INTO runs(run_id, started_at_ms, ended_at_ms, device_id, vehicle_id) VALUES (?,?,?,?,?)",
            listOf(run.runId, run.startedAtMs, run.endedAtMs, run.deviceId, run.vehicleId),
        )
    }

    @Synchronized
    override fun endRun(runId: String, endedAtMs: Long) = write("endRun") {
        driver.update("UPDATE runs SET ended_at_ms = ? WHERE run_id = ? AND ended_at_ms IS NULL", listOf(endedAtMs, runId))
        Unit
    }

    @Synchronized
    override fun run(runId: String): RunInfo? =
        driver.query("SELECT * FROM runs WHERE run_id = ?", listOf(runId)) { r ->
            RunInfo(
                runId = r.string("run_id"),
                startedAtMs = r.long("started_at_ms"),
                endedAtMs = r.longOrNull("ended_at_ms"),
                deviceId = r.stringOrNull("device_id"),
                vehicleId = r.stringOrNull("vehicle_id"),
            )
        }.firstOrNull()

    @Synchronized
    override fun saveSegment(segment: SegmentInfo) = write("saveSegment") {
        driver.execute(
            "INSERT OR IGNORE INTO segments(segment_id, run_id, profile_revision_id, started_at_ms) VALUES (?,?,?,?)",
            listOf(segment.segmentId, segment.runId, segment.profileRevisionId, segment.startedAtMs),
        )
    }

    /** Idempotent for identical content; a different content under the same ID is rejected (revisions are immutable). */
    @Synchronized
    override fun saveProfileRevision(revision: ProfileRevision) {
        val existing = profileRevision(revision.profileRevisionId)
        if (existing != null) {
            if (existing != revision) {
                throw SpoolWriteException("profile revision ${revision.profileRevisionId} is immutable; content differs")
            }
            return
        }
        write("saveProfileRevision") {
            driver.execute(
                "INSERT INTO profile_revisions(profile_revision_id, profile_id, profile_version, fingerprint, parameters_json, created_at_ms, registered_at_ms) VALUES (?,?,?,?,?,?,NULL)",
                listOf(
                    revision.profileRevisionId, revision.profileId, revision.profileVersion.toLong(),
                    revision.fingerprint, encodeParams(revision.parameters), revision.createdAtMs,
                ),
            )
        }
    }

    @Synchronized
    override fun profileRevision(id: String): ProfileRevision? =
        driver.query("SELECT * FROM profile_revisions WHERE profile_revision_id = ?", listOf(id), ::mapRevision).firstOrNull()

    @Synchronized
    override fun maxSequence(runId: String): Long =
        driver.query("SELECT MAX(sequence) AS m FROM records WHERE run_id = ?", listOf(runId)) { it.longOrNull("m") }
            .firstOrNull() ?: -1L

    // ---------------------------------------------------------------- records

    @Synchronized
    override fun append(records: List<StoredRecord>) {
        if (records.isEmpty()) return
        write("append") {
            val added = ArrayList<Pair<String, PendingCount>>()
            driver.transaction {
                for (rec in records) {
                    val valuesJson = if (rec.values.isEmpty()) null else encodeValues(rec.values)
                    val withheld = !gnssUploadEnabled && rec.kind == RecordKind.OBSERVATION && rec.channel == ChannelKind.GNSS
                    val state = if (rec.eligibility == SyncEligibility.LOCAL_ONLY || withheld) SyncState.LOCAL_ONLY else SyncState.PENDING
                    val bytes = RECORD_OVERHEAD_BYTES + (valuesJson?.length ?: 0) + (rec.dataJson?.length ?: 0) +
                        (rec.eventType?.length ?: 0)
                    driver.execute(
                        """INSERT INTO records(record_id, run_id, segment_id, sequence, kind, channel, provenance,
                           captured_at_ms, profile_revision_id, values_json, event_type, data_json, eligibility, state,
                           approx_bytes) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        listOf(
                            rec.recordId, rec.runId, rec.segmentId, rec.sequence, rec.kind.name, rec.channel.name,
                            rec.provenance.name, rec.capturedAtMs, rec.profileRevisionId, valuesJson, rec.eventType,
                            rec.dataJson, rec.eligibility.name, state.name, bytes.toLong(),
                        ),
                    )
                    if (state == SyncState.PENDING) added += rec.runId to PendingCount(1, bytes.toLong())
                }
            }
            addPending(added, +1)
        }
    }

    @Synchronized
    override fun nextBatchCandidates(
        maxRecords: Int, preferNewest: Boolean, deviceId: String, vehicleId: String, registrationScope: String,
    ): List<StoredRecord> {
        if (maxRecords <= 0) return emptyList()
        val dir = if (preferNewest) "DESC" else "ASC"
        val runId = driver.query(
            "SELECT r.run_id AS run_id FROM records r JOIN runs u ON u.run_id = r.run_id WHERE $SENDABLE_FILTER " +
                "ORDER BY r.captured_at_ms $dir, r.sequence $dir LIMIT 1",
            listOf(deviceId, vehicleId, registrationScope),
        ) { it.string("run_id") }.firstOrNull() ?: return emptyList()
        val rows = driver.query(
            "SELECT r.* FROM records r JOIN runs u ON u.run_id = r.run_id WHERE $SENDABLE_FILTER AND r.run_id = ? " +
                "ORDER BY r.sequence $dir LIMIT ?",
            listOf(deviceId, vehicleId, registrationScope, runId, maxRecords.toLong()),
            ::mapRecord,
        )
        return if (preferNewest) rows.reversed() else rows
    }

    @Synchronized
    override fun setGnssUploadEnabled(enabled: Boolean): Int = write("setGnssUploadEnabled") {
        if (enabled) {
            // A failed OFF withhold must succeed before ON, or GNSS queued at OFF would be sent.
            val withheld = if (gnssWithholdPending) withholdPendingGnss() else 0
            gnssWithholdPending = false
            gnssUploadEnabled = true
            withheld // never LOCAL_ONLY -> PENDING
        } else {
            gnssUploadEnabled = false // new GNSS appends are LOCAL_ONLY from now, even if the UPDATE fails
            gnssWithholdPending = true
            withholdPendingGnss().also { gnssWithholdPending = false }
        }
    }

    private fun withholdPendingGnss(): Int = driver.update(
        "UPDATE records SET state = 'LOCAL_ONLY' WHERE state = 'PENDING' AND kind = 'OBSERVATION' AND channel = 'GNSS'",
    ).also { pendingByRun = null }

    @Synchronized
    override fun isGnssUploadEnabled(): Boolean = gnssUploadEnabled

    @Synchronized
    override fun pendingSubset(recordIds: Collection<String>): Set<String> {
        val out = HashSet<String>()
        recordIds.distinct().chunked(IN_CHUNK).forEach { chunk ->
            out += driver.query(
                "SELECT record_id FROM records WHERE ${pendingAmong(chunk.size)}", chunk,
            ) { it.string("record_id") }
        }
        return out
    }

    @Synchronized
    override fun markAcked(recordIds: Collection<String>, ackedAtMs: Long) = write("markAcked") {
        leavePending(recordIds, "state = 'ACKED', acked_at_ms = ?", listOf(ackedAtMs))
    }

    @Synchronized
    override fun quarantine(recordIds: Collection<String>, reason: String, atMs: Long) = write("quarantine") {
        leavePending(recordIds, "state = 'QUARANTINED', quarantine_reason = ?, quarantined_at_ms = ?", listOf(reason, atMs))
    }

    @Synchronized
    override fun markProfileRegistered(profileRevisionId: String, registrationScope: String, atMs: Long) =
        write("markProfileRegistered") {
            driver.execute(
                "INSERT OR IGNORE INTO profile_registrations(profile_revision_id, registration_scope, registered_at_ms) VALUES (?,?,?)",
                listOf(profileRevisionId, registrationScope, atMs),
            )
        }

    @Synchronized
    override fun isProfileRegistered(profileRevisionId: String, registrationScope: String): Boolean =
        driver.query(
            "SELECT 1 AS x FROM profile_registrations WHERE profile_revision_id = ? AND registration_scope = ?",
            listOf(profileRevisionId, registrationScope),
        ) { it.long("x") }.isNotEmpty()

    @Synchronized
    override fun unregisteredProfileRevisionsWithPending(
        deviceId: String, vehicleId: String, registrationScope: String,
    ): List<ProfileRevision> =
        driver.query(
            "SELECT p.* FROM profile_revisions p WHERE NOT EXISTS (" +
                "SELECT 1 FROM profile_registrations g WHERE g.profile_revision_id = p.profile_revision_id " +
                "AND g.registration_scope = ?) AND EXISTS (" +
                "SELECT 1 FROM records r JOIN runs u ON u.run_id = r.run_id " +
                "WHERE r.profile_revision_id = p.profile_revision_id AND r.state = 'PENDING' " +
                "AND r.eligibility = 'SENDABLE' AND r.kind = 'OBSERVATION' " +
                "AND u.device_id = ? AND u.vehicle_id = ?) ORDER BY p.created_at_ms, p.profile_revision_id",
            listOf(registrationScope, deviceId, vehicleId), ::mapRevision,
        )

    @Synchronized
    override fun stats(): SpoolStats {
        val runs = pending().values
        val oldest = driver.query(
            "SELECT captured_at_ms FROM records WHERE state = 'PENDING' ORDER BY captured_at_ms LIMIT 1",
        ) { it.long("captured_at_ms") }.firstOrNull()
        return SpoolStats(runs.sumOf { it.records }, runs.sumOf { it.bytes }, count(SyncState.QUARANTINED), oldest)
    }

    @Synchronized
    override fun pendingByAssignment(): Map<Pair<String, String>, Long> {
        val out = HashMap<Pair<String, String>, Long>()
        for ((runId, c) in pending()) {
            val run = run(runId) ?: continue
            out.merge((run.deviceId ?: continue) to (run.vehicleId ?: continue), c.records, Long::plus)
        }
        return out
    }

    @Synchronized
    override fun count(state: SyncState): Long =
        driver.query("SELECT COUNT(*) AS n FROM records WHERE state = ?", listOf(state.name)) { it.long("n") }.first()

    /**
     * Deletes ACKED records only.
     * 1. Age: records whose `acked_at_ms` is older than `clock.nowMs() - olderThanMs`
     *    ([olderThanMs] is a retention AGE in milliseconds, e.g. days * 86_400_000).
     * 2. Size: if [maxBytes] is set, oldest-ACKED-first until the remaining ACKED bytes <= maxBytes.
     * PENDING, QUARANTINED and LOCAL_ONLY rows are never touched.
     *
     * Works in small steps and releases the monitor after each one: days of sent records are over a million
     * rows, and handling them at once kept the recording from saving. Takes a while; not for the sync thread.
     */
    override fun purgeAcked(olderThanMs: Long, maxBytes: Long?): Int {
        val cutoff = clock.nowMs() - olderThanMs
        var deleted = 0
        do {
            val n = purgeStep {
                driver.update(
                    "DELETE FROM records WHERE rowid IN (SELECT rowid FROM records WHERE state = 'ACKED' " +
                        "AND acked_at_ms < ? ORDER BY acked_at_ms LIMIT $PURGE_DELETE_ROWS)", listOf(cutoff),
                )
            }
            deleted += n
        } while (n == PURGE_DELETE_ROWS)
        if (maxBytes != null) {
            var total = ackedBytes()
            while (total > maxBytes) {
                val victims = purgeStep { deleteOldestAcked(total - maxBytes) }
                if (victims.isEmpty()) break
                deleted += victims.size
                total -= victims.sum()
            }
        }
        return deleted
    }

    private fun <T> purgeStep(step: () -> T): T =
        synchronized(this) { write("purgeAcked", step) }.also { betweenPurgeSteps() }

    /** Added up page by page along the (state, acked_at_ms) index; records of one instant stay on one page. */
    private fun ackedBytes(): Long {
        var total = 0L
        var after = Long.MIN_VALUE
        while (true) {
            val (end, bytes) = purgeStep {
                val end = driver.query(
                    "SELECT acked_at_ms FROM records WHERE state = 'ACKED' AND acked_at_ms > ? " +
                        "ORDER BY acked_at_ms LIMIT 1 OFFSET $PURGE_COUNT_ROWS", listOf(after),
                ) { it.long("acked_at_ms") }.firstOrNull()
                end to driver.query(
                    "SELECT COALESCE(SUM(approx_bytes),0) AS b FROM records WHERE state = 'ACKED' " +
                        "AND acked_at_ms > ? AND acked_at_ms <= ?", listOf(after, end ?: Long.MAX_VALUE),
                ) { it.long("b") }.first()
            }
            total += bytes
            after = end ?: return total
        }
    }

    /** Deletes the oldest ACKED records until [excess] bytes are gone, at most one step; returns their sizes. */
    private fun deleteOldestAcked(excess: Long): List<Long> {
        var left = excess
        val victims = driver.query(
            "SELECT rowid AS id, approx_bytes FROM records WHERE state = 'ACKED' ORDER BY acked_at_ms, rowid LIMIT $PURGE_DELETE_ROWS",
        ) { it.long("id") to it.long("approx_bytes") }
            .takeWhile { (_, bytes) -> (left > 0).also { left -= bytes } }
        if (victims.isNotEmpty()) {
            // "+state": not by the state index, which would visit every ACKED record for each step.
            driver.update("DELETE FROM records WHERE +state = 'ACKED' AND rowid IN (${marks(victims.size)})", victims.map { it.first })
        }
        return victims.map { it.second }
    }

    @Synchronized
    override fun records(runId: String, limit: Int, afterSequence: Long): List<StoredRecord> =
        driver.query(
            "SELECT * FROM records WHERE run_id = ? AND sequence > ? ORDER BY sequence ASC LIMIT ?",
            listOf(runId, afterSequence, limit.toLong()), ::mapRecord,
        )

    /** Sync state of one record (diagnostics/tests); null if absent. */
    @Synchronized
    fun stateOf(recordId: String): SyncState? =
        driver.query("SELECT state FROM records WHERE record_id = ?", listOf(recordId)) {
            SyncState.valueOf(it.string("state"))
        }.firstOrNull()

    /** Quarantine reason of one record (diagnostics/tests). */
    @Synchronized
    fun quarantineReason(recordId: String): String? =
        driver.query("SELECT quarantine_reason FROM records WHERE record_id = ?", listOf(recordId)) {
            it.stringOrNull("quarantine_reason")
        }.firstOrNull()

    // ---------------------------------------------------------------- helpers

    private inline fun <T> write(op: String, block: () -> T): T =
        try {
            block()
        } catch (e: SpoolWriteException) {
            throw e
        } catch (e: Exception) {
            throw SpoolWriteException("spool $op failed: ${e.message}", e)
        }

    private fun mapRevision(r: SqlRow) = ProfileRevision(
        profileRevisionId = r.string("profile_revision_id"),
        profileId = r.string("profile_id"),
        profileVersion = r.long("profile_version").toInt(),
        fingerprint = r.string("fingerprint"),
        parameters = decodeParams(r.string("parameters_json")),
        createdAtMs = r.long("created_at_ms"),
    )

    private fun mapRecord(r: SqlRow) = StoredRecord(
        recordId = r.string("record_id"),
        runId = r.string("run_id"),
        segmentId = r.stringOrNull("segment_id"),
        sequence = r.long("sequence"),
        kind = RecordKind.valueOf(r.string("kind")),
        channel = ChannelKind.valueOf(r.string("channel")),
        provenance = Provenance.valueOf(r.string("provenance")),
        capturedAtMs = r.long("captured_at_ms"),
        profileRevisionId = r.stringOrNull("profile_revision_id"),
        values = r.stringOrNull("values_json")?.let(::decodeValues) ?: emptyList(),
        eventType = r.stringOrNull("event_type"),
        dataJson = r.stringOrNull("data_json"),
        eligibility = SyncEligibility.valueOf(r.string("eligibility")),
    )

    @Serializable
    private data class ValueJson(@SerialName("p") val parameterId: String, @SerialName("v") val value: Double)

    @Serializable
    private data class ParamJson(val parameterId: String, val name: String, val unit: String, val channel: String)

    private fun encodeValues(v: List<ParamValue>): String =
        JSON.encodeToString(VALUES_SER, v.map { ValueJson(it.parameterId, it.value) })

    private fun decodeValues(s: String): List<ParamValue> =
        JSON.decodeFromString(VALUES_SER, s).map { ParamValue(it.parameterId, it.value) }

    private fun encodeParams(p: List<ParameterDef>): String =
        JSON.encodeToString(PARAMS_SER, p.map { ParamJson(it.parameterId, it.name, it.unit, it.channel.name) })

    private fun decodeParams(s: String): List<ParameterDef> =
        JSON.decodeFromString(PARAMS_SER, s).map { ParameterDef(it.parameterId, it.name, it.unit, ChannelKind.valueOf(it.channel)) }

    internal companion object {
        const val SCHEMA_VERSION = 2L
        const val IN_CHUNK = 400
        const val PURGE_DELETE_ROWS = 50
        const val PURGE_COUNT_ROWS = 1_000
        const val PURGE_PAUSE_MS = 10L
        const val RECORD_OVERHEAD_BYTES = 160
        val JSON = Json { encodeDefaults = true }
        private val VALUES_SER = ListSerializer(ValueJson.serializer())
        private val PARAMS_SER = ListSerializer(ParamJson.serializer())

        /** "+state": found by record ID, not by the state index, which would visit the whole backlog for each batch. */
        fun pendingAmong(n: Int) = "+state = 'PENDING' AND record_id IN (${marks(n)})"

        fun marks(n: Int) = List(n) { "?" }.joinToString(",")

        /**
         * Pending + sendable + run assigned to (device, vehicle) + observation profile registered
         * in the registration scope. Binds: deviceId, vehicleId, registrationScope.
         */
        const val SENDABLE_FILTER =
            "r.state = 'PENDING' AND r.eligibility = 'SENDABLE' AND u.device_id = ? AND u.vehicle_id = ? AND " +
                "(r.kind <> 'OBSERVATION' OR EXISTS (SELECT 1 FROM profile_registrations g " +
                "WHERE g.profile_revision_id = r.profile_revision_id AND g.registration_scope = ?))"

        val SCHEMA_V2 = listOf(
            """CREATE TABLE IF NOT EXISTS profile_registrations(
                profile_revision_id TEXT NOT NULL,
                registration_scope TEXT NOT NULL,
                registered_at_ms INTEGER NOT NULL,
                PRIMARY KEY(profile_revision_id, registration_scope))""",
        )

        val SCHEMA_V1 = listOf(
            """CREATE TABLE IF NOT EXISTS runs(
                run_id TEXT PRIMARY KEY NOT NULL,
                started_at_ms INTEGER NOT NULL,
                ended_at_ms INTEGER,
                device_id TEXT,
                vehicle_id TEXT)""",
            """CREATE TABLE IF NOT EXISTS profile_revisions(
                profile_revision_id TEXT PRIMARY KEY NOT NULL,
                profile_id TEXT NOT NULL,
                profile_version INTEGER NOT NULL,
                fingerprint TEXT NOT NULL,
                parameters_json TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                registered_at_ms INTEGER)""",
            """CREATE TABLE IF NOT EXISTS segments(
                segment_id TEXT PRIMARY KEY NOT NULL,
                run_id TEXT NOT NULL,
                profile_revision_id TEXT NOT NULL,
                started_at_ms INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS records(
                record_id TEXT PRIMARY KEY NOT NULL,
                run_id TEXT NOT NULL,
                segment_id TEXT,
                sequence INTEGER NOT NULL,
                kind TEXT NOT NULL,
                channel TEXT NOT NULL,
                provenance TEXT NOT NULL,
                captured_at_ms INTEGER NOT NULL,
                profile_revision_id TEXT,
                values_json TEXT,
                event_type TEXT,
                data_json TEXT,
                eligibility TEXT NOT NULL,
                state TEXT NOT NULL,
                approx_bytes INTEGER NOT NULL,
                acked_at_ms INTEGER,
                quarantine_reason TEXT,
                quarantined_at_ms INTEGER,
                UNIQUE(run_id, sequence))""",
            "CREATE INDEX IF NOT EXISTS idx_records_state_run_seq ON records(state, run_id, sequence)",
            "CREATE INDEX IF NOT EXISTS idx_records_state_captured ON records(state, captured_at_ms)",
            "CREATE INDEX IF NOT EXISTS idx_records_state_acked ON records(state, acked_at_ms)",
            "CREATE INDEX IF NOT EXISTS idx_records_profile ON records(profile_revision_id)",
            "CREATE INDEX IF NOT EXISTS idx_segments_run ON segments(run_id)",
        )
    }
}
