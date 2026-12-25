package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S8 connection stages (docs/progress/S8-contract.md); every input is synthetic. */
class ConnectionEvaluatorTest {
    private val ready = VehicleDiagFacts(
        syntheticEcu = false, usb = UsbPresence.OPENPORT, usbPermission = UsbPermissionFact.GRANTED,
        adapterAccepted = true, adapterIssue = null, definition = DefinitionFact.OWNER,
        safetyAcknowledged = true, startRefused = false, reconnecting = false)
    private val syntheticEcu = ready.copy(syntheticEcu = true, usb = UsbPresence.NONE, usbPermission = UsbPermissionFact.NOT_GRANTED,
        adapterAccepted = false, definition = DefinitionFact.SYNTHETIC, safetyAcknowledged = false)

    private val idle = DiagnosticsInput(
        loggerState = LoggerState.STOPPED, writeFailed = false, ecuStatus = null, ecuIssue = null, ecuValueSeen = false,
        anyObservationStored = false, syncPhase = null, serverRegistered = false, devicePending = null,
        vehicle = ready, synthetic = false)
    private val recording = idle.copy(loggerState = LoggerState.LOGGING, ecuStatus = SourceStatus.RUNNING,
        ecuValueSeen = true, anyObservationStored = true)

    private fun DiagnosticsInput.check(id: DiagStageId, status: DiagStatus, issue: DiagIssue? = null) =
        assertEquals(DiagStage(id, status, issue), ConnectionEvaluator.evaluate(this).stage(id))

    private fun DiagnosticsInput.blocked(): DiagStage? = ConnectionEvaluator.evaluate(this).firstBlocked
    private fun DiagnosticsInput.blockedIssue(): DiagIssue? = blocked()?.issue
    private fun DiagnosticsInput.vehicle(f: VehicleDiagFacts.() -> VehicleDiagFacts) = copy(vehicle = vehicle!!.f())

