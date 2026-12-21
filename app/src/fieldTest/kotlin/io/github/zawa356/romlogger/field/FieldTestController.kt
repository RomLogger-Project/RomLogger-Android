package io.github.zawa356.romlogger.field

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.vehicle.field.FieldConfirmation
import io.github.zawa356.romlogger.core.vehicle.field.FieldSsmVocabulary
import io.github.zawa356.romlogger.core.vehicle.field.ReopenTicket
import io.github.zawa356.romlogger.core.vehicle.field.FieldTestArming
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.usb.AndroidUsbBulkIo
import io.github.zawa356.romlogger.usb.UsbAttachHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

/** One selectable standard ECU parameter and the definition parameter it is read from (no addresses shown). */
data class FieldParam(val id: String, val name: String, val unit: String, val source: String)

data class FieldValue(val name: String, val unit: String, val value: Double?, val missingReason: String?)

data class FieldUiState(
    val adapterLine: String = "未確認",
    val firmware: String? = null,
    val millivolts: Int? = null,
    val definitionLine: String = "未選択",
    val params: List<FieldParam> = emptyList(),
    val selected: List<String> = emptyList(),
    val stationaryParked: Boolean = false,
    val ownerPresent: Boolean = false,
    val noOtherTool: Boolean = false,
    val adapterMatches: Boolean = false,
    val busy: Boolean = false,
    val running: Boolean = false,
    val sourceLine: String = "停止中",
    val values: List<FieldValue> = emptyList(),
    val message: String? = null,
    /** A Server is enrolled on this device (owner action; the field build has none preconfigured). */
    val serverConfigured: Boolean = false,
    /** Remaining time of the owner's remote test session, null when off. */
    val remoteRemainingMs: Long? = null,
    /** The fixed-profile read delivered at least one value in this run (precondition for the remote test). */
    val basicReadOk: Boolean = false,
) {
    val canStart: Boolean
        get() = !busy && !running && stationaryParked && ownerPresent && noOtherTool && adapterMatches &&
            FieldVehicleLimits.isAcceptedFirmware(firmware) && FieldVehicleLimits.isVehicleVoltage(millivolts) &&
            selected.size in 1..FieldVehicleLimits.MAX_PARAMETERS
}

/**
 * Field vehicle test controller (fieldTest build only). Process-wide, in memory only:
 * nothing here is persisted, read from intents or from the Server. A process restart
 * starts disarmed with no adapter, definition or confirmation.
 */
class FieldTestController(private val graph: AppGraph) {
    private val ctx: Context = graph.appContext
    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val arming = FieldTestArming(SystemClock) { UuidGenerator.newId() }

    private val _state = MutableStateFlow(FieldUiState())
    val state: StateFlow<FieldUiState> = _state.asStateFlow()

    private var definition: LoggerDefinition? = null
    private var mappings: List<FieldSsmVocabulary.Mapping> = emptyList()
    private var authorization: io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleAuthorization? = null
    private var syncJob: Job? = null
    private val revisions = ProfileRevisionFactory(UuidGenerator, SystemClock)
    private var source: AcquisitionSource? = null
    private var deviceName: String? = null
    /** Run of the field session (remote switches are refused for any other run). */
    @Volatile private var fieldRunId: String? = null

    /**
     * Link bookkeeping. [linkLock] is a leaf lock (never held while taking another): the session
     * calls [Link.started]/[Link.stopping] under its own locks, so they must not take this
     * controller's monitor.
     */
    private val linkLock = Any()
    @Volatile private var current: Link? = null
    private var pendingTicket: ReopenTicket? = null
    private val watches = ArrayList<Job>()

