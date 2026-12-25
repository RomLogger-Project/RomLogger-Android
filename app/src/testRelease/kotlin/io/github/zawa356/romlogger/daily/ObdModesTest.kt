package io.github.zawa356.romlogger.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.bluetooth.BtDevice
import io.github.zawa356.romlogger.bluetooth.BtLinkKind
import io.github.zawa356.romlogger.bluetooth.BtProblem
import io.github.zawa356.romlogger.bluetooth.BtRadio
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.diagnostics.DefinitionFact
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.UsbPresence
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleStartRefused
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.obd.COOLANT
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBackend
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBluetooth
import io.github.zawa356.romlogger.vehicle.obd.IAM
import io.github.zawa356.romlogger.vehicle.obd.MAKER_ITEM
import io.github.zawa356.romlogger.vehicle.obd.RPM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The product's [DailyVehicleFeature] in the OBD modes, with a fake adapter; invented values only. */
@RunWith(RobolectricTestRunner::class)
class ObdModesTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val graph = AppGraph(app)
    private val prefs = app.getSharedPreferences("daily_vehicle", Context.MODE_PRIVATE)
    private val adapter = BtDevice(ADDRESS, "OBD TEST", BtRadio.DUAL, paired = true)
    private val bluetooth = FakeObdBluetooth(bonded = listOf(adapter, BtDevice("AA:BB:CC:00:11:33", "Headphones", BtRadio.DUAL, paired = true)))
    private val backend = FakeObdBackend()
    private val seen = CopyOnWriteArrayList<RawObservation>()

    @Before fun clean() { prefs.edit().clear().commit(); graph.runStartTrigger = RunStartTrigger.MANUAL }

    private fun feature() = DailyVehicleFeature(graph, bluetooth, backend)

    private fun until(what: String, f: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!f()) { if (System.nanoTime() > end) throw AssertionError("not reached: $what"); Thread.sleep(10) }
    }

    private fun DailyVehicleFeature.untilUi(what: String, f: (VehicleUi) -> Boolean) = until(what) { f(ui.value) }

    /** Bluetooth chosen, acknowledged, device picked. */
    private fun ready(): DailyVehicleFeature = feature().also { v ->
        v.setSafetyAcknowledged(true)
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        v.untilUi("devices") { it.obd.devices.isNotEmpty() }
        v.selectBluetoothDevice(v.ui.value.obd.devices.first().key)
        v.untilUi("ready") { it.startBlockers.isEmpty() && it.obd.selectedKey != null }
    }

    private fun DailyVehicleFeature.start(vararg ids: String = arrayOf(RPM, IAM)) =
        ecuBindings(ids.toList(), 5.0, remoteSwitch = false).single().also { b -> b.source.start(b.request) { seen += it } }

    @Test fun oldInstallsStayOnOpenPortAndTheChoiceSurvives() {
        prefs.edit().putString("source_mode", "OPENPORT").putBoolean("debug_mode", false).commit()
        val v = feature()
        assertEquals(VehicleSourceMode.OPENPORT, v.ui.value.mode)
        v.untilUi("blockers") { "定義ファイルが読み込まれていません" in it.startBlockers }
        assertNull(v.catalog())
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        assertEquals(VehicleSourceMode.ELM327_BLUETOOTH, feature().ui.value.mode)
        // The debug switch does not throw a real adapter away; the synthetic one goes with it.
        v.setDebugMode(true)
        assertEquals(VehicleSourceMode.ELM327_BLUETOOTH, v.ui.value.mode)
        v.setDebugMode(false)
        assertEquals(VehicleSourceMode.ELM327_BLUETOOTH, feature().ui.value.mode)
        v.setDebugMode(true); v.setSourceMode(VehicleSourceMode.SYNTHETIC_SSM); v.setDebugMode(false)
        assertEquals(VehicleSourceMode.OPENPORT, feature().ui.value.mode)
    }

    @Test fun startIsBlockedUntilEverythingIsChosen() {
        bluetooth.trouble = BtProblem.NO_PERMISSION
        val v = feature()
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        v.untilUi("permission") { it.startBlockers == listOf("車両読取の安全確認（初回のみ）", BtProblem.NO_PERMISSION.text) }
        assertTrue(v.ui.value.obd.permissionMissing && v.ui.value.obd.devices.isEmpty())
        assertThrows(VehicleStartRefused::class.java) { v.start() }
        v.setSafetyAcknowledged(true)
        bluetooth.trouble = null; v.refreshAdapters()
        v.untilUi("device") { it.startBlockers == listOf("Bluetooth のアダプターが選ばれていません") }
        assertEquals("OBD TEST", v.ui.value.obd.devices.first().name) // before the headphones
        v.selectBluetoothDevice(v.ui.value.obd.devices.first().key)
        v.untilUi("ready") { it.startBlockers.isEmpty() }
        assertFalse(ADDRESS in v.ui.value.toString() || "OBD TEST" in v.ui.value.toString())
        bluetooth.bonded = emptyList(); v.setBluetoothLink(BluetoothLinkChoice.CLASSIC)
        v.untilUi("pairing") { it.startBlockers.singleOrNull()?.contains("ペアリング") == true }
        assertTrue(bluetooth.opened.isEmpty())
    }

    @Test fun recordsValuesAndMissingItemsAndIsNotTouchedByUsb() {
        val v = ready()
        assertEquals("f0generic", v.definitionFingerprint())
        assertNull(v.expectedHz(listOf(RPM)))
        assertNull(v.capabilityView("k"))
        assertEquals("この接続では取得できません", v.ui.value.params.single { it.parameterId == IAM }.detail)
        val b = v.start()
        until("values") { seen.size >= 2 }
        assertEquals(listOf(BtLinkKind.CLASSIC), bluetooth.opened.toList())
        assertEquals(Provenance.MEASURED, seen.first().provenance)
        assertEquals(listOf(RPM), seen.first().values.map { it.parameterId })
        assertEquals(listOf(IAM), seen.first().missing.map { it.parameterId })
        v.untilUi("line") { it.linkLine == "読取中・OBD" && it.adapterLine == "ELM327 v2.2 / CAN" }
        v.untilUi("verified") { ui -> ui.params.single { it.parameterId == RPM }.support == ParamSupportUi.VERIFIED }
        v.onUsbAttached(); v.onUsbDetached()
        val n = seen.size
        until("still reading") { seen.size > n + 2 }
        assertEquals("読取中・OBD", v.ui.value.linkLine)
        val refused = assertThrows(VehicleStartRefused::class.java) { v.ecuBindings(listOf(COOLANT), 5.0, remoteSwitch = true) }
        assertTrue(refused.userMessage.contains("遠隔"))
        assertEquals(SourceStatus.RUNNING, b.source.state.value.status)
        v.diagnosticFacts().let {
            assertEquals(UsbPresence.NOT_USED, it.usb); assertEquals(DefinitionFact.NOT_NEEDED, it.definition); assertTrue(it.adapterAccepted)
        }
        b.source.stop(); v.onRunEnded()
        until("closed") { backend.sessions.single().closed == 1 }
        assertEquals("停止中", v.ui.value.linkLine)
    }

    @Test fun stopWhileConnectingClosesTheLinkAndAnotherRunCanStart() {
        val v = ready()
        bluetooth.blockOpen = true
        val b = v.start()
        assertTrue(bluetooth.opening.await(5, TimeUnit.SECONDS))
        b.source.stop(); v.onRunEnded()
        bluetooth.blockOpen = false
        val next = v.start()
        until("values") { seen.isNotEmpty() }
        next.source.stop(); v.onRunEnded()
    }

    /** A revoked authorization would also stop the command that takes the adapter off the bus. */
    @Test fun theLinkIsClosedBeforeTheAuthorizationIsRevoked() {
        val v = ready()
        val revokedAtClose = CopyOnWriteArrayList<Boolean>()
        val b = v.start()
        until("values") { seen.isNotEmpty() }
        backend.sessions.single().run { onClose = { Thread.sleep(200); revokedAtClose += backend.authorization!!.isRevoked }; blockRead = true }
        Thread.sleep(50)
        b.source.stop(); v.onRunEnded()
        until("revoked") { backend.authorization!!.isRevoked }
        assertEquals(listOf(false), revokedAtClose.toList())
        assertEquals(1, backend.sessions.single().closed)
    }

    @Test fun withdrawingTheAcknowledgementAlsoClosesFirst() {
        val v = ready()
        val revokedAtClose = CopyOnWriteArrayList<Boolean>()
        val b = v.start()
        until("values") { seen.isNotEmpty() }
        backend.sessions.single().onClose = { Thread.sleep(200); revokedAtClose += backend.authorization!!.isRevoked }
        v.setSafetyAcknowledged(false)
        until("revoked") { backend.authorization!!.isRevoked }
        assertEquals(listOf(false), revokedAtClose.toList())
        v.untilUi("ended") { it.linkLine == "停止: 安全のため終了しました" && !it.safetyAcknowledged }
        val n = seen.size
        Thread.sleep(100)
        assertEquals(n, seen.size)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun lostRunIsEndedAndAnUnreachableAdapterNamesNoDevice() {
        val v = ready()
        bluetooth.failOpen = true
        val b = v.start()
        until("unavailable") { b.source.state.value.status == SourceStatus.UNAVAILABLE }
        v.untilUi("line") { it.linkLine.startsWith("再接続待ち") }
        assertFalse(ADDRESS in b.source.state.value.toString() + v.ui.value)
        assertEquals(DiagIssue.ADAPTER_BLUETOOTH_FAILED, v.diagnosticFacts().adapterIssue)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun bluetoothStartsOnlyByTheOwner() {
        val v = ready()
        graph.runtimePrefs.setUsbAutoStart(true)
        for (t in listOf(RunStartTrigger.USB_ATTACH, RunStartTrigger.PROCESS_RESTART)) {
            graph.runStartTrigger = t
            assertThrows(VehicleStartRefused::class.java) { v.start() }
        }
        graph.runStartTrigger = RunStartTrigger.REMOTE_REQUEST
        val b = v.start()
        until("values") { seen.isNotEmpty() }
        b.source.stop(); v.onRunEnded()
    }

    @Test fun choicesAreLockedDuringARun() {
        val v = ready()
        val started = CountDownLatch(1)
        graph.runSequencer.requestStart(object : RunSequencer.Callbacks {
            override fun start(attempt: RunSequencer.Attempt) { started.countDown() }
            override fun cancelled(attempt: RunSequencer.Attempt) {}
            override fun failed(attempt: RunSequencer.Attempt, error: Throwable) {}
        }) {}
        assertTrue(started.await(5, TimeUnit.SECONDS))
        v.setMakerSet("test"); v.setSourceMode(VehicleSourceMode.OPENPORT); v.setBluetoothLink(BluetoothLinkChoice.BLE); v.checkAdapter(); v.scanBluetooth()
        assertEquals("f0generic", v.definitionFingerprint())
        assertEquals(VehicleSourceMode.ELM327_BLUETOOTH, v.ui.value.mode)
        assertEquals(BluetoothLinkChoice.AUTO, v.ui.value.obd.link)
        assertTrue(bluetooth.opened.isEmpty())
        val stopped = CountDownLatch(1)
        graph.runSequencer.requestStop { _, _ -> stopped.countDown() }
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
    }

    @Test fun makerSetIsOffByDefaultAndStaysUnverified() {
        val v = ready()
        assertNull(v.ui.value.obd.makerSetId)
        assertNull(v.catalog()!!.find(MAKER_ITEM))
        val generic = v.definitionFingerprint()
        v.setMakerSet("unknown")
        assertEquals(generic, v.definitionFingerprint())
        v.setMakerSet("test")
        assertNotEquals(generic, v.definitionFingerprint())
        val b = v.start(RPM, MAKER_ITEM)
        until("values") { seen.any { o -> o.values.any { it.parameterId == MAKER_ITEM } } }
        v.untilUi("verified") { ui -> ui.params.single { it.parameterId == RPM }.support == ParamSupportUi.VERIFIED }
        v.ui.value.params.single { it.parameterId == MAKER_ITEM }.let { assertEquals(ParamSupportUi.CANDIDATE, it.support); assertEquals("実車未確認", it.detail) }
        b.source.stop(); v.onRunEnded()
        // A set of another version: generic items only.
        prefs.edit().putString("obd_maker_set", "gone").commit()
        assertEquals(generic, feature().definitionFingerprint())
    }

    @Test fun syntheticAdapterNeedsTheDebugModeAndAChoice() {
        val v = ready()
        assertTrue(v.ui.value.obd.devices.none { it.key == "synthetic" })
        v.selectBluetoothDevice("synthetic") // not offered
        v.setDebugMode(true)
        v.untilUi("offered") { ui -> ui.obd.devices.any { it.key == "synthetic" } }
        assertFalse(v.diagnosticFacts().syntheticEcu)
        v.selectBluetoothDevice("synthetic")
        val b = v.start()
        until("values") { seen.isNotEmpty() }
        assertTrue(seen.all { it.provenance == Provenance.SYNTHETIC })
        assertTrue(bluetooth.opened.isEmpty())
        b.source.stop(); v.onRunEnded()
        v.setDebugMode(false)
        assertFalse(v.diagnosticFacts().syntheticEcu)
        v.untilUi("real one again") { it.obd.selectedKey != "synthetic" }
    }

    @Test fun checkShowsOneLineWithoutTheDevice() {
        val v = ready()
        v.checkAdapter()
        v.untilUi("ok") { !it.busy && it.adapterOk && it.adapterLine == "接続できました（ELM327 v2.2）" }
        bluetooth.failOpen = true
        v.checkAdapter()
        v.untilUi("failed") { !it.busy && !it.adapterOk && it.adapterLine.startsWith("接続できませんでした") }
        assertFalse(ADDRESS in v.ui.value.toString())
    }

    @Test fun canOverOpenPortNeedsTheUsbAdapterButNoDefinition() {
        val v = feature()
        v.setSafetyAcknowledged(true)
        v.setSourceMode(VehicleSourceMode.OPENPORT_CAN)
        v.untilUi("usb") { it.startBlockers == listOf("OpenPort が接続されていません") }
        assertEquals(UsbPresence.NONE, v.diagnosticFacts().usb)
        assertThrows(VehicleStartRefused::class.java) { v.start() }
        assertTrue(bluetooth.opened.isEmpty() && backend.sessions.isEmpty())
    }

    private companion object { const val ADDRESS = "AA:BB:CC:00:11:22" }
}