    /** S10: an automatic run waiting for the engine is waiting, not failed; a manual or finished one is unchanged. */
    @Test fun standbyOfAnAutomaticRunIsWaitingNotFailed() {
        val lowVoltage = recording.copy(ecuStatus = SourceStatus.UNAVAILABLE, ecuValueSeen = false, ecuIssue = DiagIssue.ECU_RECONNECTING)
            .vehicle { copy(adapterAccepted = false, adapterIssue = DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE) }
        val standby = lowVoltage.vehicle { copy(standingBy = true) }
        standby.check(DiagStageId.ADAPTER, DiagStatus.WAITING, DiagIssue.ECU_STANDBY)
        standby.check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.WAITING, DiagIssue.ECU_STANDBY)
        lowVoltage.check(DiagStageId.ADAPTER, DiagStatus.FAILED, DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE)
        standby.copy(loggerState = LoggerState.STOPPED).check(DiagStageId.ADAPTER, DiagStatus.FAILED, DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE)
        // Another adapter fault keeps its own reason.
        standby.vehicle { copy(adapterIssue = DiagIssue.ADAPTER_IDENTIFY_FAILED) }.check(DiagStageId.ADAPTER, DiagStatus.FAILED, DiagIssue.ADAPTER_IDENTIFY_FAILED)
        // Unplugged: the USB stage names it.
        standby.vehicle { copy(usb = UsbPresence.NONE) }.check(DiagStageId.USB_DETECTED, DiagStatus.FAILED, DiagIssue.USB_NO_DEVICE)
    }

    /** rc.7: a Bluetooth OBD adapter has no USB stages and no definition XML. */
    @Test fun bluetoothObdNeedsNeitherUsbNorADefinition() {
        val bt = recording.vehicle { copy(usb = UsbPresence.NOT_USED, usbPermission = UsbPermissionFact.NOT_GRANTED, definition = DefinitionFact.NOT_NEEDED) }
        bt.check(DiagStageId.USB_DETECTED, DiagStatus.NOT_APPLICABLE)
        bt.check(DiagStageId.USB_PERMISSION, DiagStatus.NOT_APPLICABLE)
        bt.check(DiagStageId.DEFINITION, DiagStatus.NOT_APPLICABLE)
        bt.check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.OK)
        assertNull(bt.blocked())
        bt.copy(ecuStatus = SourceStatus.UNAVAILABLE, ecuValueSeen = false).vehicle { copy(adapterAccepted = false, adapterIssue = DiagIssue.ADAPTER_BLUETOOTH_FAILED) }
            .check(DiagStageId.ADAPTER, DiagStatus.FAILED, DiagIssue.ADAPTER_BLUETOOTH_FAILED)
    }

    // ---- every combination ---------------------------------------------------------------

    @Test fun invariantsHoldForEveryCombination() {
        val vehicles = buildList<VehicleDiagFacts?> {
            add(null)
            for (syn in listOf(false, true)) for (usb in UsbPresence.entries) for (perm in UsbPermissionFact.entries)
                for (adapter in listOf(false to null, true to null, false to DiagIssue.ADAPTER_OPEN_FAILED))
                    for (refused in listOf(false, true)) for (ack in listOf(false, true)) for (rec in listOf(false, true))
                        add(VehicleDiagFacts(syn, usb, perm, adapter.first, adapter.second,
                            if (syn) DefinitionFact.SYNTHETIC else DefinitionFact.OWNER, ack, refused, rec))
        }
        val statuses = listOf<SourceStatus?>(null) + SourceStatus.entries
        for (v in vehicles) for (st in LoggerState.entries) for (wf in listOf(false, true)) for (es in statuses)
            for (seen in listOf(false, true)) for (stored in listOf(false, true)) {
                val i = idle.copy(loggerState = st, writeFailed = wf, ecuStatus = es, ecuIssue = ecuIssueOf(es, null),
                    ecuValueSeen = seen, anyObservationStored = stored, vehicle = v)
                val d = ConnectionEvaluator.evaluate(i)
                assertEquals(DiagStageId.entries.toList(), d.stages.map { it.id })
                val ecu = d.stage(DiagStageId.ECU_FIRST_RESPONSE)
                val rec = d.stage(DiagStageId.RECORDING)
                val adapter = d.stage(DiagStageId.ADAPTER)
                val running = !wf && (st == LoggerState.LOGGING || st == LoggerState.STARTING)
                assertEquals(st == LoggerState.LOGGING && !wf && stored, rec.status == DiagStatus.OK, "$i")
                if (ecu.status == DiagStatus.OK) {
                    assertTrue(running && seen && es == SourceStatus.RUNNING && !v!!.reconnecting, "$i")
                    assertTrue(adapter.status == DiagStatus.OK || adapter.status == DiagStatus.NOT_APPLICABLE, "$i")
                }
                if (v != null && !v.syntheticEcu && v.usb != UsbPresence.NOT_USED && (v.usb != UsbPresence.OPENPORT || v.usbPermission != UsbPermissionFact.GRANTED)) {
                    assertEquals(DiagStatus.NOT_RUN, adapter.status, "$i")
                    assertNotEquals(DiagStatus.OK, ecu.status, "$i")
                }
                // Nothing to look at only while recording; the ECU's plain "not started yet" is never the blocker.
                if (d.firstBlocked == null) assertEquals(DiagStatus.OK, rec.status, "$i")
                else assertTrue(d.firstBlocked!!.issue != null, "blocker without a reason: $i")
                if (!running) assertTrue(d.stages.none { it.status == DiagStatus.OK && it.id >= DiagStageId.ECU_FIRST_RESPONSE }, "$i")
            }
    }

    // ---- before a start ------------------------------------------------------------------

    @Test fun preparationIsReportedInOrder() {
        var i = idle.copy(loggerState = LoggerState.NOT_STARTED, vehicle = ready.copy(usb = UsbPresence.NONE,
            usbPermission = UsbPermissionFact.NOT_GRANTED, adapterAccepted = false, definition = DefinitionFact.NONE, safetyAcknowledged = false))
        assertEquals(DiagIssue.USB_NO_DEVICE, i.blockedIssue())
        i.check(DiagStageId.USB_PERMISSION, DiagStatus.NOT_RUN)
        i.check(DiagStageId.ADAPTER, DiagStatus.NOT_RUN)
        assertEquals(DiagIssue.USB_UNSUPPORTED_DEVICE, i.vehicle { copy(usb = UsbPresence.UNSUPPORTED_DEVICE) }.blockedIssue())
        i = i.vehicle { copy(usb = UsbPresence.OPENPORT) }
        i.check(DiagStageId.USB_PERMISSION, DiagStatus.FAILED, DiagIssue.USB_PERMISSION_MISSING)
        i.vehicle { copy(usbPermission = UsbPermissionFact.PENDING) }
            .check(DiagStageId.USB_PERMISSION, DiagStatus.WAITING, DiagIssue.USB_PERMISSION_PENDING)
        i.vehicle { copy(usbPermission = UsbPermissionFact.DENIED) }
            .check(DiagStageId.USB_PERMISSION, DiagStatus.FAILED, DiagIssue.USB_PERMISSION_DENIED)
        i = i.vehicle { copy(usbPermission = UsbPermissionFact.GRANTED) }
        // An adapter that was not checked yet never hides something that really failed.
        i.check(DiagStageId.ADAPTER, DiagStatus.NOT_RUN, DiagIssue.ADAPTER_NOT_CHECKED)
        assertEquals(DiagIssue.DEFINITION_MISSING, i.blockedIssue())
        val prepared = i.vehicle { copy(definition = DefinitionFact.OWNER, safetyAcknowledged = true) }
        assertEquals(DiagIssue.ADAPTER_NOT_CHECKED, prepared.blockedIssue())
        assertEquals(DiagIssue.START_REFUSED, prepared.vehicle { copy(startRefused = true) }.blockedIssue())
        i.vehicle { copy(adapterIssue = DiagIssue.ADAPTER_CHECKING) }
            .check(DiagStageId.ADAPTER, DiagStatus.WAITING, DiagIssue.ADAPTER_CHECKING)
        i.vehicle { copy(adapterIssue = DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE) }
            .check(DiagStageId.ADAPTER, DiagStatus.FAILED, DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE)
        i = i.vehicle { copy(adapterAccepted = true) }
        assertEquals(DiagIssue.DEFINITION_MISSING, i.blockedIssue())
        assertEquals(DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU, i.vehicle { copy(definition = DefinitionFact.SYNTHETIC) }.blockedIssue())
        i = i.vehicle { copy(definition = DefinitionFact.OWNER) }
        assertEquals(DiagStage(DiagStageId.RECORDING, DiagStatus.FAILED, DiagIssue.SAFETY_NOT_ACKNOWLEDGED), i.blocked())
        i = i.vehicle { copy(safetyAcknowledged = true) }
        assertEquals(DiagStage(DiagStageId.RECORDING, DiagStatus.NOT_RUN, DiagIssue.READY_TO_START), i.blocked())
    }

    @Test fun refusedStartIsShownUnlessAnEarlierStageExplainsIt() {
        val refused = idle.vehicle { copy(startRefused = true) }
        refused.check(DiagStageId.RECORDING, DiagStatus.FAILED, DiagIssue.START_REFUSED)
        refused.check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.NOT_RUN)
        assertEquals(DiagIssue.START_REFUSED, refused.blockedIssue())
        val noDefinition = refused.vehicle { copy(definition = DefinitionFact.NONE) }
        assertEquals(DiagIssue.DEFINITION_MISSING, noDefinition.blockedIssue())
        noDefinition.check(DiagStageId.RECORDING, DiagStatus.FAILED, DiagIssue.START_REFUSED)
        // Refused after an earlier run ended with a storage failure: the refusal is the newer fact.
        assertEquals(DiagIssue.START_REFUSED, refused.copy(loggerState = LoggerState.ERROR, writeFailed = true).blockedIssue())
        // The next run has begun: the old refusal says nothing about it.
        assertNull(recording.vehicle { copy(startRefused = true) }.blocked())
    }

    @Test fun finishedRunNeverMakesAStageOk() {
        for (st in listOf(LoggerState.STOPPED, LoggerState.ERROR)) {
            val i = recording.copy(loggerState = st, writeFailed = st == LoggerState.ERROR)
            i.check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.NOT_RUN)
            assertNotEquals(DiagStatus.OK, ConnectionEvaluator.evaluate(i).stage(DiagStageId.RECORDING).status)
            // An ECU that was read in that run does not stand in for an adapter check.
            i.vehicle { copy(adapterAccepted = false) }.check(DiagStageId.ADAPTER, DiagStatus.NOT_RUN, DiagIssue.ADAPTER_NOT_CHECKED)
        }
    }

    // ---- during a run --------------------------------------------------------------------

    @Test fun workingRunHasNoBlocker() {
        val d = ConnectionEvaluator.evaluate(recording.vehicle { copy(adapterAccepted = false) }) // never checked by hand
        assertNull(d.firstBlocked)
        assertTrue(d.stages.filter { it.id != DiagStageId.SYNC }.all { it.status == DiagStatus.OK }, "${d.stages}")
    }

    @Test fun startSequence() {
        val starting = idle.copy(loggerState = LoggerState.STARTING)
        assertEquals(DiagStage(DiagStageId.RECORDING, DiagStatus.WAITING, DiagIssue.STARTING), starting.blocked())
        val connecting = idle.copy(loggerState = LoggerState.LOGGING, ecuStatus = SourceStatus.CONNECTING, ecuIssue = DiagIssue.ECU_CONNECTING)
        connecting.vehicle { copy(adapterAccepted = false) }.check(DiagStageId.ADAPTER, DiagStatus.WAITING, DiagIssue.ADAPTER_CHECKING)
        assertEquals(DiagIssue.ECU_CONNECTING, connecting.blockedIssue())
        connecting.check(DiagStageId.RECORDING, DiagStatus.WAITING, DiagIssue.WAITING_FIRST_RECORD)
        assertEquals(DiagIssue.ECU_NO_VALUE_YET, connecting.copy(ecuStatus = SourceStatus.RUNNING, ecuIssue = null).blockedIssue())
    }

    @Test fun ecuFailureDoesNotHideStoredSensorData() {
        val i = recording.copy(ecuStatus = SourceStatus.ERROR, ecuIssue = DiagIssue.ECU_INIT_FAILED, ecuValueSeen = false)
        i.check(DiagStageId.RECORDING, DiagStatus.OK)
        assertEquals(DiagStage(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.WAITING, DiagIssue.ECU_INIT_FAILED), i.blocked())
        // The value of earlier in this run does not keep the stage OK.
        assertEquals(DiagIssue.ECU_NO_RESPONSE, i.copy(ecuValueSeen = true, ecuIssue = DiagIssue.ECU_NO_RESPONSE).blockedIssue())
        i.copy(ecuIssue = null).check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.FAILED, DiagIssue.ECU_LINK_ERROR)
        // Retried by the source = waiting; budget spent = failed.
        i.copy(ecuIssue = DiagIssue.ECU_NO_RESPONSE).check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.WAITING, DiagIssue.ECU_NO_RESPONSE)
        i.copy(ecuIssue = DiagIssue.ECU_LINK_REFUSED).check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.FAILED, DiagIssue.ECU_LINK_REFUSED)
    }

    @Test fun reconnectIsWaiting() {
        for (s in listOf(SourceStatus.CONNECTING, SourceStatus.UNAVAILABLE)) {
            recording.copy(ecuStatus = s).vehicle { copy(reconnecting = true) }
                .check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.WAITING, DiagIssue.ECU_RECONNECTING)
        }
        val openFails = recording.copy(ecuStatus = SourceStatus.UNAVAILABLE, ecuValueSeen = false)
            .vehicle { copy(adapterAccepted = false, adapterIssue = DiagIssue.ADAPTER_OPEN_FAILED) }
        assertEquals(DiagIssue.ADAPTER_OPEN_FAILED, openFails.blockedIssue())
    }

    @Test fun detachDuringARun() {
        val v: VehicleDiagFacts.() -> VehicleDiagFacts = { copy(usb = UsbPresence.NONE, usbPermission = UsbPermissionFact.NOT_GRANTED) }
        // The source may still say RUNNING for a moment, and a stale adapter result may still be there.
        for (i in listOf(recording, recording.copy(ecuStatus = SourceStatus.ERROR, ecuIssue = DiagIssue.ECU_LINK_REFUSED))) {
            val gone = i.vehicle(v)
            assertEquals(DiagIssue.USB_NO_DEVICE, gone.blockedIssue())
            gone.check(DiagStageId.ADAPTER, DiagStatus.NOT_RUN)
            gone.check(DiagStageId.RECORDING, DiagStatus.OK)
            assertEquals(DiagStatus.FAILED, ConnectionEvaluator.evaluate(gone).stage(DiagStageId.ECU_FIRST_RESPONSE).status)
        }
    }

    @Test fun ecuStoppedByAFailedRemoteSwitchIsAFailure() {
        recording.copy(ecuStatus = SourceStatus.IDLE).check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.FAILED, DiagIssue.ECU_LINK_ERROR)
    }

    @Test fun runWithoutEcuItems() {
        val i = recording.copy(ecuStatus = null, ecuValueSeen = false)
        i.check(DiagStageId.ECU_FIRST_RESPONSE, DiagStatus.NOT_APPLICABLE, DiagIssue.ECU_NOT_IN_PROFILE)
        assertNull(i.blocked())
    }

    @Test fun storageFailureWinsOverARunningState() {
        for (st in listOf(LoggerState.LOGGING, LoggerState.ERROR)) {
            val i = recording.copy(loggerState = st, writeFailed = true)
            assertEquals(DiagStage(DiagStageId.RECORDING, DiagStatus.FAILED, DiagIssue.STORAGE_WRITE_FAILED), i.blocked())
        }
    }

    // ---- synthetic ECU / no vehicle path ---------------------------------------------------

    @Test fun syntheticEcuNeedsNoUsbAndNoAcknowledgement() {
        val i = idle.copy(vehicle = syntheticEcu)
        for (id in listOf(DiagStageId.USB_DETECTED, DiagStageId.USB_PERMISSION, DiagStageId.ADAPTER)) i.check(id, DiagStatus.NOT_APPLICABLE)
        assertEquals(DiagIssue.READY_TO_START, i.blockedIssue())
        assertTrue(ConnectionEvaluator.evaluate(i).synthetic)
        assertNull(recording.copy(vehicle = syntheticEcu, synthetic = true).blocked())
        assertEquals(DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU, i.vehicle { copy(definition = DefinitionFact.OWNER) }.blockedIssue())
    }

    @Test fun buildWithoutVehiclePath() {
        val d = ConnectionEvaluator.evaluate(recording.copy(vehicle = null))
        assertTrue(d.stages.take(5).all { it.status == DiagStatus.NOT_APPLICABLE })
        assertNull(d.firstBlocked)
        assertEquals(DiagIssue.READY_TO_START, idle.copy(vehicle = null).blockedIssue())
    }

    // ---- sync ----------------------------------------------------------------------------

    @Test fun syncStages() {
        fun sync(phase: SyncPhase?, pending: Long? = 0, registered: Boolean = true) =
            recording.copy(syncPhase = phase, devicePending = pending, serverRegistered = registered)
        for (p in listOf(null) + SyncPhase.entries) {
            val i = sync(p, registered = false)
            i.check(DiagStageId.SYNC, DiagStatus.NOT_APPLICABLE, DiagIssue.SYNC_NOT_REGISTERED)
            assertNull(i.blocked())
        }
        sync(SyncPhase.IDLE).check(DiagStageId.SYNC, DiagStatus.OK)
        sync(SyncPhase.IDLE, 3).check(DiagStageId.SYNC, DiagStatus.WAITING, DiagIssue.SYNC_SENDING)
        sync(SyncPhase.IDLE, null).check(DiagStageId.SYNC, DiagStatus.WAITING)
        sync(null).check(DiagStageId.SYNC, DiagStatus.NOT_RUN)
        sync(SyncPhase.NOT_CONFIGURED).check(DiagStageId.SYNC, DiagStatus.NOT_RUN)
        sync(SyncPhase.SENDING).check(DiagStageId.SYNC, DiagStatus.WAITING, DiagIssue.SYNC_SENDING)
        sync(SyncPhase.BACKOFF, 9).check(DiagStageId.SYNC, DiagStatus.WAITING, DiagIssue.SYNC_RETRY_WAIT)
        for (p in listOf(null, SyncPhase.IDLE, SyncPhase.SENDING, SyncPhase.BACKOFF)) assertNull(sync(p, 5).blocked())
    }

    @Test fun syncFailureIsReportedOnlyWhenTheRestWorks() {
        val failures = mapOf(SyncPhase.AUTH_FAILED to DiagIssue.SYNC_AUTH_FAILED,
            SyncPhase.INCOMPATIBLE to DiagIssue.SYNC_INCOMPATIBLE, SyncPhase.ERROR to DiagIssue.SYNC_ERROR)
        for ((p, issue) in failures) {
            val i = recording.copy(syncPhase = p, serverRegistered = true, devicePending = 1)
            assertEquals(DiagStage(DiagStageId.SYNC, DiagStatus.FAILED, issue), i.blocked())
            i.check(DiagStageId.RECORDING, DiagStatus.OK)
            assertEquals(DiagIssue.ECU_NO_RESPONSE,
                i.copy(ecuStatus = SourceStatus.ERROR, ecuIssue = DiagIssue.ECU_NO_RESPONSE).blockedIssue())
        }
    }

    // ---- classification --------------------------------------------------------------------

    @Test fun ecuSourceDetails() {
        fun error(d: String?) = ecuIssueOf(SourceStatus.ERROR, d)
        assertEquals(DiagIssue.ECU_LINK_REFUSED, error("vehicle link refused for safety: reconnect limit reached (3 in a row)"))
        assertEquals(DiagIssue.ECU_INIT_FAILED, error("ECU init failed (TIMEOUT: x)"))
        assertEquals(DiagIssue.ECU_PLAN_REFUSED, error("ECU plan refused after init: x"))
        assertEquals(DiagIssue.ECU_PLAN_REFUSED, error("none of the requested parameters is readable for this ECU"))
        assertEquals(DiagIssue.ECU_NO_RESPONSE, error("ECU stopped responding (TIMEOUT); reconnecting"))
        assertEquals(DiagIssue.ECU_NO_RESPONSE, error("ECU polling failed: IOException"))
        assertEquals(DiagIssue.ECU_LINK_ERROR, error(null))
        assertEquals(DiagIssue.ECU_CONNECTING, ecuIssueOf(SourceStatus.CONNECTING, null))
        assertEquals(DiagIssue.ECU_RECONNECTING, ecuIssueOf(SourceStatus.UNAVAILABLE, "vehicle interface not available: IOException"))
        for (s in listOf(null, SourceStatus.IDLE, SourceStatus.RUNNING)) assertNull(ecuIssueOf(s, "x"))
    }

    @Test fun identityRulesMatchTheOpenPath() {
        val fw = "main code version : 1.17.4877"
        assertNull(adapterIssueOfIdentity(fw, 12_600))
        assertEquals(DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED, adapterIssueOfIdentity("main code version : 2.0.1", 12_600))
        assertEquals(DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED, adapterIssueOfIdentity(null, null))
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_UNREADABLE, adapterIssueOfIdentity(fw, null))
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE, adapterIssueOfIdentity(fw, 10_999))
    }

    /** The real link factory over a SYNTHETIC OpenPort: its failed steps are what the mapping expects. */
    @Test fun openFailuresOfTheRealFactoryAreClassified() {
        val clock = ManualClock()
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()), clock) { "r" }
        access.acknowledgement.set(true)
        fun auth(): DailyRunAuthorization =
            assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization
        fun device(change: FakeOpenPortDevice.() -> Unit) =
            FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) }).also { it.batteryMillivolts = 12_600; it.change() }
        fun openIssue(f: DailyVehicleTransportFactory): DiagIssue? = try {
            f.open().close(); error("opened")
        } catch (e: IOException) {
            adapterIssueOfOpenFailure(e is VehicleSafetyRefusedException, f.lastFailedStep, f.lastFirmware)
        }
        fun issue(change: FakeOpenPortDevice.() -> Unit) = openIssue(DailyVehicleTransportFactory(auth(), clock) { device(change) })

        assertEquals(DiagIssue.ADAPTER_VOLTAGE_UNREADABLE, issue { batteryMillivolts = null })
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE, issue { batteryMillivolts = 130 })
        assertEquals(DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED, issue { firmware = "main code version : 2.0.1" })
        assertEquals(DiagIssue.ADAPTER_IDENTIFY_FAILED, issue { disconnectAfterWrites = 1 })
        assertEquals(DiagIssue.ADAPTER_OPEN_FAILED, openIssue(DailyVehicleTransportFactory(auth(), clock) { throw IOException("x") }))
        // Ended authorization (stop, detach): says nothing about the adapter.
        val ended = auth().also { it.revoke() }
        assertNull(openIssue(DailyVehicleTransportFactory(ended, clock) { device { } }))
        assertNull(adapterIssueOfOpenFailure(true, "link_handover", null))
    }
}
