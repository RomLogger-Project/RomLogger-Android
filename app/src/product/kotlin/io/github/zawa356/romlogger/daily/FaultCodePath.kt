package io.github.zawa356.romlogger.daily

import android.content.SharedPreferences
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearResult
import io.github.zawa356.romlogger.core.vehicle.faults.FaultCodeReader
import io.github.zawa356.romlogger.core.vehicle.faults.FaultCodeSession
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEvent
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEventKind
import io.github.zawa356.romlogger.core.vehicle.faults.FaultHistory
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.faults.FaultProblem
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadResult
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.core.vehicle.faults.clearFaults
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.j2534.product.ObdSession
import io.github.zawa356.romlogger.vehicle.FaultUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What [FaultCodePath] needs from [DailyVehicleFeature]. */
internal interface FaultCodeHost {
    fun catalog(): ProductCatalog?
    /** Opens the attached, permitted OpenPort; null when there is none. */
    fun usbOpener(): (() -> UsbBulkIo)?
    /** Notes the ECU as connected and returns its salted hash. */
    fun ecuKey(init: SsmInitResponse): String
    /** The OBD modes. */
    val obd: ObdVehiclePath
}

/**
 * Trouble codes over the K-line and, by [ObdVehiclePath], over OBD-II: read when a recording starts and from the button, cleared only from the
 * button. The button actions open a link of their own under the rules of a manual run (acknowledgement, one
 * link at a time, firmware, pin 16) and hold off a recording and a change of vehicle meanwhile. The history and
 * the permission to clear belong to the vehicle in use.
 */
