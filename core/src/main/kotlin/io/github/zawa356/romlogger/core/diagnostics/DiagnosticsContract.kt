package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.vehicle.EcuLinkFailure
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.sync.SyncPhase

/**
 * S8 shared types (docs/progress/S8-contract.md; changes go through the integrator).
 * Everything here is an observation of existing state: building it never opens USB, asks for a
 * permission, sends anything to the ECU or starts/reconnects a run.
 */

/** Connection stages in the order a run passes them. */
enum class DiagStageId { USB_DETECTED, USB_PERMISSION, ADAPTER, DEFINITION, ECU_FIRST_RESPONSE, RECORDING, SYNC }

enum class DiagStatus {
    /** 未実施: not tried in the current attempt (never carried over from an earlier run). */
    NOT_RUN,
    /** 対象外: this stage does not apply (build without vehicle path, synthetic ECU, no Server registered...). */
    NOT_APPLICABLE,
    /** 待機: in progress or waiting for something that may still happen by itself. */
    WAITING,
    OK,
    FAILED,
}

/** Classified reasons. The name is also the code in the shared text: never put free text, IDs or addresses here. */
enum class DiagIssue {
    // USB
    USB_NO_DEVICE, USB_UNSUPPORTED_DEVICE, USB_PERMISSION_MISSING, USB_PERMISSION_PENDING, USB_PERMISSION_DENIED,
    // adapter
    ADAPTER_NOT_CHECKED, ADAPTER_CHECKING, ADAPTER_OPEN_FAILED, ADAPTER_SETTING_FAILED, ADAPTER_IDENTIFY_FAILED,
    ADAPTER_FIRMWARE_UNSUPPORTED, ADAPTER_VOLTAGE_OUT_OF_RANGE, ADAPTER_VOLTAGE_UNREADABLE,
    ADAPTER_BLUETOOTH_FAILED,
    // definition
    DEFINITION_MISSING, DEFINITION_SYNTHETIC_FOR_REAL_ECU, DEFINITION_REAL_FOR_SYNTHETIC_ECU, DEFINITION_ITEMS_UNREADABLE,
    // ECU
    ECU_CONNECTING, ECU_RECONNECTING, ECU_STANDBY, ECU_INIT_FAILED, ECU_NO_RESPONSE, ECU_NO_VALUE_YET, ECU_PLAN_REFUSED,
    ECU_LINK_REFUSED, ECU_LINK_ERROR, ECU_NOT_IN_PROFILE,
    // recording
    SAFETY_NOT_ACKNOWLEDGED, READY_TO_START, STARTING, WAITING_FIRST_RECORD, START_REFUSED, STORAGE_WRITE_FAILED,
    // sync (a sync problem never blocks local recording)
    SYNC_NOT_REGISTERED, SYNC_SENDING, SYNC_RETRY_WAIT, SYNC_AUTH_FAILED, SYNC_INCOMPATIBLE, SYNC_ERROR,
}

data class DiagStage(val id: DiagStageId, val status: DiagStatus, val issue: DiagIssue? = null)

/** [firstBlocked]: the first stage the user should look at; null when recording works (sync never hides that). */
data class ConnectionDiagnostics(val stages: List<DiagStage>, val firstBlocked: DiagStage?, val synthetic: Boolean) {
    fun stage(id: DiagStageId): DiagStage = stages.first { it.id == id }
}

/** NOT_USED: the chosen adapter is not a USB device (rc.7: Bluetooth). */
enum class UsbPresence { NONE, UNSUPPORTED_DEVICE, OPENPORT, NOT_USED }
enum class UsbPermissionFact { GRANTED, NOT_GRANTED, PENDING, DENIED }
/** NOT_NEEDED: OBD-II brings its own items (rc.7). */
enum class DefinitionFact { NONE, OWNER, SYNTHETIC, NOT_NEEDED }

/**
 * Passive facts of the vehicle path (app: VehicleFeature.diagnosticFacts()). Reading them only looks
 * at UsbManager.deviceList/hasPermission and in-memory state.
 */
