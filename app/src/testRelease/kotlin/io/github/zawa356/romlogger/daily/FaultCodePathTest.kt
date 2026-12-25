package io.github.zawa356.romlogger.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Trouble codes through the product's [DailyVehicleFeature] with the SYNTHETIC ECU; no adapter, no car. */
@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class FaultCodePathTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val graph = AppGraph(app)

    @Before fun clean() {
        app.getSharedPreferences("daily_vehicle", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "faults").deleteRecursively()
        graph.runStartTrigger = RunStartTrigger.MANUAL
    }

    private fun DailyVehicleFeature.untilUi(what: String, f: (VehicleUi) -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!f(ui.value)) { if (System.nanoTime() > end) throw AssertionError("not reached: $what ${ui.value.faults}"); Thread.sleep(10) }
    }

    private fun synthetic() = DailyVehicleFeature(graph).also { v ->
        v.setDebugMode(true); v.setSourceMode(VehicleSourceMode.SYNTHETIC_SSM)
        v.loadSyntheticDefinition()
        v.untilUi("definition") { it.faults.inDefinition && !it.busy }
    }

    private fun DailyVehicleFeature.action(f: () -> Unit) { f(); untilUi("done") { !it.faults.working } }

    @Test fun aRunReadsTheCodesBeforeItsFirstValues() {
        val v = synthetic()
        val seen = CopyOnWriteArrayList<RawObservation>()
        val b = v.ecuBindings(listOf("ecu.coolant_temp"), 5.0, remoteSwitch = false).single()
        b.source.start(b.request) { seen += it }
        v.untilUi("values") { seen.isNotEmpty() }
        val e = v.ui.value.faults.history.single()
        assertEquals(FaultEventKind.READ, e.kind)
        assertTrue(e.synthetic && e.readout.current.single().startsWith("P0101") && e.readout.stored.size == 2)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun clearingNeedsTheSwitchTheShownCodesAndAnIdleLogger() {
        val v = synthetic()
        v.action { v.readFaults() }
        val shown = v.ui.value.faults.latest!!.read.readout.all
        assertEquals(2, shown.size)
        v.action { v.clearFaults(shown) }
        assertEquals("消去しませんでした。「危険な操作を許可」がオフです", v.ui.value.faults.message)
        v.setRiskyAllowed(true)
        v.action { v.clearFaults(shown.take(1).toSet()) }
        assertEquals("消去しませんでした。コードが表示と違います。読み直してください", v.ui.value.faults.message)
        assertEquals(1, v.ui.value.faults.history.size)

        graph.runSequencer.requestStart(object : RunSequencer.Callbacks {
            override fun start(attempt: RunSequencer.Attempt) {}
            override fun cancelled(attempt: RunSequencer.Attempt) {}
            override fun failed(attempt: RunSequencer.Attempt, error: Throwable) {}
        }) {}
        v.clearFaults(shown)
        assertFalse(v.ui.value.faults.working)
        assertEquals("記録を停止してから操作してください", v.ui.value.faults.message)
        graph.runSequencer.requestStop { _, _ -> }
        assertTrue(graph.runSequencer.awaitIdle())

        v.action { v.clearFaults(shown) }
        assertNull(v.ui.value.faults.message)
        assertEquals(FaultEventKind.CLEAR_ACCEPTED, v.ui.value.faults.latest!!.clearedSince!!.kind)
        assertEquals(shown, v.ui.value.faults.history.first().readout.all)
        v.action { v.readFaults() }
        assertTrue(v.ui.value.faults.latest!!.read.readout.all.isEmpty() && v.ui.value.faults.latest!!.clearedBefore != null)
        // Kept over a restart, and never mixed with a real car.
        val again = DailyVehicleFeature(graph)
        again.untilUi("history") { it.faults.history.size == 3 && it.faults.riskyAllowed }
        again.setSourceMode(VehicleSourceMode.OPENPORT)
        again.untilUi("measured only") { it.faults.history.isEmpty() && it.faults.latest == null }
        again.action { again.readFaults() }
        assertEquals("合成定義では実車を読み取りません", again.ui.value.faults.message)
    }

    @Test fun theCodesAndTheSwitchBelongToTheVehicle() {
        val v = synthetic()
        v.setRiskyAllowed(true)
        v.action { v.readFaults() }
        val b = graph.vehicles.add("B")
        graph.vehicles.activate(b); v.onVehicleChanged()
        assertFalse(v.ui.value.faults.riskyAllowed)
        assertTrue(v.ui.value.faults.latest == null && v.ui.value.faults.history.isEmpty())
        v.setSourceMode(VehicleSourceMode.SYNTHETIC_SSM); v.loadSyntheticDefinition()
        v.untilUi("definition of B") { it.faults.inDefinition && !it.busy }
        v.action { v.readFaults() }
        val shown = v.ui.value.faults.latest!!.read.readout.all
        v.action { v.clearFaults(shown) }
        assertEquals("消去しませんでした。「危険な操作を許可」がオフです", v.ui.value.faults.message)
        v.action { v.readFaults() }
        assertEquals(2, v.ui.value.faults.history.size)
        graph.vehicles.activate("1"); v.onVehicleChanged()
        v.untilUi("the first one's") { it.faults.riskyAllowed && it.faults.history.size == 1 }
        graph.vehicles.remove(b); v.onVehicleRemoved(b)
        assertFalse(graph.vehicles.directory("faults", b).exists())
    }

    @Test fun theSwitchIsOffAtFirst() = assertFalse(DailyVehicleFeature(graph).ui.value.faults.riskyAllowed)
}
