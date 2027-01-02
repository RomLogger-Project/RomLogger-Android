package io.github.zawa356.romlogger.core.spool

import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncState

/**
 * Durable local original store (wire v1 §5). Owned by T02; consumed by T03 sync,
 * T06 service and the UI. Single implementation: SqliteSpool over [SqlDriver].
 *
 * Invariants:
 * - append() is durable when it returns (committed transaction).
 * - records are immutable; only their sync state changes.
 * - PENDING records are never deleted automatically; only ACKED ones are purged.
 * - (runId, sequence) is unique.
 * - State LOCAL_ONLY is final: it is given at append when eligibility is LOCAL_ONLY or, for a
 *   GNSS observation, while GNSS upload is OFF, and by [setGnssUploadEnabled]`(false)`.
 *   Nothing ever moves a record from LOCAL_ONLY back to PENDING (S3-D(1)).
 */
interface Spool {
    fun saveRun(run: RunInfo)
    fun endRun(runId: String, endedAtMs: Long)
    fun run(runId: String): RunInfo?
    fun saveSegment(segment: SegmentInfo)
    fun saveProfileRevision(revision: ProfileRevision)
    fun profileRevision(id: String): ProfileRevision?

    /** Highest stored sequence of a run, or -1. Used to resume after restart. */
    fun maxSequence(runId: String): Long

    /** Persist records atomically. Throws [SpoolWriteException] on failure. */
    fun append(records: List<StoredRecord>)

    /**
     * Next SENDABLE PENDING records of ONE run for a batch, in sequence order.
     * preferNewest=true picks the run/window holding the newest pending record,
     * false the oldest (callers alternate: anti-starvation, wire v1 CT-09).
     * Only runs whose stored assignment equals ([deviceId],[vehicleId]) are eligible
     * (no cross-device/vehicle sends; unassigned runs are held). Observations whose
     * profile revision is not registered in [registrationScope] are skipped.
     */
    fun nextBatchCandidates(
        maxRecords: Int, preferNewest: Boolean, deviceId: String, vehicleId: String, registrationScope: String,
    ): List<StoredRecord>

    /**
     * S3-D(1) device-local GNSS upload switch (default ON; the persisted value is applied at startup).
     * OFF: every PENDING GNSS observation becomes LOCAL_ONLY in one transaction and GNSS observations
     * appended afterwards are stored LOCAL_ONLY; returns how many were withheld. ON: only affects
     * later appends (never revives withheld records); returns 0. Events/gaps, IMU and ECU are untouched.
     */
    fun setGnssUploadEnabled(enabled: Boolean): Int
    fun isGnssUploadEnabled(): Boolean

    /** The subset of [recordIds] that is still PENDING (re-checked right before a send). */
    fun pendingSubset(recordIds: Collection<String>): Set<String>

    /** Mark exactly these IDs ACKED (after a verified committed response). */
    fun markAcked(recordIds: Collection<String>, ackedAtMs: Long)

    /** Move these IDs to the protected quarantine with a diagnostic reason. Never deletes. */
    fun quarantine(recordIds: Collection<String>, reason: String, atMs: Long)

    /**
     * Registration is recorded per [registrationScope] (server origin + device + vehicle,
     * see ConnectionScope.registrationKey): registering at one server/assignment says
     * nothing about another.
     */
    fun markProfileRegistered(profileRevisionId: String, registrationScope: String, atMs: Long)
    fun isProfileRegistered(profileRevisionId: String, registrationScope: String): Boolean
    /**
     * Profile revisions referenced by PENDING SENDABLE observations of runs assigned to
     * ([deviceId],[vehicleId]) and not yet registered in [registrationScope]. Revisions used
     * only by other assignments, unassigned runs or LOCAL_ONLY records are never returned.
     */
    fun unregisteredProfileRevisionsWithPending(deviceId: String, vehicleId: String, registrationScope: String): List<ProfileRevision>

    /** Read every few seconds while recording: its cost must not grow with the records stored, sent or not. */
    fun stats(): SpoolStats

    /** Records still to be sent, by the (device, vehicle) they were recorded under. */
    fun pendingByAssignment(): Map<Pair<String, String>, Long>

    /** Number of records in [state]; reads all of them for ACKED (tests and diagnosis, not for polling). */
    fun count(state: SyncState): Long

    /** Delete ACKED records older than [olderThanMs]; returns count. Never touches PENDING. */
    fun purgeAcked(olderThanMs: Long, maxBytes: Long?): Int

    /** Records of a run in sequence order (export/debug/tests). */
    fun records(runId: String, limit: Int = 1000, afterSequence: Long = -1): List<StoredRecord>
}

data class SpoolStats(
    val pendingRecords: Long,
    val pendingBytes: Long,
    val quarantinedRecords: Long,
    val oldestPendingAtMs: Long?,
)

class SpoolWriteException(message: String, cause: Throwable? = null) : Exception(message, cause)
