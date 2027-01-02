package io.github.zawa356.romlogger.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.bluetooth.BtDevice
import io.github.zawa356.romlogger.bluetooth.BtRadio
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBackend
import io.github.zawa356.romlogger.vehicle.obd.FakeObdBluetooth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

/** The product's vehicle path with two vehicles; fake adapters and the bundled synthetic definition only. */
@RunWith(RobolectricTestRunner::class)
class SeveralVehiclesTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val graph = AppGraph(app)
    private val bluetooth = FakeObdBluetooth(bonded = listOf(BtDevice("AA:BB:CC:00:11:22", "OBD A", BtRadio.DUAL, paired = true),
        BtDevice("AA:BB:CC:00:11:33", "OBD B", BtRadio.DUAL, paired = true)))

    private fun feature() = DailyVehicleFeature(graph, bluetooth, FakeObdBackend())

    private fun DailyVehicleFeature.untilUi(what: String, f: (VehicleUi) -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!f(ui.value)) { if (System.nanoTime() > end) throw AssertionError("not reached: $what: ${ui.value}"); Thread.sleep(10) }
    }

    private fun DailyVehicleFeature.use(id: String) { graph.vehicles.activate(id); onVehicleChanged() }

    private fun DailyVehicleFeature.pick(name: String) {
        untilUi("devices") { ui -> ui.obd.devices.any { it.name == name } }
        selectBluetoothDevice(ui.value.obd.devices.first { it.name == name }.key)
        untilUi("picked $name") { chosen(it) == name && it.startBlockers.isEmpty() }
    }

    private fun chosen(ui: VehicleUi) = ui.obd.devices.firstOrNull { it.key == ui.obd.selectedKey }?.name

    @Test fun theAdapterBelongsToTheVehicleAndTheSafetyConfirmationToTheOwner() {
        val v = feature()
        v.setSafetyAcknowledged(true)
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH); v.pick("OBD A")
        val b = graph.vehicles.add("B")
        v.use(b)
        assertEquals("a new vehicle starts with the default", VehicleSourceMode.OPENPORT, v.ui.value.mode)
        assertTrue(v.ui.value.safetyAcknowledged)
        v.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        v.untilUi("no adapter yet") { "Bluetooth のアダプターが選ばれていません" in it.startBlockers }
        v.pick("OBD B")
        v.use("1")
        assertEquals(VehicleSourceMode.ELM327_BLUETOOTH, v.ui.value.mode)
        v.untilUi("the first one's adapter") { chosen(it) == "OBD A" }
        // After a restart as well.
        graph.vehicles.activate(b)
        feature().untilUi("the second one's adapter") { chosen(it) == "OBD B" }
        v.use("1"); graph.vehicles.remove(b); v.onVehicleRemoved(b)
        assertEquals(emptyMap<String, Any>(), app.getSharedPreferences("daily_vehicle_v$b", Context.MODE_PRIVATE).all)
    }

    @Test fun theDefinitionBelongsToTheVehicle() {
        val v = feature()
        v.setSafetyAcknowledged(true); v.setDebugMode(true)
        v.loadSyntheticDefinition()
        v.untilUi("definition") { it.definition != null && !it.busy }
        val b = graph.vehicles.add("B")
        v.use(b)
        assertNull(v.definitionFingerprint())
        assertTrue("debug mode is of the device", v.ui.value.debugMode)
        v.untilUi("no definition") { it.definition == null && "定義ファイルが読み込まれていません" in it.startBlockers }
        v.use("1")
        assertNotNull(v.definitionFingerprint())
        // The first vehicle shares its file with the device: removing it keeps the confirmation and the debug mode.
        v.use(b); graph.vehicles.remove("1"); v.onVehicleRemoved("1")
        assertFalse(graph.vehicles.directory("definitions", "1").exists())
        feature().ui.value.let { assertTrue(it.safetyAcknowledged && it.debugMode) }
    }

    /** Another process, the same car: the items of the last remote plan stay, and stay with that car. */
    @Test fun theItemsOfTheLastRemotePlanAreUsedByTheNextRecordings() {
        fun AppGraph.ready() = (vehicle as DailyVehicleFeature).also { v ->
            v.untilUi("definition") { it.definition != null && !it.busy }
            // The import gives the lock back shortly after the screen shows its end; a change of the vehicle needs it.
            v.untilUi("import over") { runSequencer.tryBeginExclusiveMaintenance().also { free -> if (free) runSequencer.endMaintenance() } }
        }
        (graph.vehicle as DailyVehicleFeature).run { setSafetyAcknowledged(true); setDebugMode(true); loadSyntheticDefinition() }
        graph.ready()
        val plan = BuiltInProfiles.byId(BuiltInProfiles.VEHICLE_MONITOR)!!.let {
            it.copy(profileId = "remote.a", name = "Remote plan a", ecuParameters = it.ecuParameters.take(3))
        }
        assertEquals(BuiltInProfiles.VEHICLE_MONITOR, graph.activeProfile().profileId)
        graph.settings.update { RemoteItems.remember(it, plan) }
        assertEquals(plan, AppGraph(app).also { it.ready() }.activeProfile())
        assertEquals(plan.ecuParameters.toSet(), graph.activeProfileRevision().parameters.map { it.parameterId }.filter { it.startsWith("ecu.") }.toSet())

        val unknown = plan.copy(ecuParameters = plan.ecuParameters + "ecu.NOT_IN_THE_DEFINITION")
        graph.settings.update { RemoteItems.remember(it, unknown) }
        assertEquals("a recording is not refused for it", BuiltInProfiles.VEHICLE_MONITOR, graph.activeProfile().profileId)

        graph.settings.update { RemoteItems.remember(it, plan) }
        assertNull(graph.addVehicle("B"))
        assertEquals(BuiltInProfiles.VEHICLE_MONITOR, graph.activeProfile().profileId)
        assertNull(graph.selectVehicle("1")); graph.ready()
        assertEquals(plan, graph.activeProfile())
    }

    @Test fun theVehicleIsNotChangedWhileSomethingIsRunning() {
        assertNull(graph.addVehicle("B"))
        val b = graph.vehicles.garage.value.active
        assertTrue(graph.runSequencer.tryBeginMaintenance())
        assertEquals("記録中や処理中は車両を変更できません", graph.selectVehicle("1"))
        assertEquals(b, graph.vehicles.garage.value.active)
        graph.runSequencer.endMaintenance()
        assertNull(graph.selectVehicle("1"))
        assertNull(graph.removeVehicle(b))
        assertEquals(listOf("1"), graph.vehicles.garage.value.vehicles.map { it.id })
        assertFalse(graph.runSequencer.runActive)
    }
}