    /** One ECU source (one K-line open) of the field session. */
    private inner class Link(val ssm: SsmEcuSource, val factory: FieldVehicleTransportFactory, val ids: List<String>) {
        @Volatile var stopped = false

        /** The session started this source: it is now the session's link (first start or a remote switch). */
        fun started() {
            synchronized(linkLock) { current = this }
            val byId = mappings.associateBy { it.standard.parameterId }
            _state.update { st -> st.copy(selected = ids, values = ids.map { id -> FieldValue(byId[id]?.standard?.name ?: id, byId[id]?.unit ?: "", null, "未取得") }) }
        }

        /**
         * The session stops this source (stop, or a remote switch before starting the new one).
         * Only a link that is still reading (RUNNING) at that moment lets the pending reopen
         * ticket of a switch become usable; a link that already failed never leads to a reopen.
         */
        fun stopping() {
            val healthy = ssm.state.value.status == SourceStatus.RUNNING
            stopped = true
            synchronized(linkLock) {
                val t = pendingTicket
                pendingTicket = null
                if (t != null && healthy && current === this) t.confirmPreviousLinkHealthy()
            }
        }
    }

    private fun openPort(): UsbDevice? = usb.deviceList.values.firstOrNull {
        UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.OPENPORT2
    }

    /** Identify only (`ati`, `atr 16`, `ata`): no K-line channel, nothing sent to the vehicle. */
    fun checkAdapter() {
        if (_state.value.running || _state.value.busy) return
        val dev = openPort()
        if (dev == null) {
            _state.update { it.copy(adapterLine = "OpenPort が見つかりません", firmware = null, millivolts = null, adapterMatches = false) }
            return
        }
        if (!usb.hasPermission(dev)) {
            usb.requestPermission(dev, UsbAttachHandler.permissionPendingIntent(ctx))
            _state.update { it.copy(adapterLine = "USB の使用許可を求めました。許可してから、もう一度「アダプター確認」を押してください", adapterMatches = false) }
            return
        }
        _state.update { it.copy(busy = true, adapterLine = "確認中…", adapterMatches = false) }
        scope.launch {
            val line = try {
                val s = OpenPortSession(AndroidUsbBulkIo.open(usb, dev), SystemClock)
                try {
                    val id = s.identify()
                    deviceName = dev.deviceName
                    _state.update { it.copy(firmware = id.firmware, millivolts = id.batteryMillivolts) }
                    val fwOk = FieldVehicleLimits.isAcceptedFirmware(id.firmware)
                    val vOk = FieldVehicleLimits.isVehicleVoltage(id.batteryMillivolts)
                    "${id.firmware} / pin16 ${id.batteryMillivolts?.let { "%.2f V".format(it / 1000.0) } ?: "読取不可"}" +
                        when {
                            !fwOk -> "（対応外のファームウェア: 開始できません）"
                            !vOk -> "（車両電圧 11.0〜15.5V の範囲外: 開始できません）"
                            else -> "（開始条件を満たしています）"
                        }
                } finally {
                    s.close()
                }
            } catch (e: Exception) {
                _state.update { it.copy(firmware = null, millivolts = null) }
                "識別に失敗しました（${e.javaClass.simpleName}）"
            }
            _state.update { it.copy(busy = false, adapterLine = line) }
        }
    }

    /** Parses the owner's definition XML (kept in memory only, never copied or uploaded). */
    fun loadDefinition(uri: Uri) {
        if (_state.value.running) return
        _state.update { it.copy(busy = true, definitionLine = "読込中…") }
        scope.launch {
            try {
                val def = ctx.contentResolver.openInputStream(uri)?.use { LoggerDefinitionParser().parse(it) }
                    ?: throw IOException("cannot open")
                val maps = FieldSsmVocabulary.map(def)
                val params = maps.map { FieldParam(it.standard.parameterId, it.standard.name, it.unit, "${it.definitionId} ${it.definitionName}") }
                mappings = maps
                definition = def
                _state.update {
                    it.copy(busy = false, params = params, selected = emptyList(),
                        definitionLine = "読込済み（標準項目に対応付けできた SSM パラメータ ${params.size} 件、全 ${def.parameters.size} 件" + (if (def.skippedParameters > 0) "、読めずに除外 ${def.skippedParameters} 件" else "") + "、指紋 ${def.fingerprint.takeLast(12)}）")
                }
            } catch (e: Exception) {
                definition = null
                _state.update { it.copy(busy = false, params = emptyList(), selected = emptyList(),
                    definitionLine = "読み込めませんでした（${e.javaClass.simpleName}）") }
            }
        }
    }

