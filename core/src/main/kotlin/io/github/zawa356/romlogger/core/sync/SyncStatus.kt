package io.github.zawa356.romlogger.core.sync

import kotlinx.coroutines.flow.StateFlow

enum class SyncPhase { NOT_CONFIGURED, IDLE, SENDING, BACKOFF, AUTH_FAILED, INCOMPATIBLE, ERROR }

data class SyncStatus(
    val phase: SyncPhase,
    val lastAckAtMs: Long? = null,
    val lastError: String? = null,
    val nextAttemptAtMs: Long? = null,
    val quarantined: Long = 0,
)

/** Result of one sync cycle. */
enum class SyncCycleResult { NOTHING_TO_DO, PROGRESS, BACKING_OFF, BLOCKED }

/** Single sync responsibility (T03 implements `SyncEngine`). Callers must not run cycles concurrently. */
interface SyncRunner {
    val status: StateFlow<SyncStatus>
    fun runOnce(): SyncCycleResult

    /** The last cycle committed a full batch: more sendable records are probably waiting. */
    val lastBatchFull: Boolean get() = false

    /**
     * Another request reached the Server after an outage: do not wait out the delay that failed
     * connections have built up. True when something was waiting. Delays the Server asked for stay.
     */
    fun onServerReachableAgain(): Boolean = false
}
