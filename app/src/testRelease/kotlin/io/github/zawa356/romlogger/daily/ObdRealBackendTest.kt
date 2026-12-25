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
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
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
        // Current data only.
        assertTrue(elms.single().busRequests.all { it[0].toInt() == 0x01 })
        v.untilUi("line") { it.linkLine == "読取中・OBD" && it.adapterOk }
        elms.single().loseLink()
        until("reopened") { elms.size == 2 && b.source.state.value.status == SourceStatus.RUNNING }
        val n = seen.size
        until("values again") { seen.drop(n).any { o -> o.values.any { it.parameterId == RPM } } }
        b.source.stop(); v.onRunEnded()
        assertEquals("停止中", v.ui.value.linkLine)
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
        val set = ProductObdBackend.makerSets().first()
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