    fun toggleParam(id: String) = _state.update { s ->
        if (s.running) s
        else if (id in s.selected) s.copy(selected = s.selected - id)
        else if (s.selected.size >= FieldVehicleLimits.MAX_PARAMETERS) s.copy(message = "選べるのは ${FieldVehicleLimits.MAX_PARAMETERS} 項目までです")
        else s.copy(selected = s.selected + id, message = null)
    }

    fun setChecks(stationary: Boolean? = null, owner: Boolean? = null, noTool: Boolean? = null, adapter: Boolean? = null) =
        _state.update { s ->
            if (s.running) s else s.copy(
                stationaryParked = stationary ?: s.stationaryParked, ownerPresent = owner ?: s.ownerPresent,
                noOtherTool = noTool ?: s.noOtherTool, adapterMatches = adapter ?: s.adapterMatches)
        }

    /** Owner's explicit start: arms one single-use authorization and starts one read-only session. */
    @Synchronized
    fun start() {
        val s = _state.value
        val def = definition
        if (!s.canStart || def == null) { _state.update { it.copy(message = "開始条件が揃っていません") }; return }
        val ls = graph.session.snapshot.value.loggerState
        if (ls == LoggerState.LOGGING || ls == LoggerState.STARTING) {
            _state.update { it.copy(message = "別の記録が動作中です。停止してから開始してください") }; return
        }
        val dev = openPort()
        if (dev == null || dev.deviceName != deviceName) {
            _state.update { it.copy(message = "確認したアダプターが見つかりません。もう一度確認してください", adapterMatches = false) }; return
        }
        val armed = arming.arm(FieldConfirmation(s.stationaryParked, s.ownerPresent, s.noOtherTool, s.firmware, s.selected, def.fingerprint))
        if (armed is FieldTestArming.ArmResult.Refused) {
            _state.update { it.copy(message = "開始できません: " + armed.reasons.joinToString("; ")) }; return
        }
        val auth = (armed as FieldTestArming.ArmResult.Armed).authorization
        authorization = auth
        val profile = fieldProfile(s.selected, 1)
        val rev = try { revisions.create(profile, def.fingerprint) } catch (e: Exception) {
            arming.disarm(); _state.update { it.copy(message = "計測プロファイルを作れません: ${e.message}") }; return
        }
        val bindings = try { ecuBindings(def, profile.ecuParameters, null) } catch (e: IllegalStateException) {
            arming.disarm(); _state.update { it.copy(message = e.message) }; return
        }
        _state.update { it.copy(running = true, basicReadOk = false, message = null, sourceLine = "接続中…") }
        // Remote switches (owner session only) bind through the same definition and authorization.
        graph.externalSourceBindings = { p, _ -> remoteBindings(p) }
        graph.externalDefinitionFingerprint = def.fingerprint
        graph.session.start(rev, bindings)
        fieldRunId = graph.session.snapshot.value.runId
        startSyncLoop()
    }

    /** Field profile in the standard vocabulary (same IDs as the Server catalog and remote plans). */
    private fun fieldProfile(ids: List<String>, version: Int) = MeasurementProfile(
        profileId = PROFILE_ID, version = version, name = "Field SSM test", ecuParameters = ids,
        ecuTargetHz = FieldVehicleLimits.TARGET_HZ, gnssEnabled = false, gnssHz = 1.0, imuEnabled = false, imuHz = 20.0)

