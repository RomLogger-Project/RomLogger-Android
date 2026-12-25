package io.github.zawa356.romlogger.daily

import android.content.SharedPreferences
import io.github.zawa356.romlogger.bluetooth.BtDevice
import io.github.zawa356.romlogger.bluetooth.BtLinkKind
import io.github.zawa356.romlogger.bluetooth.BtPolicy
import io.github.zawa356.romlogger.bluetooth.BtProblem
import io.github.zawa356.romlogger.bluetooth.ObdBluetooth
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.profile.ProfileLimits
import io.github.zawa356.romlogger.core.diagnostics.DefinitionFact
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.UsbPresence
import io.github.zawa356.romlogger.core.diagnostics.VehicleDiagFacts
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.daily.DailyLinkOpener
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.faults.FaultProblem
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.product.ObdCatalog
import io.github.zawa356.romlogger.j2534.product.NoAnswerOverCanException
import io.github.zawa356.romlogger.j2534.product.ObdProduct
import io.github.zawa356.romlogger.j2534.product.ObdSession
import io.github.zawa356.romlogger.j2534.product.ObdSessionFactory
import io.github.zawa356.romlogger.vehicle.BluetoothDeviceUi
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.ObdAdapterUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleStartRefused
import io.github.zawa356.romlogger.vehicle.VehicleUi
import io.github.zawa356.romlogger.vehicle.obd.LinkGuard
import io.github.zawa356.romlogger.vehicle.obd.ObdBackend
import io.github.zawa356.romlogger.vehicle.obd.ObdEcuSource
import io.github.zawa356.romlogger.vehicle.obd.ObdLinks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** The attached OpenPort as [DailyVehicleFeature] sees it (same device, permission and re-attach rules as K-line). */
internal interface ObdUsbHost {
    fun ready(): Boolean
    /** Why a recording over the USB adapter cannot start now, or null. */
    fun blocker(): String?
    /** Opens the adapter attached now. A detach has ended the authorization of a run that may not come back. */
    fun open(): UsbBulkIo
}

/**
 * rc.7: the OBD modes of [DailyVehicleFeature] ([VehicleSourceMode.obd]): items, device choice, start checks
 * and the source of a run; read only except for clearing trouble codes ([withFaults]). Everything about the K-line/SSM path stays in the feature.
 */
