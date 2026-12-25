package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession

/**
 * S8: connection stages from already observed facts (docs/progress/S8-contract.md). Pure: no I/O,
 * no memory of earlier results, so nothing of a finished run can make a stage OK.
 */
object ConnectionEvaluator {
    /** All stages in [DiagStageId] order plus the first one the user should look at. */
    fun evaluate(input: DiagnosticsInput): ConnectionDiagnostics {
        val stages = DiagStageId.entries.map { id ->
            when (id) {
                DiagStageId.USB_DETECTED -> usb(id, input)
                DiagStageId.USB_PERMISSION -> permission(id, input)
                DiagStageId.ADAPTER -> adapter(id, input)
                DiagStageId.DEFINITION -> definition(id, input)
                DiagStageId.ECU_FIRST_RESPONSE -> ecu(id, input)
                DiagStageId.RECORDING -> recording(id, input)
                DiagStageId.SYNC -> sync(id, input)
            }
        }
        return ConnectionDiagnostics(stages, firstBlocked(stages), input.synthetic || input.vehicle?.syntheticEcu == true)
    }

    /**
     * First stage that is stuck (failed or waiting); a stage that was merely not tried yet (adapter
     * check, ready to start) is named only when nothing is stuck, so it never hides the reason of a
     * refused start. ECU NOT_RUN only waits for the recording to start and is never the answer.
     */
    private fun firstBlocked(stages: List<DiagStage>): DiagStage? {
        val local = stages.filter { it.id != DiagStageId.SYNC }
        return local.firstOrNull { it.status == DiagStatus.FAILED || it.status == DiagStatus.WAITING }
            ?: local.firstOrNull { it.status == DiagStatus.NOT_RUN && it.id != DiagStageId.ECU_FIRST_RESPONSE }
            ?: stages.firstOrNull { it.id == DiagStageId.SYNC && it.status == DiagStatus.FAILED }
    }

    private fun running(i: DiagnosticsInput): Boolean =
        !i.writeFailed && (i.loggerState == LoggerState.STARTING || i.loggerState == LoggerState.LOGGING)

    /** The attached adapter can be used now (always true for the synthetic ECU). */
    private fun linkPresent(v: VehicleDiagFacts): Boolean =
        v.syntheticEcu || v.usb == UsbPresence.NOT_USED || (v.usb == UsbPresence.OPENPORT && v.usbPermission == UsbPermissionFact.GRANTED)

    /** The ECU is being read in the current run. */
    private fun ecuReading(i: DiagnosticsInput, v: VehicleDiagFacts): Boolean =
        running(i) && linkPresent(v) && i.ecuStatus == SourceStatus.RUNNING && i.ecuValueSeen && !v.reconnecting

    private fun usb(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle
        if (v == null || v.syntheticEcu) return DiagStage(id, DiagStatus.NOT_APPLICABLE)
        return when (v.usb) {
            UsbPresence.NOT_USED -> DiagStage(id, DiagStatus.NOT_APPLICABLE)
            UsbPresence.NONE -> DiagStage(id, DiagStatus.FAILED, DiagIssue.USB_NO_DEVICE)
            UsbPresence.UNSUPPORTED_DEVICE -> DiagStage(id, DiagStatus.FAILED, DiagIssue.USB_UNSUPPORTED_DEVICE)
            UsbPresence.OPENPORT -> DiagStage(id, DiagStatus.OK)
        }
    }

    private fun permission(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle
        if (v == null || v.syntheticEcu || v.usb == UsbPresence.NOT_USED) return DiagStage(id, DiagStatus.NOT_APPLICABLE)
        if (v.usb != UsbPresence.OPENPORT) return DiagStage(id, DiagStatus.NOT_RUN)
        return when (v.usbPermission) {
            UsbPermissionFact.GRANTED -> DiagStage(id, DiagStatus.OK)
            UsbPermissionFact.NOT_GRANTED -> DiagStage(id, DiagStatus.FAILED, DiagIssue.USB_PERMISSION_MISSING)
            UsbPermissionFact.PENDING -> DiagStage(id, DiagStatus.WAITING, DiagIssue.USB_PERMISSION_PENDING)
            UsbPermissionFact.DENIED -> DiagStage(id, DiagStatus.FAILED, DiagIssue.USB_PERMISSION_DENIED)
        }
    }