    /**
     * ECU binding for [ids] over the field authorization. [ticket] null = the session's first open;
     * a remote switch passes a single-use reopen ticket. Throws IllegalStateException with a
     * user-facing message when nothing can be read.
     */
    private fun ecuBindings(def: LoggerDefinition, ids: List<String>, ticket: ReopenTicket?): List<SourceBinding> {
        val auth = authorization ?: throw IllegalStateException("認可がありません")
        if (ids.isEmpty()) throw IllegalStateException("ECU 項目がありません")
        if (ids.size > FieldVehicleLimits.MAX_PARAMETERS) throw IllegalStateException("ECU 項目は ${FieldVehicleLimits.MAX_PARAMETERS} 個までです")
        val binding = FieldSsmVocabulary.bind(def, mappings, ids)
        if (binding.addresses.isEmpty()) {
            throw IllegalStateException("選んだ項目を定義から読めません: " + binding.statuses.values.joinToString { st -> "${st.parameterId}=${st.support.wire}" })
        }
        val factory = FieldVehicleTransportFactory(auth, SystemClock, reopenTicket = ticket) {
            val d = openPort()?.takeIf { it.deviceName == deviceName } ?: throw IOException("adapter gone")
            AndroidUsbBulkIo.open(usb, d)
        }
        val ssm = SsmEcuSource(factory, binding.addresses, scope, SystemClock,
            // No reconnect happens anyway (single-use authorization); keep the delay short so the
            // refusal is reported promptly.
            SsmEcuSourceConfig(reconnectDelayMs = 200, maxTargetHz = FieldVehicleLimits.TARGET_HZ),
            Provenance.MEASURED)
        val link = Link(ssm, factory, ids)
        val byId = mappings.associateBy { it.standard.parameterId }
        val observed = LinkSource(link) { o -> onObservation(o, ids, byId) }
        // Each link is watched until it is stopped by the session; a failure of the current link
        // stops the whole field session (no reconnect).
        val w = scope.launch {
            ssm.state.collect { st ->
                if (link.stopped || current !== link) return@collect
                _state.update { it.copy(sourceLine = "${st.status}${st.detail?.let { d -> " — $d" } ?: ""}") }
                if (st.status in STOP_ON) {
                    val step = factory.lastFailedStep?.let { f -> "（失敗段階 $f）" } ?: ""
                    stop("異常のため停止しました: ${st.detail ?: st.status}$step。再開には確認からやり直してください")
                }
            }
        }
        synchronized(linkLock) { watches += w }
        source = observed
        return listOf(SourceBinding(observed, AcquisitionRequest(ids, FieldVehicleLimits.TARGET_HZ)))
    }

    /**
     * Remote plan switch (called by the remote runtime right before the session switches). Refused
     * unless this field run is still the session's run and its current link is reading (RUNNING):
     * a switch never re-opens a link that has failed.
     */
    @Synchronized
    private fun remoteBindings(p: MeasurementProfile): List<SourceBinding> {
        val def = definition ?: throw IllegalStateException("no definition")
        if (p.gnssEnabled || p.imuEnabled) throw IllegalArgumentException("field session reads ECU parameters only")
        val run = fieldRunId
        if (run == null || graph.session.snapshot.value.runId != run) throw IllegalStateException("not the field session's run")
        val link = current ?: throw IllegalStateException("field link not started")
        if (link.stopped || link.ssm.state.value.status != SourceStatus.RUNNING) throw IllegalStateException("field link is not reading")
        val ticket = authorization?.grantReopen() ?: throw IllegalStateException("field session not active")
        val bindings = ecuBindings(def, p.ecuParameters, ticket)
        synchronized(linkLock) { pendingTicket = ticket }
        return bindings
    }

    /** Sync (telemetry, status, remote claim) while the field session runs, only with an enrolled Server. */
    private fun startSyncLoop() {
        syncJob?.cancel()
        if (graph.connectionScope() == null) return
        syncJob = scope.launch {
            while (true) {
                runCatching { io.github.zawa356.romlogger.sync.SyncCoordinator.shared.runCycleIfIdle { graph.sync } }
                _state.update { it.copy(remoteRemainingMs = graph.remoteTestSession.remainingMs()) }
                kotlinx.coroutines.delay(SYNC_INTERVAL_MS)
            }
        }
    }

