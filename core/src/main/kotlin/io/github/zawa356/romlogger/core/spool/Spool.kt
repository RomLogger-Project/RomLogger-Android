package io.github.zawa356.romlogger.core.spool

import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StoredRecord

/**
 * Durable local original store (wire v1 §5). Owned by T02; consumed by T03 sync,
 * T06 service and the UI. Single implementation: SqliteSpool over [SqlDriver].
 *
 * Invariants:
 * - append() is durable when it returns (committed transaction).
 * - records are immutable; only their sync state changes.
 * - PENDING records are never deleted automatically; only ACKED ones are purged.
 * - (runId, sequence) is unique.
 */
interface Spool {
    fun saveRun(run: RunInfo)
    fun endRun(runId: String, endedAtMs: Long)
    fun saveSegment(segment: SegmentInfo)
    fun saveProfileRevision(revision: ProfileRevision)
    fun profileRevision(id: String): ProfileRevision?

    /** Highest stored sequence of a run, or -1. Used to resume after restart. */
    fun maxSequence(runId: String): Long

    /** Persist records atomically. Throws [SpoolWriteException] on failure. */
    fun append(records: List<StoredRecord>)

    /**
     * Next sendable PENDING records of one run for a batch, mixing newest and oldest
     * (anti-starvation, wire v1 CT-09). Only records whose profile revision is
     * registered (see [isProfileRegistered]) are returned for observations.
     */
    fun nextBatchCandidates(maxRecords: Int, preferNewest: Boolean): List<StoredRecord>

    /** Mark exactly these IDs ACKED (after a verified committed response). */
    fun markAcked(recordIds: Collection<String>, ackedAtMs: Long)

    /** Move these IDs to the protected quarantine with a diagnostic reason. Never deletes. */
    fun quarantine(recordIds: Collection<String>, reason: String, atMs: Long)

    fun markProfileRegistered(profileRevisionId: String, atMs: Long)
    fun isProfileRegistered(profileRevisionId: String): Boolean
    /** Profile revisions referenced by PENDING observations but not registered yet. */
    fun unregisteredProfileRevisionsWithPending(): List<ProfileRevision>

    fun stats(): SpoolStats

    /** Delete ACKED records older than [olderThanMs]; returns count. Never touches PENDING. */
    fun purgeAcked(olderThanMs: Long, maxBytes: Long?): Int

    /** Records of a run in sequence order (export/debug/tests). */
    fun records(runId: String, limit: Int = 1000, afterSequence: Long = -1): List<StoredRecord>
}

data class SpoolStats(
    val pendingRecords: Long,
    val pendingBytes: Long,
    val ackedRecords: Long,
    val quarantinedRecords: Long,
    val localOnlyRecords: Long,
    val oldestPendingAtMs: Long?,
)

class SpoolWriteException(message: String, cause: Throwable? = null) : Exception(message, cause)