    private fun adapter(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle
        if (v == null || v.syntheticEcu) return DiagStage(id, DiagStatus.NOT_APPLICABLE)
        // A check of an adapter that is gone (or not permitted any more) proves nothing.
        if (!linkPresent(v)) return DiagStage(id, DiagStatus.NOT_RUN)
        val issue = v.adapterIssue
        val opening = running(i) && (i.ecuStatus == SourceStatus.CONNECTING || i.ecuStatus == SourceStatus.UNAVAILABLE)
        return when {
            ecuReading(i, v) -> DiagStage(id, DiagStatus.OK)
            issue == DiagIssue.ADAPTER_CHECKING -> DiagStage(id, DiagStatus.WAITING, issue)
            // S10: retried by itself while below the window (engine not running yet): not a failure. Too high is final.
            issue == DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE && running(i) && v.standingBy ->
                DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_STANDBY)
            issue != null && issue != DiagIssue.ADAPTER_NOT_CHECKED -> DiagStage(id, DiagStatus.FAILED, issue)
            v.adapterAccepted -> DiagStage(id, DiagStatus.OK)
            opening -> DiagStage(id, DiagStatus.WAITING, DiagIssue.ADAPTER_CHECKING)
            else -> DiagStage(id, DiagStatus.NOT_RUN, DiagIssue.ADAPTER_NOT_CHECKED)
        }
    }

    private fun definition(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle ?: return DiagStage(id, DiagStatus.NOT_APPLICABLE)
        return when (v.definition) {
            DefinitionFact.NOT_NEEDED -> DiagStage(id, DiagStatus.NOT_APPLICABLE)
            DefinitionFact.NONE -> DiagStage(id, DiagStatus.FAILED, DiagIssue.DEFINITION_MISSING)
            DefinitionFact.OWNER ->
                if (v.syntheticEcu) DiagStage(id, DiagStatus.FAILED, DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU)
                else DiagStage(id, DiagStatus.OK)
            DefinitionFact.SYNTHETIC ->
                if (v.syntheticEcu) DiagStage(id, DiagStatus.OK)
                else DiagStage(id, DiagStatus.FAILED, DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU)
        }
    }

    private fun ecu(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle ?: return DiagStage(id, DiagStatus.NOT_APPLICABLE)
        if (!running(i)) return DiagStage(id, DiagStatus.NOT_RUN)
        val failed = DiagStage(id, DiagStatus.FAILED, i.ecuIssue ?: DiagIssue.ECU_LINK_ERROR)
        if (v.standingBy && (i.ecuStatus == SourceStatus.CONNECTING || i.ecuStatus == SourceStatus.UNAVAILABLE ||
                i.ecuStatus == SourceStatus.ERROR)) return DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_STANDBY)
        return when (i.ecuStatus) {
            // While STARTING the session has not published its sources yet: not known, not "no ECU".
            null ->
                if (i.loggerState == LoggerState.STARTING) DiagStage(id, DiagStatus.NOT_RUN)
                else DiagStage(id, DiagStatus.NOT_APPLICABLE, DiagIssue.ECU_NOT_IN_PROFILE)
            SourceStatus.RUNNING -> when {
                // Detached a moment ago: the source has not noticed yet.
                !linkPresent(v) -> failed
                ecuReading(i, v) -> DiagStage(id, DiagStatus.OK)
                v.reconnecting -> DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_RECONNECTING)
                else -> DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_NO_VALUE_YET)
            }
            SourceStatus.CONNECTING -> DiagStage(id, DiagStatus.WAITING,
                if (v.reconnecting || i.ecuValueSeen) DiagIssue.ECU_RECONNECTING else DiagIssue.ECU_CONNECTING)
            SourceStatus.UNAVAILABLE -> DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_RECONNECTING)
            // IDLE inside a run: not started yet, or stopped after it had been reading (failed remote switch).
            SourceStatus.IDLE ->
                if (i.ecuValueSeen) failed else DiagStage(id, DiagStatus.WAITING, DiagIssue.ECU_CONNECTING)
            // The source retries these by itself; a spent reconnect budget arrives as ECU_LINK_REFUSED.
            SourceStatus.ERROR ->
                if (linkPresent(v) && (i.ecuIssue == DiagIssue.ECU_INIT_FAILED || i.ecuIssue == DiagIssue.ECU_NO_RESPONSE))
                    DiagStage(id, DiagStatus.WAITING, i.ecuIssue)
                else failed
            SourceStatus.PERMISSION_DENIED, SourceStatus.UNSUPPORTED -> failed
        }
    }

    private fun recording(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        val v = i.vehicle
        if (running(i)) {
            return when {
                i.loggerState == LoggerState.STARTING -> DiagStage(id, DiagStatus.WAITING, DiagIssue.STARTING)
                i.anyObservationStored -> DiagStage(id, DiagStatus.OK)
                else -> DiagStage(id, DiagStatus.WAITING, DiagIssue.WAITING_FIRST_RECORD)
            }
        }
        return when {
            // Newer than a storage failure still shown from the run before it (the next attempt clears it).
            v?.startRefused == true -> DiagStage(id, DiagStatus.FAILED, DiagIssue.START_REFUSED)
            i.writeFailed || i.loggerState == LoggerState.ERROR -> DiagStage(id, DiagStatus.FAILED, DiagIssue.STORAGE_WRITE_FAILED)
            // The acknowledgement is only required for the real vehicle.
            v != null && !v.syntheticEcu && !v.safetyAcknowledged ->
                DiagStage(id, DiagStatus.FAILED, DiagIssue.SAFETY_NOT_ACKNOWLEDGED)
            else -> DiagStage(id, DiagStatus.NOT_RUN, DiagIssue.READY_TO_START)
        }
    }

    private fun sync(id: DiagStageId, i: DiagnosticsInput): DiagStage {
        if (!i.serverRegistered) return DiagStage(id, DiagStatus.NOT_APPLICABLE, DiagIssue.SYNC_NOT_REGISTERED)
        return when (i.syncPhase) {
            // Registered, but no cycle has run since then in this process.
            null, SyncPhase.NOT_CONFIGURED -> DiagStage(id, DiagStatus.NOT_RUN)
            SyncPhase.IDLE -> when (i.devicePending) {
                null -> DiagStage(id, DiagStatus.WAITING)
                0L -> DiagStage(id, DiagStatus.OK)
                else -> DiagStage(id, DiagStatus.WAITING, DiagIssue.SYNC_SENDING)
            }
            SyncPhase.SENDING -> DiagStage(id, DiagStatus.WAITING, DiagIssue.SYNC_SENDING)
            SyncPhase.BACKOFF -> DiagStage(id, DiagStatus.WAITING, DiagIssue.SYNC_RETRY_WAIT)
            SyncPhase.AUTH_FAILED -> DiagStage(id, DiagStatus.FAILED, DiagIssue.SYNC_AUTH_FAILED)
            SyncPhase.INCOMPATIBLE -> DiagStage(id, DiagStatus.FAILED, DiagIssue.SYNC_INCOMPATIBLE)
            SyncPhase.ERROR -> DiagStage(id, DiagStatus.FAILED, DiagIssue.SYNC_ERROR)
        }
    }
}

