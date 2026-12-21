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
import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.vehicle.field.FieldConfirmation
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

/** One selectable SSM parameter of the loaded definition (no addresses shown). */
data class FieldParam(val id: String, val name: String, val unit: String)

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
    private var source: AcquisitionSource? = null
    private var watch: Job? = null
    private var deviceName: String? = null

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
                val params = def.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM)
                    .filter { it.kind == DefinedParameterKind.STANDARD && !it.isCalculated && it.addresses.isNotEmpty() }
                    .map { FieldParam(it.id, it.name, it.primaryUnit) }
                definition = def
                _state.update {
                    it.copy(busy = false, params = params, selected = emptyList(),
                        definitionLine = "読込済み（SSM 標準パラメータ ${params.size} 件、指紋 ${def.fingerprint.takeLast(12)}）")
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
        val binding = SsmDefinitionBinder.bind(def, s.selected)
        if (binding.addresses.isEmpty()) {
            arming.disarm()
            _state.update { it.copy(message = "選んだ項目を定義から読めません: " +
                binding.statuses.values.joinToString { st -> "${st.parameterId}=${st.support.wire}" }) }
            return
        }
        val byId: Map<String, DefinedParameter> = s.selected.mapNotNull { def.find(SsmDefinitionBinder.PROTOCOL_SSM, it) }.associateBy { it.id }
        val factory = FieldVehicleTransportFactory(auth, SystemClock) {
            val d = openPort()?.takeIf { it.deviceName == deviceName } ?: throw IOException("adapter gone")
            AndroidUsbBulkIo.open(usb, d)
        }
        val ssm = SsmEcuSource(factory, binding.addresses, scope, SystemClock,
            // No reconnect happens anyway (single-use authorization); keep the delay short so
            // the refusal is reported promptly.
            SsmEcuSourceConfig(reconnectDelayMs = 200, maxTargetHz = FieldVehicleLimits.TARGET_HZ),
            Provenance.MEASURED)
        val observed = ObservingSource(ssm) { o -> onObservation(o, byId) }
        source = observed
        val rev = ProfileRevision(UuidGenerator.newId(), PROFILE_ID, 1, def.fingerprint,
            s.selected.mapNotNull { byId[it]?.toParameterDef() }, SystemClock.nowMs())
        _state.update { it.copy(running = true, message = null, sourceLine = "接続中…",
            values = s.selected.map { id -> FieldValue(byId[id]?.name ?: id, byId[id]?.primaryUnit ?: "", null, "未取得") }) }
        graph.session.start(rev, listOf(SourceBinding(observed, AcquisitionRequest(s.selected, FieldVehicleLimits.TARGET_HZ))))
        watch = scope.launch {
            ssm.state.collect { st ->
                _state.update { it.copy(sourceLine = "${st.status}${st.detail?.let { d -> " — $d" } ?: ""}") }
                if (st.status in STOP_ON) {
                    val step = factory.lastFailedStep?.let { f -> "（失敗段階 $f）" } ?: ""
                    stop("異常のため停止しました: ${st.detail ?: st.status}$step。再開には確認からやり直してください")
                }
            }
        }
    }

    private fun onObservation(o: RawObservation, byId: Map<String, DefinedParameter>) {
        val values = o.values.associateBy { it.parameterId }
        val missing = o.missing.associateBy { it.parameterId }
        _state.update { s ->
            s.copy(values = s.selected.map { id ->
                val p = byId[id]
                FieldValue(p?.name ?: id, p?.primaryUnit ?: "", values[id]?.value, if (id in values) null else missing[id]?.reason ?: "未取得")
            })
        }
    }

    /** Stop / detach / error / screen closed. Idempotent; the next start needs a fresh confirmation. */
    @Synchronized
    fun stop(reason: String? = null) {
        arming.disarm()
        val wasRunning = source != null
        source = null
        watch?.cancel(); watch = null
        if (wasRunning) graph.session.stop()
        _state.update {
            it.copy(running = false, sourceLine = "停止中", stationaryParked = false, ownerPresent = false,
                noOtherTool = false, adapterMatches = false, message = reason ?: it.message)
        }
    }

    fun onUsbDetached() {
        deviceName = null
        _state.update { it.copy(firmware = null, millivolts = null, adapterLine = "アダプターが外されました") }
        stop("アダプターが外されたため停止しました")
    }

    private class ObservingSource(private val inner: AcquisitionSource, private val tap: (RawObservation) -> Unit) : AcquisitionSource by inner {
        override fun start(request: AcquisitionRequest, sink: io.github.zawa356.romlogger.core.acquisition.ObservationSink) =
            inner.start(request) { o -> runCatching { tap(o) }; sink.onObservation(o) }
    }

    companion object {
        const val PROFILE_ID = "field-ssm-test"
        private val STOP_ON = setOf(SourceStatus.ERROR, SourceStatus.UNAVAILABLE, SourceStatus.UNSUPPORTED, SourceStatus.PERMISSION_DENIED)

        @Volatile private var instance: FieldTestController? = null
        fun get(graph: AppGraph): FieldTestController =
            instance ?: synchronized(this) { instance ?: FieldTestController(graph).also { instance = it } }
    }
}
