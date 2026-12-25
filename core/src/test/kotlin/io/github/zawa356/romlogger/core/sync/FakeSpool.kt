package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SpoolStats

/**
 * In-memory [Spool] following the Spool.kt KDoc (assignment filter, registered-profile
 * filter, newest/oldest window). Test-only stand-in for T02's SqliteSpool.
 */
class FakeSpool : Spool {
    val runs = LinkedHashMap<String, RunInfo>()
    val segments = LinkedHashMap<String, SegmentInfo>()
    val profiles = LinkedHashMap<String, ProfileRevision>()
    /** (profileRevisionId, registrationScope) pairs. */
    val registeredIn = LinkedHashSet<Pair<String, String>>()
    /** Revision IDs registered in any scope (test convenience). */
    val registered: Set<String> get() = registeredIn.map { it.first }.toSet()
    private val records = ArrayList<StoredRecord>() // insertion order
    val state = HashMap<String, SyncState>()
    val quarantineReasons = HashMap<String, String>()
    var markAckedCalls = 0
    private var gnssUploadEnabled = true

    override fun saveRun(run: RunInfo) { runs[run.runId] = run }
    override fun endRun(runId: String, endedAtMs: Long) { runs[runId] = runs.getValue(runId).copy(endedAtMs = endedAtMs) }
    override fun run(runId: String): RunInfo? = runs[runId]
    override fun saveSegment(segment: SegmentInfo) { segments[segment.segmentId] = segment }
    override fun saveProfileRevision(revision: ProfileRevision) { profiles[revision.profileRevisionId] = revision }
    override fun profileRevision(id: String): ProfileRevision? = profiles[id]
    override fun maxSequence(runId: String): Long = records.filter { it.runId == runId }.maxOfOrNull { it.sequence } ?: -1

    override fun append(records: List<StoredRecord>) {
        for (r in records) {
            require(this.records.none { it.recordId == r.recordId }) { "duplicate id" }
            require(this.records.none { it.runId == r.runId && it.sequence == r.sequence }) { "duplicate sequence" }
        }
        for (r in records) {
            this.records += r
            val withheld = !gnssUploadEnabled && r.kind == RecordKind.OBSERVATION && r.channel == ChannelKind.GNSS
            state[r.recordId] = if (r.eligibility == SyncEligibility.LOCAL_ONLY || withheld) SyncState.LOCAL_ONLY else SyncState.PENDING
        }
    }

    private fun sendable(r: StoredRecord, deviceId: String, vehicleId: String, scope: String): Boolean {
        if (state[r.recordId] != SyncState.PENDING) return false
        val run = runs[r.runId] ?: return false
        if (run.deviceId != deviceId || run.vehicleId != vehicleId) return false
        if (r.eligibility != SyncEligibility.SENDABLE) return false
        if (r.kind == RecordKind.OBSERVATION && (r.profileRevisionId to scope) !in registeredIn) return false
        return true
    }

    override fun nextBatchCandidates(
        maxRecords: Int, preferNewest: Boolean, deviceId: String, vehicleId: String, registrationScope: String,
    ): List<StoredRecord> {
        val eligible = records.filter { sendable(it, deviceId, vehicleId, registrationScope) }
        if (eligible.isEmpty()) return emptyList()
        val pick = if (preferNewest) eligible.maxBy { it.capturedAtMs } else eligible.minBy { it.capturedAtMs }
        val ofRun = eligible.filter { it.runId == pick.runId }.sortedBy { it.sequence }
        return if (preferNewest) ofRun.takeLast(maxRecords) else ofRun.take(maxRecords)
    }

    override fun setGnssUploadEnabled(enabled: Boolean): Int {
        gnssUploadEnabled = enabled
        if (enabled) return 0
        val ids = records.filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.GNSS && state[it.recordId] == SyncState.PENDING }
            .map { it.recordId }
        ids.forEach { state[it] = SyncState.LOCAL_ONLY }
        return ids.size
    }

    override fun isGnssUploadEnabled(): Boolean = gnssUploadEnabled

    override fun pendingSubset(recordIds: Collection<String>): Set<String> =
        recordIds.filter { state[it] == SyncState.PENDING }.toSet()

    override fun markAcked(recordIds: Collection<String>, ackedAtMs: Long) {
        markAckedCalls++
        recordIds.forEach { if (state[it] == SyncState.PENDING) state[it] = SyncState.ACKED }
    }

    override fun quarantine(recordIds: Collection<String>, reason: String, atMs: Long) {
        recordIds.forEach {
            if (state[it] == SyncState.PENDING) {
                state[it] = SyncState.QUARANTINED
                quarantineReasons[it] = reason
            }
        }
    }

    override fun markProfileRegistered(profileRevisionId: String, registrationScope: String, atMs: Long) {
        registeredIn += profileRevisionId to registrationScope
    }
    override fun isProfileRegistered(profileRevisionId: String, registrationScope: String): Boolean =
        (profileRevisionId to registrationScope) in registeredIn

    override fun unregisteredProfileRevisionsWithPending(
        deviceId: String, vehicleId: String, registrationScope: String,
    ): List<ProfileRevision> =
        records.asSequence()
            .filter { it.kind == RecordKind.OBSERVATION && state[it.recordId] == SyncState.PENDING }
            .filter { it.eligibility == SyncEligibility.SENDABLE }
            .filter { runs[it.runId]?.let { u -> u.deviceId == deviceId && u.vehicleId == vehicleId } == true }
            .mapNotNull { it.profileRevisionId }
            .distinct()
            .filter { (it to registrationScope) !in registeredIn }
            .mapNotNull { profiles[it] }
            .toList()

    override fun stats(): SpoolStats {
        val pending = records.filter { state[it.recordId] == SyncState.PENDING }
        return SpoolStats(
            pendingRecords = pending.size.toLong(),
            pendingBytes = pending.size * 100L,
            quarantinedRecords = records.count { state[it.recordId] == SyncState.QUARANTINED }.toLong(),
            oldestPendingAtMs = pending.minOfOrNull { it.capturedAtMs },
        )
    }

    override fun pendingByAssignment(): Map<Pair<String, String>, Long> =
        records.filter { state[it.recordId] == SyncState.PENDING && it.eligibility == SyncEligibility.SENDABLE }
            .mapNotNull { r -> runs[r.runId]?.let { u -> u.deviceId?.let { d -> u.vehicleId?.let { v -> d to v } } } }
            .groupingBy { it }.eachCount().mapValues { it.value.toLong() }

    override fun count(state: SyncState): Long = records.count { this.state[it.recordId] == state }.toLong()

    override fun purgeAcked(olderThanMs: Long, maxBytes: Long?): Int = 0

    override fun records(runId: String, limit: Int, afterSequence: Long): List<StoredRecord> =
        records.filter { it.runId == runId && it.sequence > afterSequence }.sortedBy { it.sequence }.take(limit)

    fun allRecords(): List<StoredRecord> = records.toList()
    fun stateOf(id: String): SyncState? = state[id]
    fun countOf(s: SyncState): Int = state.values.count { it == s }
}
