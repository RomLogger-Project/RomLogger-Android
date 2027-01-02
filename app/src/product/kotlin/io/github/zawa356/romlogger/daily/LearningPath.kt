package io.github.zawa356.romlogger.daily

import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.addon.LearningCsv
import io.github.zawa356.romlogger.core.vehicle.addon.LearningHistory
import io.github.zawa356.romlogger.core.vehicle.addon.LearningMissing
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRanges
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesHost
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesState
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesStore
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReader
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReading
import io.github.zawa356.romlogger.core.vehicle.addon.LearningTrigger
import io.github.zawa356.romlogger.core.vehicle.addon.LearningUpload
import io.github.zawa356.romlogger.core.vehicle.addon.LearningValues
import io.github.zawa356.romlogger.core.vehicle.addon.VehicleAddons
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.vehicle.LearningUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.learningMissingText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.util.UUID

/** What [LearningPath] needs from [DailyVehicleFeature]. */
internal interface LearningHost {
    fun catalog(): ProductCatalog?
    /** Notes the ECU as connected and returns its salted hash. */
    fun ecuKey(init: SsmInitResponse): String
    /** ID of the vehicle in use. */
    fun vehicle(): String
    fun files(vehicleId: String): DefinitionFiles
    fun connectionOf(vehicleId: String): ConnectionScope?
    val apiFactory: AgentApiFactory
    fun requestSync()
    fun connection(): ConnectionScope?
    /** Run being recorded. */
    fun runId(): String?
    /** See [FaultCodePath.onKLine]. */
    fun onKLine(catalog: ProductCatalog, synthetic: Boolean, use: (VehicleTransport) -> String?): String?
}

/**
 * Learned values of the vehicles that have an add-on for them: read when a recording starts and from the
 * button, never while recording. A vehicle has the add-on once its registration on the Server has reached
 * this device; the synthetic ECU always has it.
 */