    /** Owner action on the field screen: remote measurement changes for this run only (max 60 min). */
    fun setRemoteTest(on: Boolean) {
        if (!on) { graph.remoteTestSession.end(); _state.update { it.copy(remoteRemainingMs = null, message = "遠隔試験を終了しました") }; return }
        if (!_state.value.running) { _state.update { it.copy(message = "遠隔試験は記録中のみ開始できます") }; return }
        if (graph.connectionScope() == null) { _state.update { it.copy(message = "Server が登録されていません") }; return }
        val link = current
        if (!_state.value.basicReadOk || link == null || link.ssm.state.value.status != SourceStatus.RUNNING) {
            _state.update { it.copy(message = "基本読取で値を受信できていないため、遠隔試験は開始できません") }; return
        }
        val msg = when (val r = graph.remoteTestSession.enableByOwner()) {
            is io.github.zawa356.romlogger.core.remote.RemoteTestSession.EnableResult.Enabled -> "遠隔試験を開始しました（この記録のみ、最大 60 分）"
            is io.github.zawa356.romlogger.core.remote.RemoteTestSession.EnableResult.Refused -> "遠隔試験を開始できません: ${r.reason}"
        }
        _state.update { it.copy(message = msg, remoteRemainingMs = graph.remoteTestSession.remainingMs()) }
    }

    fun refreshServerState() = _state.update { it.copy(serverConfigured = graph.connectionScope() != null) }

    private fun onObservation(o: RawObservation, ids: List<String>, byId: Map<String, FieldSsmVocabulary.Mapping>) {
        val values = o.values.associateBy { it.parameterId }
        val missing = o.missing.associateBy { it.parameterId }
        _state.update { s ->
            if (s.selected != ids) s else s.copy(basicReadOk = s.basicReadOk || o.values.any { it.value != null }, values = ids.map { id ->
                val m = byId[id]
                FieldValue(m?.standard?.name ?: id, m?.unit ?: "", values[id]?.value, if (id in values) null else missing[id]?.reason ?: "未取得")
            })
        }
    }

    /** Stop / detach / error / screen closed. Idempotent; the next start needs a fresh confirmation. */
    @Synchronized
    fun stop(reason: String? = null) {
        arming.disarm()
        authorization = null
        graph.remoteTestSession.end()
        graph.externalSourceBindings = null
        graph.externalDefinitionFingerprint = null
        fieldRunId = null
        syncJob?.cancel(); syncJob = null
        val wasRunning = source != null
        source = null
        if (wasRunning) graph.session.stop()
        synchronized(linkLock) {
            watches.forEach { it.cancel() }; watches.clear()
            current = null; pendingTicket = null
        }
        _state.update {
            it.copy(running = false, basicReadOk = false, sourceLine = "停止中", stationaryParked = false, ownerPresent = false,
                noOtherTool = false, adapterMatches = false, message = reason ?: it.message)
        }
    }

    fun onUsbDetached() {
        deviceName = null
        _state.update { it.copy(firmware = null, millivolts = null, adapterLine = "アダプターが外されました") }
        stop("アダプターが外されたため停止しました")
    }

    private class LinkSource(private val link: Link, private val tap: (RawObservation) -> Unit) : AcquisitionSource by link.ssm {
        override fun start(request: AcquisitionRequest, sink: io.github.zawa356.romlogger.core.acquisition.ObservationSink) {
            link.started()
            link.ssm.start(request) { o -> runCatching { tap(o) }; sink.onObservation(o) }
        }

        override fun stop() {
            link.stopping()
            link.ssm.stop()
        }
    }

    companion object {
        const val PROFILE_ID = "field-ssm-test"
        private const val SYNC_INTERVAL_MS = 2_000L
        private val STOP_ON = setOf(SourceStatus.ERROR, SourceStatus.UNAVAILABLE, SourceStatus.UNSUPPORTED, SourceStatus.PERMISSION_DENIED)

        @Volatile private var instance: FieldTestController? = null
        fun get(graph: AppGraph): FieldTestController =
            instance ?: synchronized(this) { instance ?: FieldTestController(graph).also { instance = it } }
    }
}