internal class ObdVehiclePath(
    private val ui: MutableStateFlow<VehicleUi>,
    /** Of the vehicle in use. */
    private val vehiclePrefs: () -> SharedPreferences,
    private val scope: CoroutineScope,
    private val access: DailyVehicleAccess,
    private val sequencer: RunSequencer,
    private val bluetooth: ObdBluetooth,
    private val backend: ObdBackend,
    private val usb: ObdUsbHost,
    /** The owner's logger definition, one snapshot per run ([DailyVehicleFeature]). */
    private val definition: () -> ProductCatalog?,
    /** Rebuilds the UI state ([DailyVehicleFeature.refreshUi]). */
    private val refresh: () -> Unit,
    /** For a run about to start: reads the trouble codes over its first link. */
    private val faultsAtStart: (synthetic: Boolean) -> (ObdSession) -> Unit,
) {
    // ---- items ----------------------------------------------------------------------------

    private val prefs get() = vehiclePrefs()
    private var cached: ObdCatalog? = null
    private var cachedDefinition: String? = null
    /** Items read from a real vehicle since the app started, for the catalog [verifiedFor]. */
    private val verified: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var verifiedFor: String? = null

    /** The set can change only between runs, so a run always sees one catalog. */
    @Synchronized
    fun catalog(): ObdCatalog {
        val wanted = prefs.getString(KEY_MAKER, null)
        val file = if (wanted == ObdProduct.SSM_OVER_CAN) definition() else null
        val fileId = file?.summary?.fingerprint
        cached?.takeIf { it.makerSetId == wanted && cachedDefinition == fileId }?.let { return it }
        cachedDefinition = fileId
        val c = try { if (wanted == ObdProduct.SSM_OVER_CAN) backend.ssmOverCan(file) else backend.catalog(wanted) } catch (_: IllegalArgumentException) {
            // A set this version does not have: back to the default, generic OBD-II only.
            prefs.edit().remove(KEY_MAKER).apply()
            backend.catalog(null)
        }
        cached = c
        return c
    }

    fun definitionSources(): String = backend.definitionSources()

    fun setMakerSet(id: String?) = changeWhenIdle {
        if (id != null && backend.makerSets().none { it.id == id }) return@changeWhenIdle
        prefs.edit().apply { if (id == null) remove(KEY_MAKER) else putString(KEY_MAKER, id) }.apply()
    }

    fun params(): List<VehicleParamUi> {
        val c = catalog()
        if (verifiedFor != c.fingerprint) { verified.clear(); verifiedFor = c.fingerprint }
        return c.items.map { i ->
            val trusted = i.confidence == DefinitionConfidence.STANDARD || i.confidence == DefinitionConfidence.VEHICLE_VERIFIED
            VehicleParamUi(i.parameterId, i.name, i.unit, ecuSpecific = false,
                support = when {
                    !i.readable -> ParamSupportUi.NOT_IN_DEFINITION
                    // An answer says nothing about what an unverified definition means.
                    trusted && i.parameterId in verified -> ParamSupportUi.VERIFIED
                    else -> ParamSupportUi.CANDIDATE
                },
                detail = if (!i.readable) tr("この接続では取得できません") else if (!trusted) tr("実車未確認") else null,
                kindLabel = if (trusted) "OBD" else tr("メーカー"))
        }
    }

    // ---- Bluetooth device -------------------------------------------------------------------

    @Volatile private var scanned: List<BtDevice> = emptyList()
    private val keys = LinkedHashMap<String, String>()

    @Synchronized private fun keyOf(address: String): String = keys.getOrPut(address) { "bt${keys.size + 1}" }
    @Synchronized private fun addressOf(key: String): String? = keys.entries.firstOrNull { it.value == key }?.key

    /** Debug mode only; never chosen by itself. */
    val syntheticSelected: Boolean
        get() = ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH && ui.value.debugMode && prefs.getBoolean(KEY_SYNTHETIC, false)

    private fun address(): String? = prefs.getString(KEY_ADDRESS, null)

    private fun linkChoice(): BluetoothLinkChoice =
        BluetoothLinkChoice.entries.firstOrNull { it.name == prefs.getString(KEY_LINK, null) } ?: BluetoothLinkChoice.AUTO

    fun selectDevice(key: String) {
        changeWhenIdle {
            if (key == SYNTHETIC_KEY) {
                if (ui.value.debugMode) prefs.edit().putBoolean(KEY_SYNTHETIC, true).apply()
            } else addressOf(key)?.let { prefs.edit().putString(KEY_ADDRESS, it).putBoolean(KEY_SYNTHETIC, false).apply() }
            forgetCheck()
        }
    }

    fun setLink(link: BluetoothLinkChoice) = changeWhenIdle { prefs.edit().putString(KEY_LINK, link.name).apply(); forgetCheck() }

    fun onDebugModeOff() = prefs.edit().remove(KEY_SYNTHETIC).apply()

    private fun changeWhenIdle(change: () -> Unit) {
        if (!sequencer.tryBeginMaintenance()) { message(RUN_LOCKED); return }
        try { change(); ui.update { it.copy(message = null) } } finally { sequencer.endMaintenance() }
        refresh()
    }

    /** The OBD part of the UI state. Reads the system's list of paired devices, opens nothing. */
    fun adapterUi(scanning: Boolean = ui.value.obd.scanning): ObdAdapterUi {
        val bt = ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH
        val problem = if (bt) bluetooth.problem() else null
        val paired = if (bt && problem == null) bluetooth.paired().sortedWith(compareBy({ !it.looksLikeObd }, { it.name.orEmpty() })) else emptyList()
        val known = paired + scanned.filter { s -> paired.none { it.address == s.address } }
        val chosen = address()
        val devices = ArrayList<BluetoothDeviceUi>()
        if (bt && problem == null) {
            known.mapTo(devices) { BluetoothDeviceUi(keyOf(it.address), it.name?.takeIf(String::isNotBlank) ?: tr("名前のないアダプター"), it.paired) }
            if (chosen != null && known.none { it.address == chosen }) devices += BluetoothDeviceUi(keyOf(chosen), tr("選択中のアダプター"), false)
        }
        if (bt && ui.value.debugMode) devices += BluetoothDeviceUi(SYNTHETIC_KEY, tr("合成アダプター（試験用）"), false)
        return ObdAdapterUi(devices, if (syntheticSelected) SYNTHETIC_KEY else chosen?.let(::keyOf), linkChoice(),
            permissionMissing = problem == BtProblem.NO_PERMISSION, bluetoothOff = problem == BtProblem.OFF, scanning = scanning,
            makerSets = backend.makerSets(), makerSetId = catalog().makerSetId)
    }

    fun scan() {
        if (!sequencer.tryBeginMaintenance()) { message(RUN_LOCKED); return }
        ui.update { it.copy(busy = true, message = null, obd = it.obd.copy(scanning = true)) }
        scope.launch {
            var problem: String? = null
            try {
                scanned = bluetooth.scan(SCAN_S)
                if (scanned.isEmpty()) problem = tr("アダプターが見つかりません")
            } catch (_: Exception) {
                problem = bluetooth.problem()?.text ?: tr("検索できませんでした")
            } finally {
                sequencer.endMaintenance()
                ui.update { it.copy(busy = false, message = problem, obd = it.obd.copy(scanning = false)) }
            }
            refresh()
        }
    }

    // ---- connection check ---------------------------------------------------------------------

    /** Result of the last check or of the newest open of a run. */
    @Volatile private var checked: Seen? = null

    private fun forgetCheck() {
        checked = null
        if (ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH) ui.update { it.copy(adapterLine = NOT_CHECKED, adapterOk = false) }
    }

    /** The mode was changed from or to one of the OBD modes: the line of the other one says nothing any more. */
    fun onModeChanged(adapterLine: String) {
        checked = null
        ui.update { it.copy(adapterLine = adapterLine, adapterOk = false) }
    }

    /** What was read from, or checked for, the previous vehicle says nothing about this one. */
    fun onVehicleChanged() {
        verified.clear()
        checked = null
    }

    /** Asks the Bluetooth adapter who it is; nothing is sent to the vehicle. */
    fun checkBluetooth() {
        if (syntheticSelected) { ui.update { it.copy(adapterLine = tr("合成アダプターです"), adapterOk = true) }; return }
        val target = target()
        if (target == null) { ui.update { it.copy(adapterLine = bluetoothBlocker() ?: NOT_CHECKED, adapterOk = false) }; return }
        if (!sequencer.tryBeginMaintenance()) { message(RUN_LOCKED); return }
        checked = Seen(DiagIssue.ADAPTER_CHECKING)
        ui.update { it.copy(busy = true, adapterLine = tr("確認中…"), adapterOk = false) }
        scope.launch {
            var line = tr("接続できませんでした。アダプターの電源と差し込みを確認してください")
            var ok = false
            val release = access.tryAcquireAdapter(DailyVehicleLimits.LINK_HANDOVER_MS)
            try {
                if (release == null) line = tr("アダプターを使用中です")
                else {
                    val text = backend.identifyElm327(bluetooth.open(target.first, target.second, LinkGuard()))
                    val version = Regex("ELM327 v[0-9]+\\.[0-9]+[a-z]?", RegexOption.IGNORE_CASE).find(text)?.value
                    line = tr("接続できました") + (version?.let { tr("（{0}）", it) } ?: "")
                    ok = true
                }
            } catch (_: Exception) {
                // The reason may name the device: the fixed text above is shown instead.
            } finally {
                release?.invoke()
                checked = Seen(if (ok) null else DiagIssue.ADAPTER_BLUETOOTH_FAILED)
                sequencer.endMaintenance()
                ui.update { it.copy(busy = false, adapterLine = line, adapterOk = ok) }
            }
            refresh()
        }
    }

    // ---- start ----------------------------------------------------------------------------------

    private fun target(): Pair<String, BtLinkKind>? {
        val a = address() ?: return null
        if (bluetoothBlocker() != null) return null
        return a to BtPolicy.linkKind(bluetooth.paired().firstOrNull { it.address == a }, linkChoice())
    }

    private fun bluetoothBlocker(): String? {
        bluetooth.problem()?.let { return it.text }
        val a = address() ?: return tr("Bluetooth のアダプターが選ばれていません")
        val device = bluetooth.paired().firstOrNull { it.address == a }
        return if (device == null && BtPolicy.linkKind(null, linkChoice()) == BtLinkKind.CLASSIC) tr("端末の Bluetooth 設定で、アダプターをペアリングしてください") else null
    }

    /** Why the chosen set cannot be read with this adapter and definition, or null. */
    private fun setBlocker(): String? = when (catalog().makerSetId) {
        ObdProduct.SSM_OVER_CAN -> definition().let { d ->
            when {
                d == null -> tr("定義XMLが読み込まれていません（設定 > 車両）")
                d.summary.synthetic && !syntheticSelected -> tr("合成定義では実車を読み取りません")
                else -> null
            }
        }
        ObdProduct.J1939 -> tr("J1939 は ELM327 のアダプターで使ってください").takeIf { ui.value.mode == VehicleSourceMode.OPENPORT_CAN }
        else -> null
    }

    fun startBlockers(): List<String> {
        if (syntheticSelected) return listOfNotNull(setBlocker())
        return listOfNotNull(tr("車両読取の安全確認（初回のみ）").takeIf { !access.acknowledgement.isAcknowledged },
            if (ui.value.mode == VehicleSourceMode.OPENPORT_CAN) usb.blocker() else bluetoothBlocker(), setBlocker())
    }

    class Bound(val binding: SourceBinding, val authorization: DailyRunAuthorization?)

    /** The source of a run about to start; [VehicleStartRefused] with a text for the user otherwise. */
    fun bind(ids: List<String>, targetHz: Double, trigger: RunStartTrigger, usbAutoStart: Boolean): Bound {
        val bt = ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH
        val cat = catalog()
        val items = cat.items.associateBy { it.parameterId }
        val limits = ProfileLimits()
        when {
            ids.isEmpty() || ids.distinct().size != ids.size -> refuse(tr("ECU 項目の指定が不正です"))
            ids.size > limits.maxEcuParameters -> refuse(tr("ECU 項目が多すぎます（{0} > {1}）", ids.size, limits.maxEcuParameters))
            targetHz != AcquisitionRequest.FASTEST && targetHz !in limits.ecuHz -> refuse(tr("取得周期 {0} Hz は使えません", targetHz))
            ids.any { it !in items } -> refuse(tr("この接続では使えない項目があります。計測する項目を選び直してください"))
            ids.none { items.getValue(it).readable } -> refuse(tr("この接続で読める項目がありません。計測する項目を選び直してください"))
        }
        val synthetic = syntheticSelected
        // There is no sign that a drive began, so nobody but the owner starts it.
        if (bt && !synthetic && trigger != RunStartTrigger.MANUAL && trigger != RunStartTrigger.REMOTE_REQUEST) {
            refuse(tr("Bluetooth では自動で開始しません。開始ボタンを押してください"))
        }
        startBlockers().firstOrNull()?.let { refuse(tr("開始できません: {0}", it)) }
        val target = if (bt && !synthetic) target() ?: refuse(tr("Bluetooth のアダプターを確認してください")) else null
        val auth = if (synthetic) null else when (val r = access.authorizeRun(trigger, usbAutoStart)) {
            is DailyVehicleAccess.Result.Authorized -> r.authorization
            is DailyVehicleAccess.Result.Refused -> refuse(r.reason)
        }
        val links = if (auth == null) SyntheticLinks(backend.synthetic(cat)) else vehicleLinks(cat, auth, target)
        val run = Run(auth, synthetic)
        var readFaults: ((ObdSession) -> Unit)? = faultsAtStart(synthetic)
        val source = ObdEcuSource(links, cat, scope, if (synthetic) Provenance.SYNTHETIC else Provenance.MEASURED, SystemClock,
            // The USB calls are short; cutting them would leave the CAN channel open in the adapter. Over Bluetooth nothing needs closing.
            stopGraceMs = if (bt) 0 else 3_000,
            maxTargetHz = limits.ecuHz.endInclusive,
            onOpened = { s ->
                run.opened = Seen(null)
                showAdapter(s)
                // Not again after a reconnect.
                readFaults?.let { readFaults = null; it(s) }
            },
            onOpenFailed = { e ->
                if (bt || usb.ready()) obdOpenResult(e, bt)?.let { run.opened = it }
            })
        run.source = source
        synchronized(this) {
            current?.watch?.cancel()
            current = run
            run.watch = scope.launch { source.state.collect { if (!run.stopped && current === run) onState(run, it) } }
        }
        ui.update { it.copy(message = null, linkLine = tr("接続中")) }
        return Bound(SourceBinding(Tapped(run, source), AcquisitionRequest(ids, targetHz)), auth)
    }

    /** J1939 is only listened to. */
    val faultsReadable: Boolean get() = catalog().makerSetId != ObdProduct.J1939

    /**
     * A link of its own outside a recording, under the rules of a manual run. [action] returns what to tell the
     * owner, or null; so does this. Its second argument says whether the link may still be used.
     */
    fun withFaults(action: (FaultLink, () -> Boolean) -> String?): String? {
        startBlockers().firstOrNull()?.let { return it }
        val bt = ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH
        val cat = catalog()
        fun run(session: ObdSession, valid: () -> Boolean): String? = session.use {
            val faults = it.faults ?: return tr("この方式では故障コードを読めません")
            action(faults, valid)
        }
        if (syntheticSelected) return run(backend.synthetic(cat, atRest = true).open()) { true }
        val target = if (bt) target() ?: return tr("Bluetooth のアダプターを確認してください") else null
        val auth = when (val r = access.authorizeRun(RunStartTrigger.MANUAL, usbAutoStartEnabled = false)) {
            is DailyVehicleAccess.Result.Refused -> return r.reason
            is DailyVehicleAccess.Result.Authorized -> r.authorization
        }
        try {
            val session = try {
                vehicleLinks(cat, auth, target).open()
            } catch (e: Exception) {
                if (obdOpenResult(e, bt)?.let { it.issue == null } == true) return FaultCodePath.text(FaultProblem.ECU_NO_ANSWER)
                throw e
            }
            return run(session) { !auth.isRevoked }
        } finally {
            access.endRun(auth.runToken)
        }
    }

    private fun vehicleLinks(cat: ObdCatalog, auth: DailyRunAuthorization, target: Pair<String, BtLinkKind>?): RunLinks =
        if (target != null) RunLinks(auth, { true }, overCan = false) { guard ->
            backend.elm327(cat, auth) { bluetooth.open(target.first, target.second, guard) }
        } else RunLinks(auth, usb::ready, overCan = true) { guard ->
            backend.openPortCan(cat, auth, SystemClock) { EndableUsbIo(usb.open()).also { io -> guard.track(AutoCloseable { io.end() }) } }
        }

    private fun refuse(text: String): Nothing { message(text); throw VehicleStartRefused(text) }

    private fun message(text: String) = ui.update { it.copy(message = text) }

    // ---- run --------------------------------------------------------------------------------------

    private class Run(val auth: DailyRunAuthorization?, val synthetic: Boolean) {
        lateinit var source: ObdEcuSource
        var watch: Job? = null
        @Volatile var opened: Seen? = null
        @Volatile var stopped = false

        /** The source still retries by itself in state [st] (automatic runs wait for the vehicle). */
        fun keepsWaiting(st: SourceState) = !stopped && auth?.automatic == true && auth.mayReconnect && !SsmEcuSource.isFinal(st)
    }

    @Volatile private var current: Run? = null
    val active: Boolean get() = current?.stopped == false

    /** After a USB detach: the run goes on when the adapter comes back. */
    fun mayResume(): Boolean = current?.let { !it.stopped && it.auth?.mayReconnect == true && !SsmEcuSource.isFinal(it.source.state.value) } == true

    fun onAdapterGone() { checked = null; current?.opened = null }

    /**
     * True: an OBD run was closing its link and its authorization is revoked right after that (at the
     * latest after [REVOKE_LIMIT_MS]). False: nothing to wait for, the caller revokes.
     */
    fun endRun(): Boolean {
        val run = synchronized(this) {
            current?.watch?.cancel()
            current?.opened?.let { checked = it }
            current.also { current = null }
        }
        return run != null && revokeAfterClose(run)
    }

    /** The acknowledgement was withdrawn: the reading ends now; the result is that of [endRun]. */
    fun withdraw(): Boolean {
        val run = current?.takeIf { it.auth != null } ?: return false
        run.source.refuse("acknowledgement withdrawn")
        return revokeAfterClose(run)
    }

    private fun revokeAfterClose(run: Run): Boolean {
        val auth = run.auth ?: return false
        val closing = run.source.closing?.takeIf { !it.isCompleted } ?: return false
        scope.launch {
            withTimeoutOrNull(REVOKE_LIMIT_MS) { closing.join() }
            access.endRun(auth.runToken)
        }
        return true
    }

    private inner class Tapped(private val run: Run, private val source: ObdEcuSource) : AcquisitionSource by source {
        override fun start(request: AcquisitionRequest, sink: ObservationSink) =
            source.start(request) { o -> sink.onObservation(o); runCatching { onObservation(o) } }

        override fun stop() { run.stopped = true; source.stop() }
    }

    private fun onObservation(o: RawObservation) {
        if (o.provenance != Provenance.MEASURED) return
        // add() is true once per item, so the list is rebuilt only a few times per run.
        if (o.values.count { verified.add(it.parameterId) } > 0) refresh()
    }

    private fun showAdapter(s: ObdSession) = ui.update { it.copy(adapterLine = ObdEcuSource.safeText(s.info), adapterOk = true) }

    private fun onState(run: Run, st: SourceState) {
        val a = run.auth
        val waiting = run.keepsWaiting(st)
        val final = SsmEcuSource.isFinal(st)
        val line = when {
            waiting && ui.value.mode == VehicleSourceMode.OPENPORT_CAN && !usb.ready() -> tr("アダプター再接続待ち")
            waiting && a!!.standingBy && st.status != SourceStatus.RUNNING -> tr("車両の応答待ち")
            else -> when (st.status) {
                SourceStatus.RUNNING -> tr("読取中・OBD") + if (run.synthetic) tr("（合成）") else ""
                SourceStatus.CONNECTING -> if ((a?.consecutiveReconnects ?: 0) > 0) tr("再接続 {0}", reconnects(a)) else tr("接続中")
                SourceStatus.UNAVAILABLE -> tr("再接続待ち（{0}）", reconnects(a))
                SourceStatus.ERROR -> if (final) tr("停止: ") + finalText(st.detail) else tr("再接続待ち: 車両の応答がありません")
                else -> tr("停止中")
            }
        }
        ui.update {
            it.copy(linkLine = line, message = when {
                final && ObdEcuSource.NOTHING_READABLE in st.detail.orEmpty() -> tr("選んだ項目はこの車では読めません。記録を停止して、計測する項目を選び直してください")
                final && NO_CAN in st.detail.orEmpty() -> tr("この車は CAN の OBD に対応していない可能性があります。記録を停止して、アダプターの選択を確認してください")
                final -> tr("車両の読み取りを止めました（GNSS/IMU の記録は続きます）。記録を停止してから開始し直してください")
                st.status == SourceStatus.RUNNING && a?.automatic == true -> null
                else -> it.message
            })
        }
    }

    private fun reconnects(a: DailyRunAuthorization?) = "${a?.consecutiveReconnects ?: 0}/${DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS}"

    private fun finalText(detail: String?): String = detail.orEmpty().let { d ->
        when {
            ObdEcuSource.NOTHING_READABLE in d -> tr("選んだ項目を読めません")
            NO_CAN in d -> tr("車両が CAN で応答しません")
            "reconnect limit" in d -> tr("再接続できませんでした")
            "vbatt" in d || "pin 16" in d -> tr("車両の電圧が範囲外か、読めません")
            else -> tr("安全のため終了しました")
        }
    }

    // ---- diagnosis ----------------------------------------------------------------------------------

    /** [usbFacts]: what the feature sees of the USB adapter; it counts only over USB. */
    fun diagnosticFacts(usbFacts: VehicleDiagFacts): VehicleDiagFacts {
        val run = current
        val bt = ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH
        val seen = if (run != null) run.opened else checked
        val st = run?.source?.state?.value
        return usbFacts.copy(
            syntheticEcu = syntheticSelected,
            usb = if (bt) UsbPresence.NOT_USED else usbFacts.usb,
            // Over USB the check of the feature counts as long as no run has opened the adapter.
            adapterAccepted = if (seen != null) seen.issue == null else !bt && run == null && usbFacts.adapterAccepted,
            adapterIssue = if (seen != null) seen.issue else usbFacts.adapterIssue.takeIf { !bt && run == null },
            definition = if (catalog().makerSetId == ObdProduct.SSM_OVER_CAN) usbFacts.definition else DefinitionFact.NOT_NEEDED,
            reconnecting = run != null && !run.stopped && (run.auth?.consecutiveReconnects ?: 0) > 0 &&
                (st?.status == SourceStatus.CONNECTING || st?.status == SourceStatus.UNAVAILABLE),
            standingBy = run != null && st != null && run.keepsWaiting(st) && run.auth?.standingBy == true,
            lastEcuFailure = null,
        )
    }

    private class RunLinks(
        private val auth: DailyRunAuthorization, present: () -> Boolean, private val overCan: Boolean, factory: (LinkGuard) -> ObdSessionFactory,
    ) : ObdLinks {
        private val limit = CanAnswerLimit()
        private val guard = LinkGuard()
        private val opener = DailyLinkOpener(auth, adapterPresent = present)
        private val sessions = factory(guard)

        override fun open(): ObdSession {
            val held = try {
                opener.open { sessions.open() }
            } catch (e: NoAnswerOverCanException) {
                // Should the bus run at another speed, every open disturbs it.
                if (limit.unansweredOpen()) throw VehicleSafetyRefusedException(NO_CAN)
                throw e
            }
            limit.answered()
            return object : ObdSession by held.link { override fun close() = held.close() }
        }

        override fun reconnectDelayMs() = opener.nextReconnectDelayMs()
        /** A CAN channel must still be closed in the adapter; over Bluetooth nothing may be sent any more. */
        override fun stopping() = if (overCan) auth.beginStop() else auth.revoke()
        override fun abort() = guard.abort()
    }

    private class SyntheticLinks(private val sessions: ObdSessionFactory) : ObdLinks {
        override fun open() = sessions.open()
        override fun reconnectDelayMs() = DailyVehicleLimits.RECONNECT_BACKOFF_MS.first()
        override fun abort() {}
    }

    /** After [end] every further transfer fails; the running one ends by its own short time limit. */
    private class EndableUsbIo(private val io: UsbBulkIo) : UsbBulkIo by io {
        @Volatile private var ended = false
        fun end() { ended = true }
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int) = if (ended) -1 else io.bulkOut(bytes, timeoutMs)
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = if (ended) -1 else io.bulkIn(buffer, timeoutMs)
    }

    companion object {
        val NOT_CHECKED: String get() = tr("未確認")
        const val SYNTHETIC_KEY = "synthetic"
        val RUN_LOCKED: String get() = tr("記録中は変更できません")
        const val KEY_ADDRESS = "obd_bt_address"
        const val KEY_SYNTHETIC = "obd_bt_synthetic"
        const val KEY_LINK = "obd_bt_link"
        const val KEY_MAKER = "obd_maker_set"
        private const val SCAN_S = 8
        const val NO_CAN = "no answer over CAN in this run"
        /** The first open and the quick reconnects. */
        const val MAX_UNANSWERED_CAN_OPENS = 1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS
        private const val REVOKE_LIMIT_MS = 4_000L
    }
}