data class VehicleDiagFacts(
    val syntheticEcu: Boolean,
    val usb: UsbPresence,
    val usbPermission: UsbPermissionFact,
    /**
     * Manual adapter check or the current run's open for the adapter attached now; null issue + [adapterAccepted]
     * false = not checked. Cleared on detach.
     */
    val adapterAccepted: Boolean,
    val adapterIssue: DiagIssue?,
    val definition: DefinitionFact,
    val safetyAcknowledged: Boolean,
    /** The most recent start attempt was refused before a run began (cleared by the next attempt). */
    val startRefused: Boolean,
    /** Reconnect in progress in the current link. */
    val reconnecting: Boolean,
    /** S10: an automatically started run keeps retrying (engine not started yet, low voltage while cranking). */
    val standingBy: Boolean = false,
    /** How the ECU link failed last in the current or the just ended run (counters only); null = it did not. */
    val lastEcuFailure: EcuLinkFailure? = null,
)

/** Everything the evaluator needs. [vehicle] null = build without the vehicle path. */
data class DiagnosticsInput(
    val loggerState: LoggerState,
    val writeFailed: Boolean,
    /** ECU source state of the current run; null when the run has no ECU source or nothing runs. */
    val ecuStatus: SourceStatus?,
    /** Classified from the ECU source detail (see [ecuIssueOf]); null when none. */
    val ecuIssue: DiagIssue?,
    /** At least one valid ECU value was received in the CURRENT run. */
    val ecuValueSeen: Boolean,
    /** At least one observation of the CURRENT run is stored in the database. */
    val anyObservationStored: Boolean,
    /** Null = nothing known yet. */
    val syncPhase: SyncPhase?,
    val serverRegistered: Boolean,
    val devicePending: Long?,
    val vehicle: VehicleDiagFacts?,
    /** True when any bound source of the current run is synthetic. */
    val synthetic: Boolean,
)

// ---------------------------------------------------------------- last run summary (S8-B)

/** Three-valued answer: UNKNOWN is shown as 不明, never as "no". */
enum class Tri { YES, NO, UNKNOWN }

enum class RunEnd {
    /** Stopped normally. */
    STOPPED,
    /** The run ended after a storage write failure. */
    WRITE_FAILURE,
    /** No end was stored (process death / power loss). */
    INTERRUPTED,
    /**
     * An end time is stored but the closing record is gone (deleted after ACK, or the storage failed so
     * badly that not even the failure could be recorded): normal stop and write failure cannot be told apart.
     */
    UNKNOWN,
}

/** Counts of ONE run by sync state, all record kinds. */
data class RunSyncCounts(
    val pending: Long,
    /** Acknowledged by the Server, including records already deleted here by the retention rule; null = unknown. */
    val acked: Long?,
    val quarantined: Long,
    val localOnly: Long,
)

data class ChannelSummary(
    val channel: ChannelKind,
    /** Stored observations of this source; null = unknown (part of the run was already purged after ACK). */
    val observations: Long?,
    /** Null when mixed/unknown. */
    val provenance: Provenance?,
    /** The source stopped delivering after it had been running in this run. */
    val disconnected: Tri,
    /** The source ended in an error/unavailable/denied state without ever running. */
    val neverRan: Tri,
)

/** How far the ECU link of one run got. */
enum class EcuReach {
    /** Never answered the init: adapter, power or K-line. */
    NOT_CONNECTED,
    /** Answered the init, but no value was stored. */
    CONNECTED_NO_VALUE,
    VALUES_STORED,
}

/** The latest finished run, rebuilt from the database (survives a restart). Counts belong to this run only. */
data class RunSummary(
    /** Internal key; never shown in full, never shared. */
    val runId: String,
    val end: RunEnd,
    /** Null = unknown (interrupted without records, clock moved backwards). For INTERRUPTED: up to the last record. */
    val durationMs: Long?,
    /** ECU, GNSS, IMU in this order; only sources that belonged to the run. */
    val channels: List<ChannelSummary>,
    /** Some requested values could not be read (欠測). */
    val valuesMissing: Tri,
    /** Observations dropped before storage (gap records). */
    val dropped: Tri,
    /** Null = unknown. */
    val droppedCount: Long?,
    val sync: RunSyncCounts,
    /** Part of the run was deleted locally after the Server acknowledged it. */
    val partlyPurged: Boolean,
    /** Null = the run had no ECU source, or unknown. */
    val ecuReach: EcuReach? = null,
    /** Classified ECU failures of the run in the order they first appeared (distinct). */
    val ecuIssues: List<DiagIssue> = emptyList(),
)

/** Result of looking for the last run. */
sealed interface LastRun {
    /** Nothing was recorded on this device yet. */
    data object None : LastRun
    /** Reading failed: shown as 不明. */
    data object Unavailable : LastRun
    data class Found(val summary: RunSummary) : LastRun
}
