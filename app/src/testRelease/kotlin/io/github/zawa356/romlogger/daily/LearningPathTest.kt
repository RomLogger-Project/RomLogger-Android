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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.LiveScopedAgentApi
import io.github.zawa356.romlogger.core.sync.WireLearningReading
import io.github.zawa356.romlogger.core.sync.WireStatusResult
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.addon.LearningHistory
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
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

    /** Two registered vehicles; the first one's reading is sent while the second one is in use. */
    @Test fun aReadingIsSentAsTheVehicleItWasMadeWith() {
        val seen = CopyOnWriteArrayList<Triple<String, String, String>>()
        fun scope(v: String) = ConnectionScope("https://s.example", "token-$v", "device-$v", "vehicle-$v", "https://s.example")
        var active = "1"
        val files = HashMap<String, InMemoryDefinitionFiles>()
        val catalog = DefinitionProductCatalog.build(LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().inputStream()), "synthetic.xml", 0, synthetic = true)
        val path = LearningPath(MutableStateFlow(VehicleUi(mode = VehicleSourceMode.SYNTHETIC_SSM)), CoroutineScope(Dispatchers.Unconfined), RunSequencer(), object : LearningHost {
            override fun catalog() = catalog
            override fun ecuKey(init: SsmInitResponse) = "e"
            override fun vehicle() = active
            override fun files(vehicleId: String) = files.getOrPut(vehicleId) { InMemoryDefinitionFiles() }
            override fun connectionOf(vehicleId: String) = if (vehicleId == "3") null else scope(vehicleId)
            override val apiFactory = AgentApiFactory { sc ->
                object : AgentApi by LiveScopedAgentApi({ null }, { error("unused") }) {
                    override fun putLearningReading(readingId: String, req: WireLearningReading) =
                        ApiResult.Ok(201, WireStatusResult("recorded")).also { seen += Triple(sc.token, req.deviceId, req.vehicleId) }
                }
            }
            override fun requestSync() {}
            override fun connection() = connectionOf(active)
            override fun runId(): String? = null
            override fun onKLine(catalog: ProductCatalog, synthetic: Boolean, use: (VehicleTransport) -> String?) = DailyCatalogBridge.syntheticFaultTransport(SystemClock).use(use)
        })
        for (v in listOf("1", "2", "3")) { active = v; path.onVehicleChanged(); path.read() }
        for (v in listOf("1", "2", "3", "1")) assertFalse(path.send(v))
        assertEquals(listOf("1", "2").map { Triple("token-$it", "device-$it", "vehicle-$it") }, seen)
        assertEquals("kept, but never sent: it had no registration", false, LearningHistory(files["3"]!!).all().single().pending)
    }

    /** A definition of another ECU, as if it were a real one. */
    private fun catalogFor(romId: String): DefinitionProductCatalog {
        fun item(id: String, at: String, expr: String) = """<ecuparam id="$id" name="$id"><ecu id="$romId"><address length="4">0x$at</address></ecu>
            <conversions><conversion units="u" expr="$expr" storagetype="float"/></conversions></ecuparam>"""
        val xml = """<?xml version="1.0"?><logger version="t"><protocols><protocol id="SSM"><parameters>
            <parameter id="P2" name="Coolant"><address>0x000008</address><conversions><conversion units="C" expr="x-40"/></conversions></parameter>
            </parameters><ecuparams>${item("E44", "FF7000", "x")}${item("E31", "FF7100", "x")}${item("E41", "FF7200", "x")}</ecuparams></protocol></protocols></logger>"""
        return DefinitionProductCatalog.build(LoggerDefinitionParser().parse(xml.toByteArray().inputStream()), "test.xml", 0, synthetic = false)
    }

    private fun messageAfterRead(catalogRomId: String, registeredRomId: String, silent: Boolean = false): String? {
        val files = InMemoryDefinitionFiles()
        LearningRangesStore(files).save(SyntheticProductDefinition.LEARNING_RANGES.copy(revision = "a".repeat(64), romId = registeredRomId))
        val catalog = catalogFor(catalogRomId)
        val ui = MutableStateFlow(VehicleUi(mode = VehicleSourceMode.OPENPORT))
        val path = LearningPath(ui, CoroutineScope(Dispatchers.Unconfined), RunSequencer(), object : LearningHost {
            override fun catalog() = catalog
            override fun ecuKey(init: SsmInitResponse) = "e"
            override fun vehicle() = "1"
            override fun files(vehicleId: String) = files
            override fun connectionOf(vehicleId: String) = null
            override val apiFactory = AgentApiFactory { error("not registered") }
            override fun requestSync() {}
            override fun connection() = null
            override fun runId(): String? = null
            override fun onKLine(catalog: ProductCatalog, synthetic: Boolean, use: (VehicleTransport) -> String?): String? {
                val ecu = DailyCatalogBridge.syntheticFaultTransport(SystemClock)
                return (if (!silent) ecu else object : VehicleTransport by ecu { override fun read(buffer: ByteArray, timeoutMs: Int) = 0 }).use(use)
            }
        })
        path.read()
        assertTrue(LearningHistory(files).all().isEmpty())
        return ui.value.learning.message
    }

    @Test fun whenNothingWasReadTheReasonOfEachPartIsShown() {
        val rom = SyntheticProductDefinition.ROM_ID_HEX
        val other = "0123456789"
        assertEquals("ノック学習: 登録された ROM ID が、つないだ ECU と違います。Web の登録を確かめてください\n空燃比学習: この定義XMLには、この ECU の番地がありません",
            messageAfterRead(other, other))
        assertEquals("この定義XMLには、この ECU の番地がありません", messageAfterRead(other, rom))
        assertEquals("学習値を読み取れませんでした。イグニッションがONか確認してください", messageAfterRead(rom, rom, silent = true))
    }
}