/** Opens of the CAN channel without any answer; none counts once the vehicle has answered in the run. */
internal class CanAnswerLimit {
    private var unanswered = 0
    private var answered = false
    fun answered() { answered = true }

    /** True = no further try. */
    fun unansweredOpen(): Boolean = !answered && ++unanswered >= ObdVehiclePath.MAX_UNANSWERED_CAN_OPENS
}

/** What an open or a check showed about the adapter; [issue] null = it answered as it should. */
internal class Seen(val issue: DiagIssue?)

/** The adapter failed, or it answered and only the vehicle did not. Null = the failure says nothing about the adapter. */
internal fun obdOpenResult(e: Exception, bluetooth: Boolean): Seen? {
    val text = e.message.orEmpty()
    return when {
        "pin 16 voltage unreadable" in text -> Seen(DiagIssue.ADAPTER_VOLTAGE_UNREADABLE)
        "pin 16" in text -> Seen(DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE)
        "firmware not accepted" in text -> Seen(DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED)
        e is VehicleSafetyRefusedException -> null
        VEHICLE_SILENT.any { it in text } -> Seen(null)
        else -> Seen(if (bluetooth) DiagIssue.ADAPTER_BLUETOOTH_FAILED else DiagIssue.ADAPTER_OPEN_FAILED)
    }
}

/** Texts of `:j2534` for "the adapter works, the vehicle does not answer" (ignition off). */
private val VEHICLE_SILENT = listOf("ECU does not answer", "ELM327 NO_DATA", "ELM327 UNABLE_TO_CONNECT", "ELM327 BUS_INIT_ERROR",
    "ELM327 CAN_ERROR", "ELM327 BUS_ERROR")