internal class FaultCodePath(
    private val ui: MutableStateFlow<VehicleUi>,
    private val prefs: () -> SharedPreferences,
    private val scope: CoroutineScope,
    private val access: DailyVehicleAccess,
    private val sequencer: RunSequencer,
    private val openHistory: () -> FaultHistory,
    private val host: FaultCodeHost,
) {
    @Volatile private var history = openHistory()
    private val riskyAllowed: Boolean get() = prefs().getBoolean(KEY_RISKY, false)
    private val synthetic: Boolean get() = ui.value.mode.let { it == VehicleSourceMode.SYNTHETIC_SSM || it.obd && host.obd.syntheticSelected }

    fun setRiskyAllowed(allowed: Boolean) {
        prefs().edit().putBoolean(KEY_RISKY, allowed).apply()
        update { it.copy(riskyAllowed = allowed) }
    }

    /** Nothing of the vehicle before stays: neither its codes nor its permission to clear. */
    @Synchronized
    fun onVehicleChanged() {
        history = openHistory()
        update { FaultUi(riskyAllowed = riskyAllowed) }
    }

    @Synchronized
    fun refresh(catalog: ProductCatalog?) {
        // Synthetic and measured codes are never shown together, nor are Subaru's own and those of OBD-II.
        val synthetic = synthetic
        val obd = ui.value.mode.obd
        val events = history.all().filter { it.synthetic == synthetic && (it.readout.obd != null) == obd }
        update {
            it.copy(readable = if (obd) host.obd.faultsReadable else catalog?.let { c -> FaultCodeReader.of(c.definition) } != null, latest = FaultHistory.latest(events),
                history = events.asReversed(), riskyAllowed = riskyAllowed)
        }
    }

    /** Runs on the link of a starting recording after the ECU was identified; null when there is nothing to read. */
    fun atRunStart(catalog: ProductCatalog, synthetic: Boolean): ((SsmReader) -> Unit)? {
        val codes = FaultCodeReader.of(catalog.definition) ?: return null
        val history = history // a late end of this run never writes to another vehicle
        return { reader ->
            val init = reader.lastInit
            when (val r = codes.read(reader)) {
                is SsmOutcome.Ok -> if (init != null) {
                    history.add(event(FaultEventKind.READ, host.ecuKey(init), synthetic, r.value))
                    update { it.copy(message = null) }
                }
                is SsmOutcome.Failed -> update { it.copy(message = text(FaultProblem.ECU_NO_ANSWER)) }
            }
            refresh(catalog)
        }
    }

    /** The same for a recording over OBD-II. */
    fun atObdRunStart(synthetic: Boolean): (ObdSession) -> Unit {
        val history = history
        return { session ->
            val r = try { session.faults?.read() } catch (_: Exception) { FaultReadResult.Failed(FaultProblem.ECU_NO_ANSWER) }
            if (r != null) {
                // A link that ended meanwhile has not told everything.
                val readout = (r as? FaultReadResult.Read)?.readout?.takeIf { session.alive }
                if (readout != null) history.add(event(FaultEventKind.READ, OBD_KEY, synthetic, readout))
                update { it.copy(message = if (readout == null) text(FaultProblem.ECU_NO_ANSWER) else null) }
                refresh(null)
            }
        }
    }

    fun read() = withLink { session, ecu, synthetic, _ ->
        when (val r = session.read()) {
            is FaultReadResult.Failed -> text(r.problem)
            is FaultReadResult.Read -> {
                val saved = history.add(event(FaultEventKind.READ, ecu, synthetic, r.readout))
                if (saved) null else tr("読み取りましたが、端末に保存できませんでした")
            }
        }
    }

    fun clear(confirmed: Set<String>) = withLink { session, ecu, synthetic, linkValid ->
        var saved = false
        val result = session.clearFaults(confirmed, allowed = { riskyAllowed && linkValid() }, save = { before ->
            history.add(event(FaultEventKind.CLEAR_UNKNOWN, ecu, synthetic, before)).also { saved = it }
        })
        when (result) {
            FaultClearResult.Accepted -> { history.finishClear(FaultEventKind.CLEAR_ACCEPTED); null }
            FaultClearResult.Unknown -> null
            is FaultClearResult.NotSent -> { if (saved) history.finishClear(null); text(result.problem) }
        }
    }

    /** [action] returns what to tell the owner, or null. The other vehicle actions wait (`busy`) meanwhile. */
    @Synchronized
    private fun withLink(action: LinkAction) {
        if (ui.value.busy) return
        if (!sequencer.tryBeginMaintenance()) { message(tr("記録を停止してから操作してください")); return }
        ui.update { it.copy(busy = true, faults = it.faults.copy(working = true, message = null)) }
        scope.launch {
            val message = try { run(action) } catch (e: Exception) { tr("アダプターに接続できませんでした") }
            // Shown before the vehicle can be changed again.
            try { refresh(host.catalog()) } finally {
                ui.update { it.copy(busy = false, faults = it.faults.copy(working = false, message = message)) }
                sequencer.endMaintenance()
            }
        }
    }

    private fun run(action: LinkAction): String? {
        val synthetic = synthetic
        if (ui.value.mode.obd) return host.obd.withFaults { link, valid -> action(link, OBD_KEY, synthetic, valid) }
        val catalog = host.catalog() ?: return tr("定義ファイルが読み込まれていません")
        val codes = FaultCodeReader.of(catalog.definition) ?: return tr("この定義XMLには故障コードがありません")
        return onKLine(catalog, synthetic) { transport, valid ->
            val session = FaultCodeSession(transport, catalog, codes, SystemClock)
            val init = session.connect() ?: return@onKLine text(FaultProblem.ECU_NO_ANSWER)
            action(session, host.ecuKey(init), synthetic, valid)
        }
    }

    /** Opens a link of its own for a button and runs [use] on it. Only inside a maintenance of the sequencer; returns what to tell the owner. */
    fun onKLine(catalog: ProductCatalog, synthetic: Boolean, use: (VehicleTransport, () -> Boolean) -> String?): String? {
        if (catalog.summary.synthetic != synthetic) {
            return if (synthetic) tr("合成 ECU モードでは合成定義を使います") else tr("合成定義では実車を読み取りません")
        }
        if (synthetic) return DailyCatalogBridge.syntheticFaultTransport(SystemClock).use { use(it) { true } }
        val usb = host.usbOpener() ?: return tr("OpenPort が接続されていないか、USB の使用許可がありません")
        val auth = when (val r = access.authorizeRun(RunStartTrigger.MANUAL, usbAutoStartEnabled = false)) {
            is DailyVehicleAccess.Result.Refused -> return r.reason
            is DailyVehicleAccess.Result.Authorized -> r.authorization
        }
        try {
            return DailyVehicleTransportFactory(auth, SystemClock, openUsb = usb).open().use { t -> use(t) { !auth.isRevoked } }
        } finally {
            access.endRun(auth.runToken)
        }
    }

    private fun event(kind: FaultEventKind, ecu: String, synthetic: Boolean, readout: FaultReadout) =
        FaultEvent(SystemClock.nowMs(), kind, ecu, synthetic, readout)

    private fun update(change: (FaultUi) -> FaultUi) = ui.update { it.copy(faults = change(it.faults)) }
    private fun message(m: String) = update { it.copy(message = m) }

    companion object {
        private const val KEY_RISKY = "risky_operations"

        /** The car tells no name of its ECU that could stay on the device; the history belongs to one vehicle anyway. */
        private const val OBD_KEY = "obd"

        fun text(p: FaultProblem): String = when (p) {
            FaultProblem.ECU_NO_ANSWER -> tr("読み取れませんでした。イグニッションがONか確認してください")
            FaultProblem.NOT_ALLOWED -> tr("消去しませんでした。「危険な操作を許可」がオフです")
            FaultProblem.CODES_CHANGED -> tr("消去しませんでした。コードが表示と違います。読み直してください")
            FaultProblem.MOTION_UNKNOWN -> tr("消去しませんでした。回転数と車速を確認できません")
            FaultProblem.NOT_AT_REST -> tr("消去しませんでした。停車してエンジンを止め、イグニッションをONにしてください")
            FaultProblem.NOT_SAVED -> tr("消去しませんでした。今のコードを端末に保存できません")
            FaultProblem.LINK_REFUSED -> tr("消去しませんでした。アダプターとの接続が切れました")
            FaultProblem.ECU_REFUSED -> tr("消去されませんでした。ECU が受け付けませんでした")
            FaultProblem.INCOMPLETE -> tr("消去しませんでした。読み取れなかったコードがあります")
            FaultProblem.NOT_SUPPORTED -> tr("消去しませんでした。この車とアダプターでは消去に対応していません")
        }
    }
}

/** On an open link: how it reads and clears, the key of the ECU for the history, synthetic or not, whether the link may still be used. */
private typealias LinkAction = (FaultLink, String, Boolean, () -> Boolean) -> String?
