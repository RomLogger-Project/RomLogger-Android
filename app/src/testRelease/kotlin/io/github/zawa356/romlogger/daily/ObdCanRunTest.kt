package io.github.zawa356.romlogger.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.diagnostics.DefinitionFact
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.UsbPermissionFact
import io.github.zawa356.romlogger.core.diagnostics.UsbPresence
import io.github.zawa356.romlogger.core.diagnostics.VehicleDiagFacts
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire.VehicleRefusal
import io.github.zawa356.romlogger.j2534.product.NoAnswerOverCanException
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBackend
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBluetooth
import io.github.zawa356.romlogger.vehicle.obd.RPM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Runs over OpenPort CAN with a fake USB host and a fake adapter. */
@RunWith(RobolectricTestRunner::class)
class ObdCanRunTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore(DailyVehicleLimits.SAFETY_ACK_VERSION)), SystemClock) { "run" }
    private val backend = FakeObdBackend()
    private val ui = MutableStateFlow(VehicleUi(mode = VehicleSourceMode.OPENPORT_CAN))
    private val seen = CopyOnWriteArrayList<RawObservation>()
    private val path = ObdVehiclePath(ui, { app.getSharedPreferences("can_test", Context.MODE_PRIVATE) }, scope, access, RunSequencer(), FakeObdBluetooth(), backend,
        object : ObdUsbHost {
            override fun ready() = true
            override fun blocker(): String? = null
            override fun open() = object : UsbBulkIo {
                override fun bulkOut(bytes: ByteArray, timeoutMs: Int) = -1
                override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = -1
                override fun close() {}
            }
        }, definition = { null }, refresh = {}, faultsAtStart = { {} })

    @After fun end() = scope.cancel()

    private fun until(what: String, seconds: Long = 10, f: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!f()) { if (System.nanoTime() > end) throw AssertionError("not reached: $what"); Thread.sleep(5) }
    }

    private fun start(trigger: RunStartTrigger = RunStartTrigger.MANUAL) =
        path.bind(listOf(RPM), AcquisitionRequest.FASTEST, trigger, usbAutoStart = true).binding.also { b -> b.source.start(b.request) { seen += it } }

    @Test fun aStopAndAWithdrawalStopTheRequestsAtOnceAndCloseBeforeTheyRevoke() {
        for (withdraw in listOf(false, true)) {
            seen.clear()
            val b = start()
            until("values") { seen.isNotEmpty() }
            val states = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
            val auth = backend.authorization!!
            backend.sessions.last().onClose = { Thread.sleep(200); states += auth.isStopping to auth.isRevoked }
            if (withdraw) assertTrue(path.withdraw()) else { b.source.stop(); assertTrue(path.endRun()) }
            assertTrue(auth.isStopping)
            assertFalse(auth.isRevoked)
            until("revoked") { auth.isRevoked }
            assertEquals(listOf(true to false), states.toList())
            if (withdraw) { until("line") { ui.value.linkLine == "停止: 安全のため終了しました" }; b.source.stop(); path.endRun() }
        }
    }

    @Test fun aRunThatNeverGotAnAnswerOverCanEndsAlsoWhenItStartedByItself() {
        backend.openFailure = { NoAnswerOverCanException("OpenPort: the ECU does not answer the first OBD-II request") }
        val b = start(RunStartTrigger.USB_ATTACH)
        until("ended", 40) { SsmEcuSource.isFinal(b.source.state.value) }
        assertEquals(ObdVehiclePath.MAX_UNANSWERED_CAN_OPENS, backend.opens)
        until("line") { ui.value.linkLine == "停止: 車両が CAN で応答しません" && ui.value.message!!.contains("CAN の OBD に対応していない") }
        b.source.stop(); path.endRun()
    }

    @Test fun oneAnswerInTheRunLiftsThatLimit() {
        val never = CanAnswerLimit()
        assertEquals(listOf(false, false, false, true), List(ObdVehiclePath.MAX_UNANSWERED_CAN_OPENS) { never.unansweredOpen() })
        val once = CanAnswerLimit().also { it.unansweredOpen(); it.answered() }
        assertTrue((1..100).none { once.unansweredOpen() })
    }

    private val facts = VehicleDiagFacts(syntheticEcu = false, usb = UsbPresence.OPENPORT, usbPermission = UsbPermissionFact.GRANTED, adapterAccepted = false,
        adapterIssue = null, definition = DefinitionFact.NONE, safetyAcknowledged = true, startRefused = false, reconnecting = false)

    @Test fun everyRefusalOfTheAdapterHasItsOwnReason() {
        val expected = mapOf(VehicleRefusal.VOLTAGE_LOW to DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE, VehicleRefusal.VOLTAGE_HIGH to DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE,
            VehicleRefusal.VOLTAGE_UNREADABLE to DiagIssue.ADAPTER_VOLTAGE_UNREADABLE, VehicleRefusal.FIRMWARE to DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED)
        assertEquals(VehicleRefusal.entries.toSet(), expected.keys)
        for ((r, issue) in expected) for (e in listOf(IOException("OpenPort: ${r.text}"), VehicleSafetyRefusedException("OpenPort: ${r.text}"))) {
            assertEquals(issue, obdOpenResult(e, bluetooth = false)!!.issue)
        }
        assertEquals(null, obdOpenResult(NoAnswerOverCanException("OpenPort: the ECU does not answer the first OBD-II request"), bluetooth = false)!!.issue)
        assertEquals(DiagIssue.ADAPTER_OPEN_FAILED, obdOpenResult(NoAnswerOverCanException("OpenPort: the adapter stopped answering"), bluetooth = false)!!.issue)
        // And a run shows it.
        backend.openFailure = { VehicleSafetyRefusedException("OpenPort: ${VehicleRefusal.VOLTAGE_HIGH.text}") }
        val b = start()
        until("ended") { SsmEcuSource.isFinal(b.source.state.value) }
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE, path.diagnosticFacts(facts).adapterIssue)
        b.source.stop(); path.endRun()
    }
}