internal class LearningPath(
    private val ui: MutableStateFlow<VehicleUi>,
    private val scope: CoroutineScope,
    private val sequencer: RunSequencer,
    private val host: LearningHost,
) : LearningRangesHost {
    /** One per vehicle: reading and sending, which run at the same time, write the same file. */
    private inner class Vehicle(val id: String) {
        val history = LearningHistory(host.files(id))
        val upload = LearningUpload(history, { host.connectionOf(id) }, host.apiFactory, SystemClock) { if (id == host.vehicle()) refresh(host.catalog()) }
    }

    private val vehicles = HashMap<String, Vehicle>()
    private fun vehicle(id: String = host.vehicle()): Vehicle = synchronized(vehicles) { vehicles.getOrPut(id) { Vehicle(id) } }

    /** Where a reading goes, fixed at its start: a late end never writes to or is sent as another vehicle. */
    private inner class Target { val vehicle = vehicle(); val registration = host.connectionOf(vehicle.id)?.takeIf { it.isTokenBound }?.registrationKey }

    private val synthetic: Boolean get() = ui.value.mode == VehicleSourceMode.SYNTHETIC_SSM

    private class Ready(val reader: LearningReader, val ranges: LearningRanges, val addonId: String)

    private fun ranges(synthetic: Boolean): LearningRanges? =
        if (synthetic) SyntheticProductDefinition.LEARNING_RANGES else LearningRangesStore(host.files(host.vehicle())).load()

    /** Null = this vehicle has no such add-on, or nothing can be read with its definition. */
    private fun ready(catalog: ProductCatalog?, synthetic: Boolean): Ready? {
        if (catalog == null || catalog.summary.synthetic != synthetic) return null
        val ranges = ranges(synthetic) ?: return null
        val addon = VehicleAddons.find(ranges.addonId) ?: return null
        return Ready(LearningReader.of(catalog.definition, addon.learning ?: return null) ?: return null, ranges, addon.id)
    }

    @Synchronized
    fun onVehicleChanged() {
        ui.update { it.copy(learning = LearningUi()) }
    }

    fun onVehicleRemoved(id: String) {
        synchronized(vehicles) { vehicles.remove(id) }?.history?.close()
    }

    /** See [LearningUpload.runOnce]. */
    fun send(vehicleId: String): Boolean = vehicle(vehicleId).upload.runOnce()

    @Synchronized
    fun refresh(catalog: ProductCatalog?) {
        val synthetic = synthetic
        val ranges = if (ui.value.mode.obd) null else ranges(synthetic)
        val addon = ranges?.let { VehicleAddons.find(it.addonId) }?.takeIf { it.learning != null }
        val history = vehicle().history
        // Synthetic and measured values are never shown together.
        val readings = if (addon == null) emptyList() else history.all().filter { it.synthetic == synthetic && it.addonId == addon.id }.asReversed()
        val readable = ready(catalog, synthetic) != null
        ui.update { u ->
            u.copy(learning = u.learning.copy(addonName = addon?.name, readable = readable, readings = readings,
                changed = readings.associate { it.id to it.changedSince(history.before(it)) },
                unconfirmed = readings.filter { it.addressUnconfirmed(ranges) }.map { it.id }.toSet()))
        }
    }

    /** Runs on the link of a starting recording after the ECU was identified; null when there is nothing to read. */
    fun atRunStart(catalog: ProductCatalog, synthetic: Boolean): ((SsmReader, () -> Boolean) -> Unit)? {
        val ready = ready(catalog, synthetic) ?: return null
        val target = Target()
        return { reader, active ->
            ready.reader.read(reader, ready.ranges, active)?.let { v ->
                val said = keep(v, ready, target, reader.lastInit, synthetic, LearningTrigger.RUN_START)
                ui.update { it.copy(learning = it.learning.copy(message = said)) }
                refresh(catalog)
            }
        }
    }

    /** Returns what to tell the owner, or null. */
    private fun keep(v: LearningValues, ready: Ready, target: Target, init: SsmInitResponse?, synthetic: Boolean, trigger: LearningTrigger): String? {
        if (v.empty || init == null) return nothingRead(v)
        val saved = target.vehicle.history.add(LearningReading(UUID.randomUUID().toString(), SystemClock.nowMs(), ready.addonId, synthetic, trigger,
            if (trigger == LearningTrigger.RUN_START) host.runId() else null, host.ecuKey(init), v, target.registration))
        return if (saved) null else tr("読み取りましたが、端末に保存できませんでした")
    }

    /** Nothing is stored then, so this is the only place that tells why. */
    private fun nothingRead(v: LearningValues): String {
        val knock = v.knockMissing ?: LearningMissing.NO_ANSWER
        val airFuel = v.airFuelMissing ?: LearningMissing.NO_ANSWER
        if (knock == LearningMissing.NO_ANSWER && airFuel == knock) return tr("学習値を読み取れませんでした。イグニッションがONか確認してください")
        return if (knock == airFuel) learningMissingText(knock)
        else tr("ノック学習: {0}", learningMissingText(knock)) + "\n" + tr("空燃比学習: {0}", learningMissingText(airFuel))
    }

    @Synchronized
    fun read() {
        if (ui.value.busy || ui.value.mode.obd) return
        if (!sequencer.tryBeginMaintenance()) { message(tr("記録を停止してから操作してください")); return }
        ui.update { it.copy(busy = true, learning = it.learning.copy(working = true, message = null)) }
        scope.launch {
            val said = try { readOnce() } catch (_: Exception) { tr("アダプターに接続できませんでした") }
            try { refresh(host.catalog()) } finally {
                ui.update { it.copy(busy = false, learning = it.learning.copy(working = false, message = said)) }
                sequencer.endMaintenance()
                host.requestSync()
            }
        }
    }

    private fun readOnce(): String? {
        val synthetic = synthetic
        val catalog = host.catalog() ?: return tr("定義ファイルが読み込まれていません")
        val target = Target()
        return host.onKLine(catalog, synthetic) { transport ->
            val ready = ready(catalog, synthetic) ?: return@onKLine tr("この定義XMLには学習値の項目がありません")
            val reader = SsmReader(transport, SystemClock)
            // The first request may fall into the rest of an earlier answer.
            val init = (1..INIT_ATTEMPTS).firstNotNullOfOrNull { (reader.init() as? SsmOutcome.Ok)?.value }
            keep(ready.reader.read(reader, ready.ranges)!!, ready, target, init, synthetic, LearningTrigger.MANUAL)
        }
    }

    /** Writes reading [id] to the file the owner picked. */
    fun saveCsv(id: String, open: () -> OutputStream?) {
        val history = vehicle().history
        scope.launch {
            val saved = runCatching {
                val r = history.all().first { it.id == id }
                open()!!.use { it.write(LearningCsv.of(r).toByteArray()) }
            }.isSuccess
            message(if (saved) tr("CSV を保存しました") else tr("CSV を保存できませんでした"))
        }
    }

    private fun message(m: String) = ui.update { it.copy(learning = it.learning.copy(message = m)) }

    // ---- LearningRangesHost ---------------------------------------------------------------

    override fun wanted(): Boolean = !ui.value.mode.obd
    override fun current(): LearningRanges? = LearningRangesStore(host.files(host.vehicle())).load()

    override fun replace(scope: ConnectionScope, ranges: LearningRanges?): Boolean {
        // The files first: if they already belong to another vehicle, so does the connection.
        val store = LearningRangesStore(host.files(host.vehicle()))
        if (host.connection() != scope || !store.save(ranges)) return false
        refresh(host.catalog())
        return true
    }

    override fun onState(state: LearningRangesState) = ui.update { it.copy(learning = it.learning.copy(registration = state)) }

    private companion object { const val INIT_ATTEMPTS = 2 }
}
