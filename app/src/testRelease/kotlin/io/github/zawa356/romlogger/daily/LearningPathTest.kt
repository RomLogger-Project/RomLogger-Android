package io.github.zawa356.romlogger.daily

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.vehicle.product.DirectoryDefinitionFiles
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesStore
import io.github.zawa356.romlogger.core.vehicle.addon.LearningTrigger
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Learned values through the product's [DailyVehicleFeature] with the SYNTHETIC ECU; no adapter, no car. */
@RunWith(RobolectricTestRunner::class)
class LearningPathTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val graph = AppGraph(app)

    @Before fun clean() {
        app.getSharedPreferences("daily_vehicle", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "learning").deleteRecursively()
        graph.runStartTrigger = RunStartTrigger.MANUAL
    }

    private fun DailyVehicleFeature.untilUi(what: String, f: (VehicleUi) -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!f(ui.value)) { if (System.nanoTime() > end) throw AssertionError("not reached: $what ${ui.value.learning}"); Thread.sleep(10) }
    }

    private fun DailyVehicleFeature.synthetic() {
        setDebugMode(true); setSourceMode(VehicleSourceMode.SYNTHETIC_SSM); loadSyntheticDefinition()
        untilUi("definition") { it.learning.readable && !it.busy }
    }

    private fun DailyVehicleFeature.action(f: () -> Unit) { f(); untilUi("done") { !it.learning.working && !it.busy } }

    private fun store() = LearningRangesStore(DirectoryDefinitionFiles(graph.vehicles.directory("learning")))

    @Test fun aRunReadsThemOnceBeforeItsFirstValues() {
        val v = DailyVehicleFeature(graph); v.synthetic()
        val seen = CopyOnWriteArrayList<RawObservation>()
        val b = v.ecuBindings(listOf("ecu.coolant_temp"), 5.0, remoteSwitch = false).single()
        b.source.start(b.request) { seen += it }
        v.untilUi("values") { seen.isNotEmpty() }
        val r = v.ui.value.learning.readings.single()
        assertTrue(r.synthetic && r.trigger == LearningTrigger.RUN_START && r.values.knock != null && r.values.airFuel != null)
        assertEquals("the trouble codes too", 1, v.ui.value.faults.history.size)
        b.source.stop(); v.onRunEnded()
    }

    @Test fun theButtonReadsOnlyWhileNothingIsRecordedAndTheCsvIsWritten() {
        val v = DailyVehicleFeature(graph); v.synthetic()
        graph.runSequencer.requestStart(object : RunSequencer.Callbacks {
            override fun start(attempt: RunSequencer.Attempt) {}
            override fun cancelled(attempt: RunSequencer.Attempt) {}
            override fun failed(attempt: RunSequencer.Attempt, error: Throwable) {}
        }) {}
        v.action { v.readLearning() }
        assertEquals("記録を停止してから操作してください", v.ui.value.learning.message)
        graph.runSequencer.requestStop { _, _ -> }
        assertTrue(graph.runSequencer.awaitIdle())
        v.action { v.readLearning() }
        assertNull(v.ui.value.learning.message)
        val r = v.ui.value.learning.readings.single()
        assertEquals(LearningTrigger.MANUAL, r.trigger)
        assertNull(r.runId)

        val file = File(app.cacheDir, "l.csv")
        v.saveLearningCsv(r.id, Uri.fromFile(file))
        v.untilUi("saved") { it.learning.message == "CSV を保存しました" }
        assertTrue(file.readText().startsWith("Learning Table Values\r\n"))
        assertFalse(SyntheticProductDefinition.LEARNING_RANGES.romId in file.readText())
    }

    @Test fun aRealVehicleHasItOnlyWithTheRegistrationAndNeverTheSyntheticReadings() {
        val v = DailyVehicleFeature(graph); v.synthetic()
        v.action { v.readLearning() }
        v.setSourceMode(VehicleSourceMode.OPENPORT)
        v.untilUi("not registered") { it.learning.addonName == null }
        assertTrue(store().save(SyntheticProductDefinition.LEARNING_RANGES.copy(revision = "a".repeat(64))))
        val registered = DailyVehicleFeature(graph)
        registered.untilUi("registered") { it.learning.addonName != null }
        assertTrue(registered.ui.value.learning.readings.isEmpty())
        registered.action { registered.readLearning() }
        assertEquals("合成定義では実車を読み取りません", registered.ui.value.learning.message)
        registered.setSourceMode(VehicleSourceMode.ELM327_BLUETOOTH)
        registered.untilUi("not for OBD-II") { it.learning.addonName == null }
    }

    @Test fun everythingBelongsToTheVehicleAndGoesWithIt() {
        val v = DailyVehicleFeature(graph); v.synthetic()
        v.action { v.readLearning() }
        val b = graph.vehicles.add("B")
        graph.vehicles.activate(b); v.onVehicleChanged()
        assertTrue(v.ui.value.learning.readings.isEmpty() && v.ui.value.learning.addonName == null)
        v.synthetic()
        v.action { v.readLearning() }
        v.action { v.readLearning() }
        assertEquals(2, v.ui.value.learning.readings.size)
        graph.vehicles.activate("1"); v.onVehicleChanged()
        v.untilUi("the first one's") { it.learning.readings.size == 1 }
        graph.vehicles.remove(b); v.onVehicleRemoved(b)
        assertFalse(graph.vehicles.directory("learning", b).exists())
    }
}
