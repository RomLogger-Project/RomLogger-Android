package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.spool.Spool
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * S3-D(1) device-local "send GNSS to the Server" switch (default ON, never changed by the Server).
 * docs/design/s3-d-gnss-upload-toggle.md D-2.
 *
 * - [request] (UI thread, at the tap) changes [enabled] at once; from then on no batch that
 *   passes the send check carries a GNSS observation.
 * - [commit] (IO, callers serialize in tap order) persists the value and applies it to the spool
 *   (OFF: pending GNSS -> LOCAL_ONLY). It waits for a send that is already in flight, so the ACK of
 *   that send is applied first and local state stays consistent with the Server.
 * - [withSendPermit] is used by SyncEngine around "re-check + post + apply response".
 *
 * Residual: one request already on the wire at the tap can still deliver GNSS (it cannot be
 * recalled); it is then ACKED as usual. Nothing that starts after the tap carries GNSS.
 */
class GnssUploadGate(
    initial: Boolean,
    /**
     * Resolved lazily so that building the gate (e.g. for the UI on the main thread) never opens
     * the database. Startup withholding of a persisted OFF is the spool owner's job (AppGraph).
     */
    spoolProvider: () -> Spool,
    /** Durable write of the setting (SharedPreferences.commit); false = not persisted. */
    private val persist: (Boolean) -> Boolean = { true },
) {
    /** Core/tests: also withholds leftovers when OFF is persisted (process killed between save and spool update). */
    constructor(initial: Boolean, spool: Spool, persist: (Boolean) -> Boolean = { true }) :
        this(initial, { spool }, persist) {
        if (!initial && spool.isGnssUploadEnabled()) spool.setGnssUploadEnabled(false)
    }

    private val spool: Spool by lazy(spoolProvider)
    /** Sends share it (new records and the backlog go out side by side); a change of the switch waits for all of them. */
    private val lock = ReentrantReadWriteLock(true)
    private val _enabled = MutableStateFlow(initial)
    /** Value the user chose last (shown in the UI, used by the send check). */
    val enabled: StateFlow<Boolean> = _enabled
    private val unapplied = AtomicInteger(0)
    private val _committing = MutableStateFlow(false)
    /** True while a requested change is not yet applied (waiting for an in-flight send). */
    val committing: StateFlow<Boolean> = _committing
    private val _failed = MutableStateFlow(false)
    /** The last commit could not persist the setting or update the spool (shown in the UI). */
    val failed: StateFlow<Boolean> = _failed

    fun request(enabled: Boolean) {
        _enabled.value = enabled
        _committing.value = unapplied.incrementAndGet() > 0
    }

    /** Blocking. Applies [enabled] even if persisting fails (fail closed for OFF). */
    fun commit(enabled: Boolean): CommitResult = try {
        lock.write {
            val persisted = try { persist(enabled) } catch (e: Exception) { false }
            _failed.value = true
            CommitResult(persisted, spool.setGnssUploadEnabled(enabled)).also { _failed.value = !persisted }
        }
    } finally {
        _committing.value = unapplied.updateAndGet { maxOf(0, it - 1) } > 0
    }

    /** GNSS observations may be sent now (requested and applied ON). */
    fun allowsGnss(): Boolean = _enabled.value && spool.isGnssUploadEnabled()

    fun <T> withSendPermit(block: (gnssAllowed: Boolean) -> T): T = lock.read { block(allowsGnss()) }

    /**
     * Issue #31(2): an OFF was tapped but its [commit] has not reached the spool yet, so pending
     * GNSS still fills the candidate batches and holds back IMU/ECU. Called by the sender (holding
     * no send in flight) to withhold pending GNSS now instead of waiting. Same spool transition the
     * commit makes (idempotent; persisting stays with [commit]); does nothing once ON is requested.
     * Returns true when the spool changed (the sender then rebuilds its batch).
     */
    fun applyRequestedOff(): Boolean = lock.write {
        if (_enabled.value || !spool.isGnssUploadEnabled()) return@write false
        try { spool.setGnssUploadEnabled(false); true } catch (e: Exception) { false }
    }

    /** [withheld]: pending GNSS observations moved to LOCAL_ONLY by this commit (count only). */
    data class CommitResult(val persisted: Boolean, val withheld: Int)
}