/**
 * Classifies the ECU source state. The ERROR detail goes through [EcuReadinessReasons.forError] (one
 * place knows the source's strings); the detail itself never leaves this function.
 */
fun ecuIssueOf(status: SourceStatus?, detail: String?): DiagIssue? = when (status) {
    null, SourceStatus.IDLE, SourceStatus.RUNNING -> null
    SourceStatus.CONNECTING -> DiagIssue.ECU_CONNECTING
    // The source keeps retrying within the run's reconnect budget.
    SourceStatus.UNAVAILABLE -> DiagIssue.ECU_RECONNECTING
    SourceStatus.PERMISSION_DENIED, SourceStatus.UNSUPPORTED -> DiagIssue.ECU_LINK_ERROR
    SourceStatus.ERROR -> when (EcuReadinessReasons.forError(detail)) {
        EcuReadinessReasons.LINK_REFUSED -> DiagIssue.ECU_LINK_REFUSED
        EcuReadinessReasons.INIT_FAILED -> DiagIssue.ECU_INIT_FAILED
        EcuReadinessReasons.PLAN_REFUSED -> DiagIssue.ECU_PLAN_REFUSED
        EcuReadinessReasons.NO_RESPONSE -> DiagIssue.ECU_NO_RESPONSE
        // Lost while polling: retried like the other two. The Server reason code stays as it is.
        else -> if (detail.orEmpty().startsWith("ECU polling failed")) DiagIssue.ECU_NO_RESPONSE else DiagIssue.ECU_LINK_ERROR
    }
}

/** What an identified adapter lacks for the vehicle path; null = accepted. Same rules as the open path. */
fun adapterIssueOfIdentity(firmware: String?, millivolts: Int?): DiagIssue? = when {
    !FieldVehicleLimits.isAcceptedFirmware(firmware) -> DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED
    millivolts == null -> DiagIssue.ADAPTER_VOLTAGE_UNREADABLE
    !FieldVehicleLimits.isVehicleVoltage(millivolts) -> DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE
    else -> null
}

/**
 * Classifies a failed run open from the link factory's `lastFailedStep`/`lastFirmware`. Null = the
 * failure says nothing about the adapter (authorization ended, reconnect budget spent, hand-over),
 * so an earlier result of the same run stays. [safetyRefused]: the open threw a final safety refusal.
 */
fun adapterIssueOfOpenFailure(safetyRefused: Boolean, failedStep: String?, firmware: String?): DiagIssue? = when {
    failedStep == "authorization" || failedStep == "link_handover" || failedStep == "open:field_authorization" -> null
    // The firmware refusal has no step of its own; it is final, so [firmware] is from this open.
    safetyRefused && firmware != null && !FieldVehicleLimits.isAcceptedFirmware(firmware) -> DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED
    failedStep == "open:vbatt_unreadable" -> DiagIssue.ADAPTER_VOLTAGE_UNREADABLE
    failedStep == "open:vbatt_out_of_vehicle_range" -> DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE
    failedStep == OpenPortSession.SETTINGS_STEP -> DiagIssue.ADAPTER_SETTING_FAILED
    safetyRefused -> null
    failedStep != null && failedStep.startsWith("identify:") -> DiagIssue.ADAPTER_IDENTIFY_FAILED
    else -> DiagIssue.ADAPTER_OPEN_FAILED
}
