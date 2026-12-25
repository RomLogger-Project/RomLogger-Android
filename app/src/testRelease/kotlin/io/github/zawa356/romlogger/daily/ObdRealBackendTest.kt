package io.github.zawa356.romlogger.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.bluetooth.BtDevice
import io.github.zawa356.romlogger.bluetooth.BtRadio
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.ecuIssueOf
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.VirtualObdFaults
import io.github.zawa356.romlogger.j2534.product.ObdProduct
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBluetooth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The product path over the real [ProductObdBackend]; the adapter and the car are pretend ones, all values invented. */
@RunWith(RobolectricTestRunner::class)
class ObdRealBackendTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val graph = AppGraph(app)
    private val bluetooth = FakeObdBluetooth(bonded = listOf(BtDevice("AA:BB:CC:00:11:22", "OBD TEST", BtRadio.DUAL, paired = true)))
    private val elms = CopyOnWriteArrayList<VirtualElm327>()
    private val seen = CopyOnWriteArrayList<RawObservation>()

    @Before fun clean() {
        app.getSharedPreferences("daily_vehicle", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "faults").deleteRecursively()
        graph.runStartTrigger = RunStartTrigger.MANUAL
        bluetooth.link = { VirtualElm327().also { elms += it } }
    }

    private fun until(what: String, f: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!f()) { if (System.nanoTime() > end) throw AssertionError("not reached: $what"); Thread.sleep(10) }
    }

    private fun DailyVehicleFeature.untilUi(what: String, f: (VehicleUi) -> Boolean) = until(what) { f(ui.value) }

    private fun ready(): DailyVehicleFeature = DailyVehicleFeature(graph, bluetooth).also { v ->
        v.setSafetyAcknowledged(true)
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        v.untilUi("devices") { it.obd.devices.isNotEmpty() }
        v.selectBluetoothDevice(v.ui.value.obd.devices.first().key)
        v.untilUi("ready") { it.startBlockers.isEmpty() && it.obd.selectedKey != null }
    }

    private fun DailyVehicleFeature.start(vararg ids: String) =
        ecuBindings(ids.toList(), AcquisitionRequest.FASTEST, remoteSwitch = false).single().also { b -> b.source.start(b.request) { seen += it } }

    private fun value(id: String) = seen.firstNotNullOfOrNull { o -> o.values.firstOrNull { it.parameterId == id }?.value }

    @Test fun elm327ValuesArriveUnderTheStandardIdsAndALostLinkComesBack() {
        val v = ready()
        val b = v.start(RPM, SPEED, COOLANT, IAM)
        until("values") { seen.size > 5 }
        assertEquals(listOf(1726.0, 60.0, 83.0), listOf(RPM, SPEED, COOLANT).map(::value))
        assertTrue(seen.all { it.provenance == Provenance.MEASURED } && seen.first { it.missing.isNotEmpty() }.missing.single { it.parameterId == IAM }.reason == SsmMissingReasons.NOT_DEFINED)
        // The trouble codes once at the start, then current data only; nothing clears.
        elms.single().busRequests.map { it[0].toInt() }.let { sent ->
            assertTrue(sent.all { it in setOf(0x01, 0x02, 0x03, 0x07, 0x0A) } && 0x03 in sent)
            assertEquals("data last", 0x01, sent.last())
        }
        v.untilUi("line") { it.linkLine == "読取中・OBD" && it.adapterOk }
        elms.single().loseLink()
        until("reopened") { elms.size == 2 && b.source.state.value.status == SourceStatus.RUNNING }
        val n = seen.size
        until("values again") { seen.drop(n).any { o -> o.values.any { it.parameterId == RPM } } }
        assertTrue("not read again", elms[1].busRequests.all { it[0].toInt() == 0x01 })
        b.source.stop(); v.onRunEnded()
        assertEquals("停止中", v.ui.value.linkLine)
    }

    private fun carWithFaults(rpm: Int = 0) = VirtualObdFaults(listOf(0x0301), listOf(0x0171)).also { f ->
        val still = Obd2VehicleProfile(mapOf(0x0C to byteArrayOf((rpm * 4 shr 8).toByte(), (rpm * 4).toByte()), 0x0D to byteArrayOf(0)), Obd2VehicleProfile.SYNTHETIC_VIN)
        bluetooth.link = { VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, still, faults = f))).also { elms += it } }
    }

    private fun DailyVehicleFeature.action(f: () -> Unit) { f(); untilUi("done") { !it.faults.working } }

    @Test fun aRunShowsTheCodesOfTheCarAndGoesOn() {
        carWithFaults(rpm = 800)
        val v = ready()
        val b = v.start(RPM)
        until("values") { value(RPM) == 800.0 }
        val e = v.ui.value.faults.history.single()
        assertEquals(FaultEventKind.READ to false, e.kind to e.synthetic)
        assertEquals(listOf("P0301") to listOf("P0171"), e.readout.stored to e.readout.obd!!.pending)
        assertEquals(1, elms.size)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun theButtonsReadAndClearUnderTheSameConditionsAsOverKLine() {
        val car = carWithFaults()
        val v = ready()
        v.untilUi("offered") { it.faults.readable }
        v.action { v.readFaults() }
        val shown = v.ui.value.faults.latest!!.read.readout.clearable
        assertEquals(setOf("P0301", "P0171"), shown)
        v.action { v.clearFaults(shown) }
        assertEquals("消去しませんでした。「危険な操作を許可」がオフです", v.ui.value.faults.message)
        v.setRiskyAllowed(true)
        v.action { v.clearFaults(setOf("P0301")) }
        assertEquals("消去しませんでした。コードが表示と違います。読み直してください", v.ui.value.faults.message)
        assertEquals(0, car.clears)
        v.action { v.clearFaults(shown) }
        assertNull(v.ui.value.faults.message)
        assertEquals(1, car.clears)
        assertEquals(FaultEventKind.CLEAR_ACCEPTED, v.ui.value.faults.latest!!.clearedSince!!.kind)
        v.action { v.readFaults() }
        assertTrue(v.ui.value.faults.latest!!.read.readout.clearable.isEmpty())
        // The codes of OBD-II are not shown as those of the K-line.
        v.setSourceMode(VehicleSourceMode.OPENPORT)
        v.untilUi("K-line") { it.faults.history.isEmpty() && it.faults.latest == null }
    }

    @Test fun aRunningEngineAndARefusalClearNothing() {
        val car = carWithFaults(rpm = 800)
        val v = ready()
        v.setRiskyAllowed(true)
        v.action { v.clearFaults(setOf("P0301", "P0171")) }
        assertEquals("消去しませんでした。停車してエンジンを止め、イグニッションをONにしてください", v.ui.value.faults.message)
        assertEquals(0, car.clears)
        val refusing = carWithFaults().also { it.clearRefusal = 0x22 }
        v.action { v.clearFaults(setOf("P0301", "P0171")) }
        assertEquals("消去されませんでした。ECU が受け付けませんでした", v.ui.value.faults.message)
        assertEquals(1, refusing.clears)
        assertTrue(v.ui.value.faults.history.none { it.kind.isClear })
    }

    @Test fun theSyntheticCarCanBeClearedAndJ1939IsNotAsked() {
        val v = ready()
        v.setDebugMode(true)
        v.untilUi("offered") { ui -> ui.obd.devices.any { it.key == ObdVehiclePath.SYNTHETIC_KEY } }
        v.selectBluetoothDevice(ObdVehiclePath.SYNTHETIC_KEY)
        v.untilUi("chosen") { it.obd.selectedKey == ObdVehiclePath.SYNTHETIC_KEY }
        v.setRiskyAllowed(true)
        v.action { v.readFaults() }
        val read = v.ui.value.faults.latest!!.read
        assertTrue(read.synthetic && read.readout.obd!!.freezeFrame!!.values.isNotEmpty())
        v.action { v.clearFaults(read.readout.clearable) }
        assertNull(v.ui.value.faults.message)
        assertEquals(FaultEventKind.CLEAR_ACCEPTED, v.ui.value.faults.latest!!.clearedSince!!.kind)
        v.setMakerSet(ObdProduct.J1939)
        v.untilUi("not offered") { it.obd.makerSetId == ObdProduct.J1939 && !it.faults.readable }
        v.action { v.readFaults() }
        assertEquals("この方式では故障コードを読めません", v.ui.value.faults.message)
        assertTrue(elms.isEmpty())
    }

    @Test fun syntheticCarIsReadAsSynthetic() {
        val v = ready()
        v.setDebugMode(true)
        v.untilUi("offered") { ui -> ui.obd.devices.any { it.key == ObdVehiclePath.SYNTHETIC_KEY } }
        v.selectBluetoothDevice(ObdVehiclePath.SYNTHETIC_KEY)
        val b = v.start(RPM, SPEED, IAM)
        until("values") { value(RPM) != null && value(SPEED) != null }
        assertTrue(seen.all { it.provenance == Provenance.SYNTHETIC } && seen.any { o -> o.missing.any { it.parameterId == IAM } })
        assertTrue(elms.isEmpty())
        b.source.stop(); v.onRunEnded()
    }

    @Test fun aMakerSetChangesTheFingerprintAndItsItemsSayUnverifiedInTheRevision() {
        val v = ready()
        val generic = v.definitionFingerprint()!!
        val set = ProductObdBackend.makerSets().first { !it.fromDefinitionFile && it.id != ObdProduct.J1939 }
        v.setMakerSet(set.id)
        v.untilUi("set") { it.obd.makerSetId == set.id }
        val withSet = v.definitionFingerprint()!!
        assertNotEquals(generic, withSet)
        val item = v.catalog()!!.let { c -> ProductObdBackend.catalog(set.id).items.first { it.parameterId.startsWith("ecu.mfr_") }.also { assertEquals(it.name, c.find(it.parameterId)!!.name) } }
        graph.settings.update { it.copy(selectedEcuParameters = listOf(RPM, item.parameterId)) }
        val profile = SelectedItems.profile(graph.settings.settings.value)!!
        val names = ProfileRevisionFactory(UuidGenerator, SystemClock, v.catalog()!!).create(profile, withSet).parameters.associate { it.parameterId to it.name }
        assertTrue(names.getValue(item.parameterId).contains("実車未確認"))
        assertEquals(StandardParameters.ENGINE_SPEED.name, names[RPM])
        v.setMakerSet(null)
        until("generic again") { v.definitionFingerprint() == generic }
        assertNull(v.catalog()!!.find(item.parameterId))
    }

    @Test fun subaruOverCanReadsTheItemsOfTheLoadedDefinition() {
        val v = ready()
        v.setMakerSet(ObdProduct.SSM_OVER_CAN)
        // Nothing can be recorded without a definition file, on any adapter.
        v.untilUi("no definition") { ui -> ui.startBlockers.any { "定義XML" in it } }
        assertTrue(v.ui.value.params.isEmpty())
        val empty = v.definitionFingerprint()!!
        v.setDebugMode(true)
        v.loadSyntheticDefinition()
        // The bundled definition describes no car, so a real adapter does not use it.
        v.untilUi("synthetic definition") { ui -> ui.startBlockers.any { "合成定義" in it } && ui.params.any { it.parameterId == RPM } }
        assertNotEquals(empty, v.definitionFingerprint())
        assertTrue(v.ui.value.params.all { "実車未確認" in it.name })
        v.selectBluetoothDevice(ObdVehiclePath.SYNTHETIC_KEY)
        v.untilUi("ready") { it.startBlockers.isEmpty() }
        val b = v.start(RPM, SPEED, IAM)
        // IAM belongs to one ECU: its address is known only after that ECU has said who it is.
        until("values") { listOf(RPM, SPEED, IAM).all { value(it) != null } }
        assertTrue(seen.all { it.provenance == Provenance.SYNTHETIC } && elms.isEmpty())
        b.source.stop(); v.onRunEnded()
    }

    @Test fun heavyVehiclesAreListenedToAndOnlyThroughAnElm327() {
        val v = ready()
        v.setDebugMode(true)
        v.setMakerSet(ObdProduct.J1939)
        v.untilUi("offered") { ui -> ui.obd.devices.any { it.key == ObdVehiclePath.SYNTHETIC_KEY } }
        v.selectBluetoothDevice(ObdVehiclePath.SYNTHETIC_KEY)
        v.untilUi("ready") { it.startBlockers.isEmpty() && it.obd.makerSetId == ObdProduct.J1939 }
        val b = v.start(RPM, SPEED)
        until("values") { value(RPM) != null && value(SPEED) != null }
        b.source.stop(); v.onRunEnded()
        v.setSourceMode(VehicleSourceMode.OPENPORT_CAN)
        v.untilUi("refused") { ui -> ui.startBlockers.any { "J1939" in it } }
    }

    @Test fun aRunOfUnsupportedItemsEndsWithItsReason() {
        val v = ready()
        val b = v.start("ecu.obd_oil_temp", "ecu.obd_fuel_level") // not in the pretend car's list
        until("ended") { SsmEcuSource.isFinal(b.source.state.value) }
        assertEquals(DiagIssue.ECU_PLAN_REFUSED, ecuIssueOf(b.source.state.value.status, b.source.state.value.detail))
        v.untilUi("line") { it.linkLine == "停止: 選んだ項目を読めません" }
        assertTrue(seen.isEmpty() && elms.size == 1)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun aVehicleThatDoesNotAnswerIsNotAFaultOfTheAdapter() {
        fun of(text: String) = obdOpenResult(IOException(text), bluetooth = true)?.issue
        assertEquals(DiagIssue.ADAPTER_BLUETOOTH_FAILED, of("adapter could not be opened: IOException"))
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE, of("OpenPort: pin 16 below the vehicle window"))
        assertEquals(DiagIssue.ADAPTER_VOLTAGE_UNREADABLE, of("OpenPort: pin 16 voltage unreadable"))
        assertNull(obdOpenResult(VehicleSafetyRefusedException("authorization revoked"), bluetooth = true))
        // With the real texts: the ignition is off.
        bluetooth.link = { VirtualElm327().also { e -> e.replyFilter = { line, r -> if (line.startsWith("01")) "UNABLE TO CONNECT" else r }; elms += e } }
        val v = ready()
        val b = v.start(RPM)
        until("unavailable") { b.source.state.value.status == SourceStatus.UNAVAILABLE }
        v.diagnosticFacts().let { assertNull(it.adapterIssue); assertTrue(it.adapterAccepted) }
        b.source.stop(); v.onRunEnded()
    }

    private companion object {
        val RPM = StandardParameters.ENGINE_SPEED.parameterId
        val SPEED = StandardParameters.VEHICLE_SPEED.parameterId
        val COOLANT = StandardParameters.COOLANT_TEMP.parameterId
        const val IAM = "ecu.iam"
    }
}
