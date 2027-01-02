package io.github.zawa356.romlogger.daily

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.provider.OpenableColumns
import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.BuildConfig
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.capability.CapabilityView
import io.github.zawa356.romlogger.core.capability.CapabilityViews
import io.github.zawa356.romlogger.core.capability.EcuCapabilityObserver
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.ProfileLimits
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.diagnostics.DefinitionFact
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.UsbPermissionFact
import io.github.zawa356.romlogger.core.diagnostics.UsbPresence
import io.github.zawa356.romlogger.core.diagnostics.VehicleDiagFacts
import io.github.zawa356.romlogger.core.diagnostics.adapterIssueOfIdentity
import io.github.zawa356.romlogger.core.diagnostics.adapterIssueOfOpenFailure
import io.github.zawa356.romlogger.core.diagnostics.ecuIssueOf
import io.github.zawa356.romlogger.ui.itemName
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.EcuLinkQualityMeter
import io.github.zawa356.romlogger.core.vehicle.daily.EcuLinkReadiness
import io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons
import io.github.zawa356.romlogger.core.vehicle.daily.IdentifiedAdapter
import io.github.zawa356.romlogger.core.vehicle.daily.SwitchEvidence
import io.github.zawa356.romlogger.core.vehicle.daily.SwitchRestoreRule
import io.github.zawa356.romlogger.core.vehicle.daily.SwitchTicket
import io.github.zawa356.romlogger.core.vehicle.daily.adapterStartBlocker
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFailure
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesSync
import io.github.zawa356.romlogger.core.vehicle.faults.FaultHistory
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.product.CatalogItemKind
import io.github.zawa356.romlogger.core.vehicle.product.DirectoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.GaugeHint
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionHost
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionSync
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.UnsupportedReason
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.usb.AndroidUsbBulkIo
import io.github.zawa356.romlogger.usb.UsbAttachHandler
import io.github.zawa356.romlogger.usb.UsbAttachState
import io.github.zawa356.romlogger.usb.UsbDeviceKey
import io.github.zawa356.romlogger.vehicle.DefinitionUi
import io.github.zawa356.romlogger.vehicle.ParamSupportUi
import io.github.zawa356.romlogger.vehicle.VehicleFeature
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleStartRefused
import io.github.zawa356.romlogger.vehicle.VehicleUi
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

/**
 * S6 daily product candidate: the read-only ECU path of the normal logger (build type daily).
 *
 * One recording lifecycle: MainActivity start -> MeasurementService -> AppGraph.sourcesFor ->
 * [ecuBindings] (this class) for the ECU channel; phone GNSS/IMU for the others; the same
 * SessionManager/spool/sync as every build. Remote M3 plans switch through
 * [ecuBindings] with remoteSwitch = true (owner session required, enforced by RemotePlanRuntime).
 *
 * OPENPORT: real adapter over [DailyVehicleTransportFactory] (owner acknowledgement, per-run
 * authorization, identify/firmware/pin 16 per open, allowlist, bounded reconnect) = MEASURED.
 * SYNTHETIC_SSM: the in-process synthetic SSM ECU = SYNTHETIC (never promotes support to VERIFIED).
 * ELM327_BLUETOOTH, OPENPORT_CAN (rc.7): OBD-II without a definition XML, see [ObdVehiclePath].
 * Refusals are [VehicleStartRefused] with a Japanese message; nothing is clamped or dropped silently.
 */
class DailyVehicleFeature internal constructor(
    private val graph: AppGraph,
    bluetooth: io.github.zawa356.romlogger.bluetooth.ObdBluetooth = io.github.zawa356.romlogger.bluetooth.AndroidObdBluetooth(graph.appContext),
    obdBackend: io.github.zawa356.romlogger.vehicle.obd.ObdBackend = ProductObdBackend,
) : VehicleFeature {
    private val ctx: Context = graph.appContext
    private val usb: UsbManager? = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The debug mode and the safety acknowledgement: of this device and its owner, whatever the vehicle. */
    private val devicePrefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    /** Everything else belongs to the vehicle in use (the first one shares the file with [devicePrefs]). */
    private val prefs get() = graph.vehicles.prefs(PREFS)
    @Volatile private var store = openStore()
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(PrefsSafetyAckStore(devicePrefs)), SystemClock) { UuidGenerator.newId() }

    private fun openStore() = DailyCatalogBridge.catalogStore(
        DirectoryDefinitionFiles(graph.vehicles.directory(DEFINITIONS)), SystemClock)

    private val _ui = MutableStateFlow(VehicleUi(mode = storedMode(), debugMode = devicePrefs.getBoolean(KEY_DEBUG, false),
        fastReads = prefs.getBoolean(KEY_FAST_READS, true), safetyAcknowledged = access.acknowledgement.isAcknowledged))
    override val ui: StateFlow<VehicleUi> = _ui.asStateFlow()

    /** Adapter seen by the last [checkAdapter] (cleared on detach). */
    /** From the manual check or the newest open of a run; null after a detach. Under [linkLock]. */
    @Volatile private var identified: IdentifiedAdapter? = null

    /** S8 diagnostics: one adapter result; counts only while the device [deviceName] is still attached. */
    private class AdapterResult(val deviceName: String, val issue: DiagIssue?)

    /** S8: how the last adapter open of one link ended (null = none yet, or detached since). */
    private class AdapterOpenResult { @Volatile var last: AdapterResult? = null }

    /** S8: last manual adapter check (cleared on detach); opens of a run are in [Link.adapterOpen]. */
    @Volatile private var checkedAdapter: AdapterResult? = null

    /** S8: run generation of the last refused start; the next start attempt has a new generation. */
    @Volatile private var startRefusedGeneration: Long = 0

    /** S8: [refreshUi] has run once, so `ui.definition == null` really means "no definition". */
    @Volatile private var definitionKnown = false

    /** Per-ID runtime support (VERIFIED from MEASURED reads; persisted per definition fingerprint). */
    private val runtimeSupport = java.util.concurrent.ConcurrentHashMap<String, ParamSupportUi>()

    // ---- link bookkeeping (leaf lock, like the #63 FieldTestController) ---------------------
    private val linkLock = Any()
    @Volatile private var current: Link? = null
    private var pendingTicket: SwitchTicket? = null
    private val watches = ArrayList<Job>()
    @Volatile private var linkRunId: String? = null

    /** Review P1-2: authorization of the run being started/recorded (revoked only by that run's end). */
    @Volatile private var runAuthToken: String? = null
    @Volatile private var runAuthGeneration: Long = 0

    /** Review P1-4: definition snapshot of the current run generation. */
    private val snapshotLock = Any()
    /** One rebuild at a time: the last one sees the newest state, an older one cannot replace its result. */
    private val refreshLock = Any()
    private var runCatalog: ProductCatalog? = null
    private var runCatalogGeneration: Long = -1

    /** Review P2: salted hash of the connected ECU's identity (memory only; the raw ROM ID is never stored or logged). */
    @Volatile private var ecuKey: String? = null

    /** S11: what the connected ECU showed, for the capability snapshot (memory only). */
    private val capabilities = EcuCapabilityObserver()

    /** Run generation and ECU link failure of a link that ended or was replaced; the current link holds its own. */
    @Volatile private var pastEcuFailure: Pair<Long, EcuLinkFailure>? = null

    private fun keepEcuFailure(link: Link?) {
        link?.ssm?.lastFailure?.let { pastEcuFailure = graph.runSequencer.currentGeneration to it }
    }

    private inner class Link(val ssm: SsmEcuSource, val factory: DailyVehicleTransportFactory?, val auth: DailyRunAuthorization?,
        val adapterOpen: AdapterOpenResult, expectedHz: Double) {
        @Volatile var stopped = false
        /** Review P1-1: first ECU value of this link (after open, init and post-init rebind/capacity). */
        val readiness = EcuLinkReadiness()
        /** S13: measured rate and failed reads, compared across a remote switch. */
        val meter = EcuLinkQualityMeter(expectedHz)

        /** S10: automatic run whose source will still retry by itself in state [st]. */
        fun keepsWaiting(st: SourceState): Boolean =
            !stopped && auth?.automatic == true && auth.mayReconnect && !SsmEcuSource.isFinal(st)

        fun started() {
            synchronized(linkLock) { keepEcuFailure(current); current = this }
            linkRunId = graph.session.snapshot.value.runId
        }

        /** Session stops this source (stop or remote switch): a pending ticket becomes usable only from a reading link. */
        fun stopping() {
            val healthy = ssm.state.value.status == SourceStatus.RUNNING
            stopped = true
            meter.stop()
            synchronized(linkLock) {
                val t = pendingTicket
                pendingTicket = null
                if (t != null && healthy && current === this) t.confirmPreviousLinkHealthy()
            }
        }
    }

    private class LinkSource(private val link: Link, private val tap: (RawObservation) -> Unit) : AcquisitionSource by link.ssm {
        override fun start(request: AcquisitionRequest, sink: ObservationSink) {
            link.started()
            // The session records first; readiness/support then see the observation.
            link.ssm.start(request) { o -> sink.onObservation(o); link.meter.onObservation(o); link.readiness.onObservation(o); runCatching { tap(o) } }
        }

        override fun stop() {
            link.stopping()
            link.ssm.stop()
        }
    }

    private val serverDefinition by lazy {
        ServerDefinitionSync(graph.sqlDriver, graph::connectionScope, graph.apiFactory, object : ServerDefinitionHost {
            override fun idle() = !graph.runSequencer.runActive
            override fun activeFingerprint() = storedCatalog()?.summary?.fingerprint
            override fun import(fileLabel: String, bytes: ByteArray, wanted: () -> Boolean) = importFromServer(fileLabel, bytes, wanted)
        }, BuildConfig.VERSION_NAME, SystemClock)
    }

    /** rc.7: the OBD modes; everything else in this class is the K-line/SSM path. */
    private val obd: ObdVehiclePath = ObdVehiclePath(_ui, { prefs }, scope, access, graph.runSequencer, bluetooth, obdBackend, object : ObdUsbHost {
        override fun ready() = openPort()?.let { usb?.hasPermission(it) } == true
        override fun blocker(): String? {
            val dev = openPort()
            return adapterStartBlocker(dev?.deviceName, dev != null && usb?.hasPermission(dev) == true, identified)
        }
        override fun open() = openUsb(openPort()?.deviceName ?: throw IOException("adapter gone"), reattachable = false) {}
    }, ::activeCatalog, { scope.launch { refreshUi() } }, { synthetic -> faults.atObdRunStart(synthetic) })

    private val faults: FaultCodePath = FaultCodePath(_ui, { prefs }, scope, access, graph.runSequencer,
        { FaultHistory(DirectoryDefinitionFiles(graph.vehicles.directory(FAULTS))) }, object : FaultCodeHost {
            override fun catalog() = storedCatalog()
            override fun usbOpener(): (() -> UsbBulkIo)? = openPort()?.takeIf { usb?.hasPermission(it) == true }
                ?.let { dev -> { openUsb(dev.deviceName, reattachable = false) {} } }
            override fun ecuKey(init: SsmInitResponse): String { onEcuIdentified(init.romIdHex()); return ecuKey.orEmpty() }
            override val obd get() = this@DailyVehicleFeature.obd
        })

    private val learning = LearningPath(_ui, scope, graph.runSequencer, object : LearningHost {
        override fun catalog() = storedCatalog()
        override fun ecuKey(init: SsmInitResponse): String { onEcuIdentified(init.romIdHex()); return ecuKey.orEmpty() }
        override fun vehicle() = graph.vehicles.garage.value.active
        override fun files(vehicleId: String) = DirectoryDefinitionFiles(graph.vehicles.directory(LEARNING, vehicleId))
        override fun connectionOf(vehicleId: String) = graph.scopeOf(vehicleId)
        override val apiFactory get() = graph.apiFactory
        override fun requestSync() = graph.requestSync()
        override fun connection() = graph.connectionScope()
        override fun runId() = graph.session.snapshot.value.runId
        override fun onKLine(catalog: ProductCatalog, synthetic: Boolean, use: (VehicleTransport) -> String?) = faults.onKLine(catalog, synthetic) { t, _ -> use(t) }
    })

    private val learningRanges by lazy { LearningRangesSync(graph::connectionScope, graph.apiFactory, learning, SystemClock) }

    /** Trouble codes first, then the learned values of an add-on; null when there is nothing to read. */
    private fun atRunStart(cat: ProductCatalog, synthetic: Boolean): ((SsmReader, () -> Boolean) -> Unit)? {
        val codes = faults.atRunStart(cat, synthetic)
        val learned = learning.atRunStart(cat, synthetic)
        if (codes == null && learned == null) return null
        return { reader, active ->
            codes?.invoke(reader)
            if (active()) learned?.invoke(reader, active)
        }
    }

    private val obdMode: Boolean get() = _ui.value.mode.obd

    init {
        scope.launch { refreshUi() }
        scope.launch { serverDefinition.status.collect { st -> _ui.update { it.copy(serverDefinition = st) } } }
    }

    // ---- VehicleFeature -------------------------------------------------------------------

    override fun catalog(): ParameterCatalog? = if (obdMode) obd.catalog().vocabulary else activeCatalog()?.vocabulary()

    override fun gauge(parameterId: String): GaugeHint? = if (obdMode) null else activeCatalog()?.gauge(parameterId)

    override fun expectedHz(ecuIds: List<String>): Double? =
        if (ecuIds.isEmpty() || obdMode) null // OBD: depends on the adapter and the car; not guessed
        else activeCatalog()?.let { DailyCatalogBridge.fastestHz(it.bind(ecuIds, null), ecuIds, continuous = _ui.value.fastReads) }

    override fun definitionFingerprint(): String? = if (obdMode) obd.catalog().fingerprint else activeCatalog()?.summary?.fingerprint

    /** S13: links of the last remote switch: read before it, opened by it, opened to go back. */
    @Volatile private var beforeSwitch: Link? = null
    @Volatile private var switched: Link? = null
    @Volatile private var restored: Link? = null

    override fun ecuBindings(ecuIds: List<String>, targetHz: Double, remoteSwitch: Boolean): List<SourceBinding> =
        bindEcu(ecuIds, targetHz, remoteSwitch, restore = false)

    override fun restoreBindings(ecuIds: List<String>, targetHz: Double): List<SourceBinding> =
        bindEcu(ecuIds, targetHz, remoteSwitch = true, restore = true)

    /** [restore] (with [remoteSwitch]): the stopped link of a failed switch is replaced by the previous items. */
    @Synchronized
    private fun bindEcu(ecuIds: List<String>, targetHz: Double, remoteSwitch: Boolean, restore: Boolean): List<SourceBinding> {
        val mode = _ui.value.mode
        if (mode.obd) {
            if (remoteSwitch) refuse(tr("OBD での記録中は、遠隔から項目を変更できません"))
            val bound = obd.bind(ecuIds, targetHz, graph.runStartTrigger, graph.runtimePrefs.usbAutoStart.value)
            runAuthToken = bound.authorization?.runToken
            runAuthGeneration = graph.runSequencer.currentGeneration
            return listOf(bound.binding)
        }
        val cat = activeCatalog() ?: refuse(tr("定義XMLが読み込まれていません（設定 > 車両）"))
        if (mode == VehicleSourceMode.OPENPORT && cat.summary.synthetic) {
            refuse(tr("合成定義では実車を読み取りません。所有者の定義ファイルを読み込むか、合成 ECU モードにしてください"))
        }
        if (mode == VehicleSourceMode.SYNTHETIC_SSM && !cat.summary.synthetic) {
            refuse(tr("合成 ECU モードでは同梱の合成定義を使います（設定 > 車両）"))
        }
        val ids = ecuIds.distinct()
        if (ids.isEmpty() || ids.size != ecuIds.size) refuse(tr("ECU 項目の指定が不正です"))
        val limits = ProfileLimits()
        if (ids.size > limits.maxEcuParameters) refuse(tr("ECU 項目が多すぎます（{0} > {1}）", ids.size, limits.maxEcuParameters))
        if (targetHz != AcquisitionRequest.FASTEST && targetHz !in limits.ecuHz) refuse(tr("取得周期 {0} Hz は使えません", targetHz))
        val vocab = cat.vocabulary()
        val items = cat.items().associateBy { it.parameterId }
        val notInCatalog = ids.filter { vocab.find(it) == null }
        if (notInCatalog.isNotEmpty()) refuse(tr("読めない項目があります: ") + notInCatalog.joinToString { names(items, it) })
        val pre = cat.bind(ids, null)
        // Standard items must be bound now; ECU-specific ones are bound after the ECU init (ROM ID).
        val unbound = ids.filter { it !in pre.addresses && items[it]?.kind != CatalogItemKind.ECU_SPECIFIC }
        if (unbound.isNotEmpty()) refuse(tr("読めない項目があります: ") + unbound.joinToString { names(items, it) })
        // ECU-specific items are bound only after the ECU init: when nothing is bound yet the
        // capacity check runs after the init (rebindAfterInit below) instead of refusing here.
        if (pre.addresses.isNotEmpty()) DailyCatalogBridge.kLineRefusal(pre, ids, targetHz)?.let { refuse(it) }

        // Run / switch authorization (vehicle only; the synthetic ECU touches no adapter).
        // S11: reads of this run (reconnects and remote switches included) belong to the registration it starts under.
        if (!remoteSwitch) capabilities.beginRun(graph.connectionScope()?.registrationKey)
        var auth: DailyRunAuthorization? = null
        var ticket: SwitchTicket? = null
        val factory: VehicleTransportFactory
        val adapterOpen = AdapterOpenResult()
        var openPortFactory: DailyVehicleTransportFactory? = null
        if (remoteSwitch) {
            val link = current
            if (link == null || link.stopped != restore || linkRunId == null || graph.session.snapshot.value.runId != linkRunId) {
                refuse(tr("記録中の ECU 読取がないため遠隔変更できません"))
            }
            if (!restore && link.ssm.state.value.status != SourceStatus.RUNNING) refuse(tr("ECU を読み取れていないため遠隔変更できません"))
            auth = link.auth
        }
        when (mode) {
            VehicleSourceMode.OPENPORT -> {
                val dev = openPort() ?: refuse(tr("OpenPort が接続されていません"))
                if (usb?.hasPermission(dev) != true) refuse(tr("OpenPort の USB 使用許可がありません（アダプター確認から許可してください）"))
                if (!remoteSwitch) {
                    auth = when (val r = access.authorizeRun(graph.runStartTrigger, graph.runtimePrefs.usbAutoStart.value)) {
                        is DailyVehicleAccess.Result.Authorized -> r.authorization
                        is DailyVehicleAccess.Result.Refused -> refuse(r.reason)
                    }
                    // Review P1-2: this authorization belongs to the run being started (its end revokes only it).
                    runAuthToken = auth?.runToken
                    runAuthGeneration = graph.runSequencer.currentGeneration
                } else {
                    ticket = (if (restore) auth?.grantRestore() else auth?.grantSwitch()) ?: refuse(tr("車両読取の認可が終了しています"))
                }
                val a = auth!!
                val name = dev.deviceName
                var openedName = name // S10: the re-attached adapter of the same run has a new name
                val opf = DailyVehicleTransportFactory(a, SystemClock, switchTicket = ticket,
                    // Re-attached but not permitted yet: wait like for an absent adapter, spend no reconnect.
                    adapterPresent = { openPort()?.let { usb?.hasPermission(it) } == true }) { openUsb(name, a.automatic) { openedName = it } }
                openPortFactory = opf
                // S8: only notes how the open ended (diagnostics); result and exceptions are unchanged.
                factory = VehicleTransportFactory {
                    try {
                        opf.open().also {
                            adapterOpen.last = AdapterResult(openedName, null)
                            onAdapterIdentified(opf.identified(openedName))
                        }
                    } catch (e: Exception) {
                        // S10: waiting for a detached adapter says nothing about the adapter.
                        if (openPort() != null) {
                            adapterIssueOfOpenFailure(e is VehicleSafetyRefusedException, opf.lastFailedStep, opf.lastFirmware)
                                ?.let { adapterOpen.last = AdapterResult(openedName, it) }
                            onAdapterIdentified(opf.identified(openedName))
                        }
                        throw e
                    }
                }
            }
            VehicleSourceMode.SYNTHETIC_SSM -> {
                factory = DailyCatalogBridge.syntheticTransportFactory(SystemClock)
                    ?: refuse(tr("このビルドには合成 ECU がありません"))
            }
            VehicleSourceMode.ELM327_BLUETOOTH, VehicleSourceMode.OPENPORT_CAN -> error("handled by ObdVehiclePath")
        }
        val provenance = if (mode == VehicleSourceMode.OPENPORT) Provenance.MEASURED else Provenance.SYNTHETIC
        val ssm = SsmEcuSource(factory, pre.addresses, scope, SystemClock,
            SsmEcuSourceConfig(
                reconnectDelaysMs = DailyVehicleLimits.RECONNECT_BACKOFF_MS,
                maxTargetHz = limits.ecuHz.endInclusive,
                slowParameters = DailyCatalogBridge.slowParameters,
                fastReads = _ui.value.fastReads,
            ),
            provenance,
            rebindAfterInit = { init ->
                onEcuIdentified(init.romIdHex())
                observeEcu(init, cat.summary.fingerprint, provenance)
                if (provenance == Provenance.MEASURED) rememberDeliverable(cat, init)
                val b = cat.bind(ids, init).also { onRebound(it) }
                // Review P1-1: re-check K-Line capacity with the ECU-specific items now bound.
                // Over capacity -> the source stops with this reason (no silent rate shortfall).
                DailyCatalogBridge.kLineRefusal(b, ids, targetHz)?.let {
                    message(tr("ECU 接続後の確認で停止しました: {0}", it))
                    throw VehicleSafetyRefusedException(it)
                }
                b.addresses
            },
            // Not on a remote switch: the recording goes on and they were read when it started.
            beforeFirstCycle = if (remoteSwitch) null else atRunStart(cat, provenance == Provenance.SYNTHETIC),
            reconnectDelay = openPortFactory?.takeIf { auth?.automatic == true }?.let { f -> f::nextReconnectDelayMs })
        // Without a fixed rate a switch is judged against single reads, which is what a link that cannot do better falls back to.
        val expectedHz = DailyCatalogBridge.expectedHz(pre, ids, targetHz)
        val link = Link(ssm, openPortFactory, auth, adapterOpen, expectedHz)
        if (restore) restored = link
        else { beforeSwitch = if (remoteSwitch) current else null; switched = link.takeIf { remoteSwitch }; restored = null }
        val tapped = LinkSource(link) { o -> onObservation(o) }
        val w = scope.launch {
            ssm.state.collect { st ->
                if (link.stopped || current !== link) return@collect
                val a = link.auth
                // S10: an automatic run keeps waiting for the ECU (engine not started yet, ACC only).
                val waiting = link.keepsWaiting(st)
                // S8: the source retries these by itself (same classification as the diagnosis screen).
                val retried = st.status == SourceStatus.ERROR &&
                    ecuIssueOf(st.status, st.detail).let { it == DiagIssue.ECU_INIT_FAILED || it == DiagIssue.ECU_NO_RESPONSE }
                val settingFailed = if (link.adapterOpen.last?.issue == DiagIssue.ADAPTER_SETTING_FAILED) tr("OpenPort の通信設定に失敗: ") else ""
                val line = if (waiting && openPort() == null) tr("アダプター再接続待ち")
                else if (waiting && st.status != SourceStatus.RUNNING && openPort()?.let { usb?.hasPermission(it) } == false) tr("USB の使用許可待ち")
                else if (waiting && a!!.standingBy && st.status != SourceStatus.RUNNING) settingFailed + STANDBY_LINE else when (st.status) {
                    SourceStatus.RUNNING -> tr("読取中") + when (st.detail) {
                        SsmEcuSource.CONTINUOUS -> tr("・連続")
                        SsmEcuSource.CONTINUOUS_SHORTENED -> tr("・連続（4バイト項目の一部は上位3バイト）")
                        SsmEcuSource.CONTINUOUS_GIVEN_UP -> tr("・連続は中止")
                        SsmEcuSource.SINGLE_READS_TCU -> tr("・1回ずつ（変速機の項目あり）")
                        else -> st.detail?.takeIf { it.startsWith(SsmEcuSource.SINGLE_READS) }
                            ?.let { tr("・1回ずつ（{0}番地。連続は{1}番地まで）", it.removePrefix(SsmEcuSource.SINGLE_READS), SsmProtocol.ADDRESSES_PER_REQUEST) }.orEmpty()
                    } + (if (provenance == Provenance.SYNTHETIC) tr("（合成）") else "")
                    SourceStatus.CONNECTING -> if ((a?.consecutiveReconnects ?: 0) > 0)
                        tr("再接続 {0}/{1}", a!!.consecutiveReconnects, DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS) else tr("接続中")
                    SourceStatus.UNAVAILABLE -> settingFailed + tr("再接続待ち（{0}/{1}）", a?.consecutiveReconnects ?: 0, DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS)
                    SourceStatus.ERROR -> (if (retried) tr("ECU 再接続待ち: ") else tr("ECU 停止: ")) + settingFailed + (st.detail ?: tr("エラー")) +
                        (link.factory?.lastFailedStep?.let { " [$it]" } ?: "")
                    else -> st.status.name
                }
                _ui.update { it.copy(linkLine = line) }
                // How the ECU is read decides the rate; no values and no identifiers.
                if (st.status == SourceStatus.RUNNING) st.detail?.let { android.util.Log.i("RomLoggerEcu", "read mode: $it") }
                if (st.status == SourceStatus.RUNNING && a?.automatic == true) _ui.update { it.copy(message = null) }
                if (st.status == SourceStatus.ERROR && !waiting && !retried) {
                    // ECU stops; GNSS/IMU keep recording (their own channel). No restart from here.
                    _ui.update { it.copy(message = tr("ECU の読取を停止しました（GNSS/IMU の記録は継続）。再開は記録を停止してから開始し直してください")) }
                }
            }
        }
        synchronized(linkLock) {
            watches += w
            if (ticket != null && !restore) pendingTicket = ticket
        }
        _ui.update { it.copy(message = null, linkLine = tr("接続中")) }
        return listOf(SourceBinding(tapped, AcquisitionRequest(ids, targetHz)))
    }

    override fun importDefinition(uri: Uri) {
        // Review P1-4: locked by the run state (starting/recording/stopping), not by the link.
        if (!graph.runSequencer.tryBeginMaintenance()) { message(RUN_LOCKED_DEFINITION); return }
        _ui.update { it.copy(busy = true, definitionError = null) }
        scope.launch {
            try { importNow(uri) } finally { graph.runSequencer.endMaintenance() }
        }
    }

    private fun importNow(uri: Uri) {
        run {
            val result = try {
                val label = displayName(uri)
                val bytes = readCapped(uri)
                store.import(label, bytes, synthetic = false)
            } catch (e: Exception) {
                ImportResult.Rejected(if (e is TooLarge) tr("ファイルが大きすぎます（上限 {0} MB）", DailyCatalogBridge.MAX_IMPORT_BYTES / 1024 / 1024) else tr("読み込めませんでした（{0}）", e.javaClass.simpleName))
            }
            afterImport(result)
        }
    }

    override fun fetchServerDefinition() {
        if (graph.runSequencer.runActive) { message(RUN_LOCKED_DEFINITION); return }
        scope.launch { runCatching { serverDefinition.runOnce(force = true) } }
    }

    override fun syncServerDefinition(): Boolean {
        val definition = serverDefinition.runOnce()
        return learningRanges.runOnce() || definition
    }

    private fun importFromServer(label: String, bytes: ByteArray, wanted: () -> Boolean): ImportResult? {
        if (!graph.runSequencer.tryBeginMaintenance()) return null
        try {
            if (!wanted()) return null
            // The bundled demo definition is no definition of a car, wherever it comes from.
            if (SyntheticProductDefinition.isBundled(bytes)) {
                return ImportResult.Rejected(tr("アプリ同梱の合成デモ定義です"))
            }
            val result = store.import(label, bytes)
            if (result is ImportResult.Imported) {
                onDefinitionReplaced(tr("Serverの定義XMLを取り込みました"))
                refreshUi()
            }
            return result
        } finally {
            graph.runSequencer.endMaintenance()
        }
    }

    override fun loadSyntheticDefinition() {
        if (!_ui.value.debugMode) return
        if (!graph.runSequencer.tryBeginMaintenance()) { message(RUN_LOCKED_DEFINITION); return }
        _ui.update { it.copy(busy = true, definitionError = null) }
        scope.launch {
            try {
                val bytes = DailyCatalogBridge.syntheticDefinitionBytes()
                afterImport(if (bytes == null) ImportResult.Rejected(tr("このビルドには合成定義が同梱されていません"))
                    else store.import(SyntheticProductDefinition.FILE_LABEL, bytes, synthetic = true))
            } finally {
                graph.runSequencer.endMaintenance()
            }
        }
    }

    override fun checkAdapter() {
        if (_ui.value.busy) return
        // Review P1-3: never beside a run (starting/recording) — the same device exclusion as recording.
        if (graph.runSequencer.runActive || linkActive() || obd.active) { message(RUN_LOCKED_ADAPTER); return }
        if (_ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH) { obd.checkBluetooth(); return }
        val mgr = usb ?: run { _ui.update { it.copy(adapterLine = tr("USB を使えません"), adapterOk = false) }; return }
        val unknown = runCatching { mgr.deviceList.values.any { UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.UNKNOWN } }.getOrDefault(false)
        val dev = openPort()
        if (dev == null) {
            clearAdapter(if (unknown) tr("対応していない USB 機器です（OpenPort 2.0 のみ）") else tr("OpenPort が見つかりません"))
            return
        }
        if (!mgr.hasPermission(dev)) {
            mgr.requestPermission(dev, UsbAttachHandler.permissionPendingIntent(ctx))
            clearAdapter(tr("USB の使用許可を求めました。許可してから、もう一度「アダプター確認」を押してください"))
            return
        }
        if (!graph.runSequencer.tryBeginMaintenance()) { message(RUN_LOCKED_ADAPTER); return }
        checkedAdapter = AdapterResult(dev.deviceName, DiagIssue.ADAPTER_CHECKING)
        _ui.update { it.copy(busy = true, adapterLine = tr("確認中…"), adapterOk = false) }
        scope.launch {
            // One-link semaphore shared with every run link: the USB device is never opened twice.
            val release = access.tryAcquireAdapter()
            if (release == null) {
                graph.runSequencer.endMaintenance()
                checkedAdapter = null
                _ui.update { it.copy(busy = false, adapterLine = tr("アダプターを使用中のため確認できません"), adapterOk = false) }
                return@launch
            }
            try { identifyAdapter(mgr, dev) } finally {
                release()
                graph.runSequencer.endMaintenance()
            }
        }
    }

    private fun identifyAdapter(mgr: UsbManager, dev: UsbDevice) {
        run {
            var ok = false
            var issue: DiagIssue? = DiagIssue.ADAPTER_OPEN_FAILED // S8: until the adapter is open
            val line = try {
                // Identify only (`ati`, `atr 16`, `ata`): no K-line channel, nothing sent to the vehicle.
                val s = OpenPortSession(AndroidUsbBulkIo.open(mgr, dev), SystemClock)
                issue = DiagIssue.ADAPTER_IDENTIFY_FAILED // S8: until identified
                try {
                    val id = s.identify()
                    issue = adapterIssueOfIdentity(id.firmware, id.batteryMillivolts)
                    val a = IdentifiedAdapter(dev.deviceName, id.firmware, id.batteryMillivolts)
                    identified = a
                    ok = a.ok
                    a.line
                } finally {
                    s.close()
                }
            } catch (e: Exception) {
                identified = null
                if (issue == null) issue = DiagIssue.ADAPTER_IDENTIFY_FAILED // identified, but closing it failed
                tr("識別に失敗しました（{0}）", e.javaClass.simpleName)
            }
            if (openPort()?.deviceName != dev.deviceName) {
                // S8 (#66): detached during the check; its result must not replace the detach.
                _ui.update { it.copy(busy = false) }
                clearAdapter(ADAPTER_DETACHED)
                return
            }
            checkedAdapter = AdapterResult(dev.deviceName, issue)
            _ui.update { it.copy(busy = false, adapterLine = line, adapterOk = ok) }
            refreshUi()
        }
    }

    override fun setSafetyAcknowledged(acknowledged: Boolean) {
        val stored = access.acknowledgement.set(acknowledged)
        if (!stored) message(tr("安全確認を保存できませんでした"))
        if (!acknowledged && !obd.withdraw()) access.endRun()
        scope.launch { refreshUi() }
    }

    override fun setSourceMode(mode: VehicleSourceMode) {
        if (mode == VehicleSourceMode.SYNTHETIC_SSM && !_ui.value.debugMode) return
        if (!graph.runSequencer.tryBeginMaintenance()) { message(tr("記録中（開始・停止の処理中を含む）は切り替えられません")); return }
        try {
            val before = _ui.value.mode
            prefs.edit().putString(KEY_MODE, mode.name).apply()
            _ui.update { it.copy(mode = mode, message = null) }
            if (before != mode && (before.obd || mode.obd)) {
                obd.onModeChanged(if (mode != VehicleSourceMode.ELM327_BLUETOOTH && openPort() != null) ADAPTER_ATTACHED else ObdVehiclePath.NOT_CHECKED)
            }
            graph.requestSync()
        } finally {
            graph.runSequencer.endMaintenance()
        }
        scope.launch { refreshUi() }
    }

    override fun refreshAdapters() {
        if (_ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH) scope.launch { refreshUi() }
    }

    override fun scanBluetooth() { if (_ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH && !_ui.value.busy) obd.scan() }
    override fun selectBluetoothDevice(key: String) = obd.selectDevice(key)
    override fun setBluetoothLink(link: io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice) = obd.setLink(link)
    override fun setMakerSet(id: String?) = obd.setMakerSet(id)
    override fun definitionSources(): String? = runCatching { obd.definitionSources() }.getOrNull()

    override fun readFaults() = faults.read()
    override fun clearFaults(confirmed: Set<String>) = faults.clear(confirmed)
    override fun sendLearning(vehicleId: String) = learning.send(vehicleId)
    override fun readLearning() = learning.read()
    override fun saveLearningCsv(id: String, uri: Uri) = learning.saveCsv(id) { ctx.contentResolver.openOutputStream(uri, "wt") }
    override fun setRiskyAllowed(allowed: Boolean) = faults.setRiskyAllowed(allowed)

    override fun setFastReads(enabled: Boolean) {
        if (!graph.runSequencer.tryBeginMaintenance()) { message(tr("記録中（開始・停止の処理中を含む）は切り替えられません")); return }
        try {
            prefs.edit().putBoolean(KEY_FAST_READS, enabled).apply()
            _ui.update { it.copy(fastReads = enabled, message = null) }
        } finally {
            graph.runSequencer.endMaintenance()
        }
        scope.launch { refreshUi() }
    }

    override fun setDebugMode(enabled: Boolean) {
        if (!graph.runSequencer.tryBeginMaintenance()) { message(tr("記録中（開始・停止の処理中を含む）は切り替えられません")); return }
        try {
            // Only the synthetic source belongs to the debug mode; the owner's adapter choice stays.
            val mode = _ui.value.mode.takeIf { it != VehicleSourceMode.SYNTHETIC_SSM } ?: VehicleSourceMode.OPENPORT
            devicePrefs.edit().putBoolean(KEY_DEBUG, enabled).apply()
            prefs.edit().putString(KEY_MODE, mode.name).apply()
            if (!enabled) obd.onDebugModeOff()
            runtimeSupport.clear() // may belong to the other definition
            _ui.update { it.copy(debugMode = enabled, mode = mode, message = null) }
            graph.requestSync()
        } finally {
            graph.runSequencer.endMaintenance()
        }
        scope.launch { refreshUi(); serverDefinition.localDefinitionChanged() }
    }

    /** A run identified the adapter itself: the settings show that instead of "unplugged" or an old check. */
    private fun onAdapterIdentified(adapter: IdentifiedAdapter?) {
        if (adapter == null) return
        synchronized(linkLock) {
            if (openPort()?.deviceName != adapter.deviceName) return // unplugged again meanwhile
            identified = adapter
            _ui.update { it.copy(adapterLine = adapter.line, adapterOk = adapter.ok) }
        }
        scope.launch { refreshUi() }
    }

    override fun onUsbAttached() {
        _ui.update { if (it.adapterLine == ADAPTER_DETACHED) it.copy(adapterLine = ADAPTER_ATTACHED) else it }
        scope.launch { refreshUi() }
    }

    override fun onUsbDetached() {
        if (_ui.value.mode == VehicleSourceMode.ELM327_BLUETOOTH) {
            // rc.7: not the adapter in use. Only what was known about the USB one is gone.
            synchronized(linkLock) { identified = null; checkedAdapter = null }
            return
        }
        // S10: a USB-started run is kept for the detach grace time (UsbAutoStartController ends it after
        // that), so its ECU link must be able to come back with the adapter. Other runs: final, as before.
        val keep = graph.runtimePrefs.usbStartedRun && access.current?.automatic == true
        if (!keep) access.endRun()
        val resumes = keep && current?.let { l ->
            !l.stopped && l.auth?.mayReconnect == true && !SsmEcuSource.isFinal(l.ssm.state.value)
        } == true || keep && obd.mayResume()
        obd.onAdapterGone()
        // Same lock as endRunState, which hands the open result of the run over to checkedAdapter.
        synchronized(linkLock) { identified = null; checkedAdapter = null; current?.adapterOpen?.last = null }
        _ui.update {
            it.copy(adapterLine = ADAPTER_DETACHED, adapterOk = false,
                message = if (current != null && _ui.value.mode == VehicleSourceMode.OPENPORT || obd.active)
                    if (resumes) RESUME_MESSAGE
                    else tr("アダプターが外されたため ECU の読取を停止しました")
                else it.message)
        }
        scope.launch { refreshUi() }
    }

    override fun onVehicleChanged() {
        store = openStore()
        ecuKey = null
        runtimeSupport.clear()
        pastEcuFailure = null
        startRefusedGeneration = 0
        definitionKnown = false
        val now = _ui.value
        val mode = storedMode()
        // The USB adapter stays what it is; a Bluetooth one belongs to the vehicle.
        val sameUsb = now.mode.usesUsb && mode.usesUsb
        _ui.value = VehicleUi(mode = mode, debugMode = now.debugMode, fastReads = prefs.getBoolean(KEY_FAST_READS, true),
            safetyAcknowledged = access.acknowledgement.isAcknowledged,
            adapterLine = if (sameUsb) now.adapterLine else if (mode != VehicleSourceMode.ELM327_BLUETOOTH && openPort() != null) ADAPTER_ATTACHED else ObdVehiclePath.NOT_CHECKED,
            adapterOk = sameUsb && now.adapterOk)
        obd.onVehicleChanged()
        faults.onVehicleChanged()
        learning.onVehicleChanged()
        serverDefinition.registrationChanged()
        scope.launch { refreshUi() }
    }

    override fun onVehicleRemoved(id: String) {
        graph.vehicles.prefs(PREFS, id).let { p ->
            p.edit().apply { (p.all.keys - DEVICE_KEYS).forEach(::remove) }.apply()
        }
        learning.onVehicleRemoved(id)
        for (base in listOf(DEFINITIONS, FAULTS, LEARNING)) graph.vehicles.directory(base, id).deleteRecursively()
    }

    override fun onRunEnded() = endRunState(null)

    /** Review P1-2: the end of run [runGeneration]; a late end of an earlier run changes nothing. */
    override fun onRunEnded(runGeneration: Long) {
        if (runGeneration < graph.runSequencer.currentGeneration) return
        endRunState(runAuthToken.takeIf { runAuthGeneration == runGeneration })
    }

    private fun endRunState(token: String?) {
        if (!obd.endRun()) { if (token != null) access.endRun(token) else access.endRun() }
        runAuthToken = null; runAuthGeneration = 0
        synchronized(snapshotLock) { runCatalog = null; runCatalogGeneration = -1 }
        synchronized(linkLock) {
            watches.forEach { it.cancel() }; watches.clear()
            // S8: the open of the ended run is the newest evidence about the adapter (null again after a detach).
            current?.adapterOpen?.last?.let { checkedAdapter = it }
            keepEcuFailure(current)
            current = null; pendingTicket = null
            beforeSwitch = null; switched = null; restored = null
        }
        linkRunId = null
        _ui.update { it.copy(linkLine = tr("停止中"), message = it.message.takeIf { m -> m != RESUME_MESSAGE }) }
        scope.launch { refreshUi() }
    }

    override fun onStartRefused(message: String) {
        // S8: refusals while recording come from a remote switch, not from a start attempt.
        val seq = graph.runSequencer
        if (seq.currentPhase != RunSequencer.Phase.RUNNING) startRefusedGeneration = seq.currentGeneration
        message(message)
    }

    override fun diagnosticFacts(): VehicleDiagFacts {
        val devices = runCatching { usb?.deviceList?.values?.toList() }.getOrNull().orEmpty()
        val dev = devices.firstOrNull { UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.OPENPORT2 }
        val link = current
        // In a run only its own open counts (no result of an earlier check or run); only for the attached device.
        val adapter = (if (link != null) link.adapterOpen.last else checkedAdapter)?.takeIf { it.deviceName == dev?.deviceName }
        val ecuStatus = link?.ssm?.state?.value?.status
        // The stored catalog is parsed at most once per process (by the first refreshUi or here).
        val syntheticDefinition =
            if (definitionKnown) _ui.value.definition?.synthetic else activeCatalog()?.summary?.synthetic
        val refused = startRefusedGeneration
        val facts = VehicleDiagFacts(
            syntheticEcu = _ui.value.mode == VehicleSourceMode.SYNTHETIC_SSM,
            usb = when {
                dev != null -> UsbPresence.OPENPORT
                devices.isNotEmpty() -> UsbPresence.UNSUPPORTED_DEVICE
                else -> UsbPresence.NONE
            },
            usbPermission = usbPermission(dev),
            adapterAccepted = adapter != null && adapter.issue == null,
            adapterIssue = adapter?.issue,
            definition = when (syntheticDefinition) {
                null -> DefinitionFact.NONE
                true -> DefinitionFact.SYNTHETIC
                false -> DefinitionFact.OWNER
            },
            safetyAcknowledged = access.acknowledgement.isAcknowledged,
            startRefused = refused != 0L && refused == graph.runSequencer.currentGeneration,
            reconnecting = link != null && !link.stopped && (link.auth?.consecutiveReconnects ?: 0) > 0 &&
                (ecuStatus == SourceStatus.CONNECTING || ecuStatus == SourceStatus.UNAVAILABLE),
            standingBy = link != null && link.keepsWaiting(link.ssm.state.value) &&
                (link.auth?.standingBy == true || link.adapterOpen.last?.issue == DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE),
            lastEcuFailure = link?.ssm?.lastFailure
                ?: pastEcuFailure?.takeIf { it.first == graph.runSequencer.currentGeneration }?.second,
        )
        return if (obdMode) obd.diagnosticFacts(facts) else facts
    }

    /** S8: a permission held now wins over the last dialog result; that result only counts for the same device type. */
    private fun usbPermission(dev: UsbDevice?): UsbPermissionFact {
        if (dev == null) return UsbPermissionFact.NOT_GRANTED
        if (runCatching { usb?.hasPermission(dev) }.getOrNull() == true) return UsbPermissionFact.GRANTED
        if (graph.usbAttach.device.value != UsbDeviceKey(dev.vendorId, dev.productId)) return UsbPermissionFact.NOT_GRANTED
        return when (graph.usbAttach.state.value) {
            UsbAttachState.PERMISSION_PENDING -> UsbPermissionFact.PENDING
            UsbAttachState.PERMISSION_DENIED -> UsbPermissionFact.DENIED
            UsbAttachState.NONE, UsbAttachState.ATTACHED_UNSUPPORTED -> UsbPermissionFact.NOT_GRANTED
        }
    }

    /** Review P1-1: the new link (started by the switch) must deliver an ECU value; else it is stopped. */
    override fun awaitSwitchReady(timeoutMs: Long, aborted: () -> Boolean): String? = awaitLink(timeoutMs, aborted, judgeQuality = true)

    override fun awaitRestored(timeoutMs: Long, aborted: () -> Boolean): String? =
        awaitLink(timeoutMs, aborted, judgeQuality = false).also { r ->
            if (r == null) message(tr("遠隔の計測変更で ECU を正常に読み取れなかったため、元の計測に戻しました"))
        }

    /** S13: see [SwitchRestoreRule]. Passive: opens nothing. */
    override fun restoreRefusal(failure: String): String? {
        val link = current ?: return EcuReadinessReasons.NO_LINK
        val synthetic = link.factory == null
        val dev = openPort()
        return SwitchRestoreRule.refusal(failure,
            linkOpenConfirmed = synthetic || link.factory?.lastOpenOk == true,
            adapterPresent = synthetic || (dev != null && usb?.hasPermission(dev) == true),
            authorized = synthetic || link.auth?.isRevoked == false)
    }

    override fun switchEvidence(): kotlinx.serialization.json.JsonObject =
        SwitchEvidence.json(beforeSwitch?.meter, switched?.meter, restored?.meter)

    private fun awaitLink(timeoutMs: Long, aborted: () -> Boolean, judgeQuality: Boolean): String? {
        val link = current ?: return EcuReadinessReasons.NO_LINK
        // The switch is done: the session's current run/revision is the one the new link records into.
        val snap = graph.session.snapshot.value
        val run = snap.runId
        val rev = snap.profileRevisionId
        val r = link.readiness.await(link.ssm.state, timeoutMs, { aborted() || link.stopped },
            persisted = { run != null && rev != null && graph.session.ecuValuePersisted(run, rev) })
            ?: if (judgeQuality) link.readiness.awaitQuality(link.ssm.state, beforeSwitch?.meter?.summary(), link.meter,
                { aborted() || link.stopped }) else null
        if (r != null) {
            // Explicit safe state: the new ECU link stops (GNSS/IMU keep recording, nothing is deleted).
            link.stopped = true
            link.meter.stop()
            runCatching { link.ssm.stop() }
            _ui.update {
                it.copy(linkLine = tr("ECU 停止: 遠隔変更を確認できませんでした"),
                    message = tr("遠隔の計測変更で ECU を正常に読み取れなかったため ECU の読取を停止しました（GNSS/IMU の記録は継続）。再開は記録を停止してから開始し直してください"))
            }
        }
        return r
    }

    // ---- internals ------------------------------------------------------------------------

    private fun refuse(message: String): Nothing {
        message(message)
        throw VehicleStartRefused(message)
    }

    private fun message(m: String) = _ui.update { it.copy(message = m) }

    private fun linkActive(): Boolean = current?.let { !it.stopped } == true

    /**
     * Review P1-4: one catalog snapshot per run (fingerprint, vocabulary and bindings of the start and
     * of every remote switch come from it); outside a run the stored active catalog.
     */
    private fun activeCatalog(): ProductCatalog? {
        val seq = graph.runSequencer
        if (!seq.runActive) return storedCatalog()
        val gen = seq.currentGeneration
        synchronized(snapshotLock) {
            if (runCatalogGeneration == gen) return runCatalog
            val c = storedCatalog()
            runCatalog = c
            runCatalogGeneration = gen
            return c
        }
    }

    /** Outside debug mode a stored demo definition (also one from an older version) counts as "no definition". */
    private fun storedCatalog(): ProductCatalog? =
        runCatching { store.active() }.getOrNull()?.takeIf { _ui.value.debugMode || !it.summary.synthetic }

    private fun storedMode(): VehicleSourceMode = VehicleSourceMode.of(prefs.getString(KEY_MODE, null), devicePrefs.getBoolean(KEY_DEBUG, false))

    private fun names(items: Map<String, io.github.zawa356.romlogger.core.vehicle.product.CatalogItem>, id: String): String =
        items[id]?.let { itemName(it.name) + (it.unsupported?.let { r -> tr("（{0}）", reasonText(r)) } ?: "") } ?: id

    private fun openPort(): UsbDevice? = runCatching {
        usb?.deviceList?.values?.firstOrNull { UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.OPENPORT2 }
    }.getOrNull()

    /**
     * Opens the same OpenPort (by device name) for every open of the run; anything else is refused.
     * S10: a re-attached adapter gets a new device name, so an automatic run ([reattachable]) accepts it
     * under the new name; permission, firmware pin and pin 16 are checked again by the open path.
     */
    private fun openUsb(deviceName: String, reattachable: Boolean, onDevice: (String) -> Unit): UsbBulkIo {
        val mgr = usb ?: throw IOException("no USB")
        val original = runCatching { mgr.deviceList[deviceName] }.getOrNull()
            ?.takeIf { UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.OPENPORT2 }
        val d = original ?: openPort()?.takeIf { reattachable } ?: throw IOException("adapter gone")
        onDevice(d.deviceName)
        return AndroidUsbBulkIo.open(mgr, d)
    }

    private fun clearAdapter(line: String) {
        identified = null
        checkedAdapter = null
        _ui.update { it.copy(adapterLine = line, adapterOk = false) }
        scope.launch { refreshUi() }
    }

    private fun afterImport(result: ImportResult) {
        when (result) {
            is ImportResult.Imported -> {
                _ui.update { it.copy(busy = false) }
                onDefinitionReplaced(tr("定義ファイルを読み込みました"))
            }
            is ImportResult.Rejected -> _ui.update { it.copy(busy = false, definitionError = result.reason + tr("（以前の定義はそのまま）")) }
        }
        refreshUi()
        serverDefinition.localDefinitionChanged()
    }

    private fun onDefinitionReplaced(message: String) {
        runtimeSupport.clear()
        _ui.update { it.copy(definitionError = null, message = message) }
        graph.requestSync() // S11: the Server learns the new items without a run
    }

    private fun onRebound(binding: io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding) {
        for ((id, st) in binding.statuses) {
            when (st.support) {
                EcuParameterSupport.NOT_SUPPORTED -> runtimeSupport[id] = ParamSupportUi.NOT_SUPPORTED_BY_ECU
                EcuParameterSupport.DEFINITION_MISMATCH -> runtimeSupport[id] = ParamSupportUi.ECU_ID_MISMATCH
                EcuParameterSupport.COMMUNICATION_ERROR -> runtimeSupport[id] = ParamSupportUi.COMMUNICATION_FAILED
                else -> {}
            }
        }
        scope.launch { refreshUi() }
    }

    private fun onObservation(o: RawObservation) {
        var changed = false
        for (v in o.values) {
            if (v.value == null) continue
            if (o.provenance == Provenance.MEASURED) capabilities.onRead(v.parameterId)
            // Only MEASURED reads (real adapter) ever promote an item to VERIFIED.
            if (o.provenance == Provenance.MEASURED && runtimeSupport[v.parameterId] != ParamSupportUi.VERIFIED) {
                runtimeSupport[v.parameterId] = ParamSupportUi.VERIFIED
                persistVerified(v.parameterId)
                changed = true
            }
        }
        for (m in o.missing) {
            if (runtimeSupport[m.parameterId] == ParamSupportUi.VERIFIED) continue
            if (m.reason == SsmMissingReasons.DECODE_FAILED && o.provenance == Provenance.MEASURED) {
                if (runtimeSupport.put(m.parameterId, ParamSupportUi.NO_USABLE_VALUE) != ParamSupportUi.NO_USABLE_VALUE) changed = true
            }
            if (m.reason == SsmMissingReasons.TCU_NO_RESPONSE || m.reason == SsmMissingReasons.NO_RESPONSE || m.reason == SsmMissingReasons.BAD_RESPONSE) {
                if (runtimeSupport.put(m.parameterId, ParamSupportUi.COMMUNICATION_FAILED) != ParamSupportUi.COMMUNICATION_FAILED) changed = true
            }
        }
        if (changed) scope.launch { refreshUi() }
    }

    /**
     * Review P2: VERIFIED is per definition fingerprint AND connected ECU (salted hash). Until an ECU
     * was identified in this process nothing is shown as verified (no other ECU's past reads).
     */
    private fun verifiedKey(): String? {
        val ecu = ecuKey ?: return null
        return definitionFingerprint()?.let { "verified_" + it.takeLast(16) + "_" + ecu }
    }

    private fun onEcuIdentified(romIdHex: String) {
        val salt = prefs.getString(KEY_ECU_SALT, null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_ECU_SALT, it).apply()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest((salt + ":" + romIdHex).toByteArray(Charsets.UTF_8))
        val key = digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (key != ecuKey) {
            ecuKey = key
            runtimeSupport.clear() // another ECU: nothing from the previous one carries over
        }
    }

    /** S11: earlier reads count only for this same ECU and definition ([verifiedKey]). */
    private fun observeEcu(init: SsmInitResponse, definitionFingerprint: String, provenance: Provenance) {
        val key = ecuKey ?: return
        val before = verifiedKey()?.let { prefs.getStringSet(it, emptySet()).orEmpty() }.orEmpty()
        capabilities.onEcuIdentified(key, init, definitionFingerprint, provenance == Provenance.SYNTHETIC, before)
    }

    /** Which items the ECU connected last can deliver (item IDs only), so that the settings can list them while it is off. */
    private fun rememberDeliverable(cat: ProductCatalog, init: SsmInitResponse) {
        val ids = cat.items(init).filter { it.available }.map { it.parameterId }.toSet()
        prefs.edit().putStringSet(deliverableKey(cat), ids)
            .putStringSet(deliverableKey(cat) + "_instead", cat.standIns(init).map { (named, read) -> "$named=$read" }.toSet()).apply()
        // Only a run with an item of the transmission asks it; what it said stays known until it is asked again.
        if (init.transmission != null) prefs.edit().putStringSet(deliverableKey(cat) + "_tcu", ids).apply()
    }

    private fun deliverableKey(cat: ProductCatalog) = "deliverable_" + cat.summary.fingerprint.takeLast(16)

    /** The definition must fit the selected source, as for a run start ([ecuBindings]). */
    override fun capabilityView(registrationKey: String): CapabilityView? {
        // rc.7: the Server plans remote changes from this list, and those are refused in the OBD modes: nothing is reported.
        if (obdMode) return null
        val cat = activeCatalog() ?: return null
        if (cat.summary.synthetic != (_ui.value.mode == VehicleSourceMode.SYNTHETIC_SSM)) return null
        return CapabilityViews.of(cat, capabilities.current(registrationKey, cat.summary.fingerprint))
    }

    private fun persistVerified(id: String) {
        val key = verifiedKey() ?: return
        val set = prefs.getStringSet(key, emptySet()).orEmpty() + id
        prefs.edit().putStringSet(key, set).apply()
    }

    /** Rebuilds the UI state from the catalog, acknowledgement and adapter check. Off the main thread. */
    private fun refreshUi() = synchronized(refreshLock) { rebuildUi() }

    private fun rebuildUi() {
        if (obdMode) { refreshObdUi(); return }
        val cat = activeCatalog()
        faults.refresh(cat)
        learning.refresh(cat)
        val verified = verifiedKey()?.let { prefs.getStringSet(it, emptySet()).orEmpty() }.orEmpty()
        val mode = _ui.value.mode
        val acked = access.acknowledgement.isAcknowledged
        val deliverable = cat?.let { prefs.getStringSet(deliverableKey(it), null) }
        val deliverableTcu = cat?.let { prefs.getStringSet(deliverableKey(it) + "_tcu", null) }
        val instead = cat?.let { prefs.getStringSet(deliverableKey(it) + "_instead", null) }.orEmpty()
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val all = cat?.items().orEmpty()
        val names = all.associate { it.parameterId to it.name }
        val params = all.map { item ->
            val sameAs = instead.entries.firstOrNull { it.value == item.parameterId }?.key
            val onThisEcu = if (sameAs != null) true else (if (item.transmission) deliverableTcu else deliverable)?.contains(item.parameterId)
            val source = instead[item.parameterId]?.let { tr("この ECU では「{0}」({1}) を読みます", names[it], it.removePrefix("ecu.")) }
                ?: sameAs?.let { tr("「{0}」と同じ値です", names[it]) }
            val support = runtimeSupport[item.parameterId]
                ?: if (item.parameterId in verified) ParamSupportUi.VERIFIED
                else if (onThisEcu == false) ParamSupportUi.NOT_SUPPORTED_BY_ECU
                else if (item.available || onThisEcu == true) ParamSupportUi.CANDIDATE
                else when (item.unsupported) {
                    UnsupportedReason.CONVERSION_UNSUPPORTED -> ParamSupportUi.CONVERSION_UNSUPPORTED
                    UnsupportedReason.ECU_ID_MISMATCH -> ParamSupportUi.ECU_ID_MISMATCH
                    UnsupportedReason.NOT_SUPPORTED_BY_ECU -> ParamSupportUi.NOT_SUPPORTED_BY_ECU
                    UnsupportedReason.TRANSMISSION_NOT_SEEN -> ParamSupportUi.COMMUNICATION_FAILED
                    UnsupportedReason.AMBIGUOUS, UnsupportedReason.NOT_IN_DEFINITION, null -> ParamSupportUi.NOT_IN_DEFINITION
                }
            VehicleParamUi(item.parameterId, item.name, item.unit, item.kind == CatalogItemKind.ECU_SPECIFIC, support,
                // The catalog only knows the definition; what the connected ECU showed says more.
                source ?: if (support == ParamSupportUi.VERIFIED) null else if (item.transmission) tr("変速機の項目は実車で確認していません")
                else if (onThisEcu != null || runtimeSupport[item.parameterId] != null) null else item.detail ?: item.unsupported?.let { reasonText(it) },
                kindLabel = listOfNotNull(tr("変速機").takeIf { item.transmission }, when (item.kind) {
                    CatalogItemKind.CALCULATED -> tr("計算")
                    CatalogItemKind.SWITCH -> tr("スイッチ")
                    else -> null
                }).joinToString(tr("・")).ifEmpty { null },
                onThisEcu = onThisEcu, addresses = item.addresses)
        }
        val expectedHz = cat?.let { c ->
            BuiltInProfiles.PRODUCT.filter { it.ecuTargetHz == AcquisitionRequest.FASTEST }
                .associate { it.profileId to DailyCatalogBridge.fastestHz(c.bind(it.ecuParameters, null), it.ecuParameters, continuous = _ui.value.fastReads) }
        }.orEmpty() + listOfNotNull(graph.settings.settings.value.selectedEcuParameters.let { ids -> expectedHz(ids)?.let { SelectedItems.ID to it } })
        val blockers = ArrayList<String>()
        if (cat == null) blockers += tr("定義ファイルが読み込まれていません")
        when (mode) {
            VehicleSourceMode.OPENPORT -> {
                if (cat?.summary?.synthetic == true) blockers += tr("合成定義では実車を読み取りません")
                if (!acked) blockers += tr("車両読取の安全確認（初回のみ）")
                val dev = openPort()
                adapterStartBlocker(dev?.deviceName, dev != null && usb?.hasPermission(dev) == true, identified)?.let { blockers += it }
            }
            VehicleSourceMode.SYNTHETIC_SSM -> {
                if (cat != null && !cat.summary.synthetic) blockers += tr("合成 ECU モードでは合成定義を使います")
                if (DailyCatalogBridge.syntheticTransportFactory(SystemClock) == null) blockers += tr("このビルドには合成 ECU がありません")
            }
            VehicleSourceMode.ELM327_BLUETOOTH, VehicleSourceMode.OPENPORT_CAN -> return // changed meanwhile: the change refreshes again
        }
        _ui.update {
            it.copy(
                safetyAcknowledged = acked,
                definition = definitionUi(cat),
                params = params,
                expectedHz = expectedHz,
                startBlockers = blockers,
            )
        }
        definitionKnown = true
    }

    private fun definitionUi(cat: ProductCatalog?): DefinitionUi? = cat?.summary?.let { s ->
        DefinitionUi(s.fileLabel, s.version, s.fingerprint.takeLast(12), s.importedAtMs, s.totalParameters,
            s.mappedParameters, s.skippedEntries, s.synthetic)
    }

    /** rc.7: the definition XML is still shown and kept; only Subaru over CAN uses it. */
    private fun refreshObdUi() {
        val definition = definitionUi(storedCatalog())
        val params = obd.params()
        val adapters = obd.adapterUi()
        val blockers = obd.startBlockers()
        faults.refresh(null)
        learning.refresh(null)
        _ui.update {
            if (!it.mode.obd) it
            else it.copy(safetyAcknowledged = access.acknowledgement.isAcknowledged, definition = definition, params = params,
                expectedHz = emptyMap(), startBlockers = blockers, obd = adapters.copy(scanning = it.obd.scanning))
        }
        definitionKnown = true
    }

    private fun reasonText(r: UnsupportedReason): String = when (r) {
        UnsupportedReason.NOT_IN_DEFINITION -> tr("定義にありません")
        UnsupportedReason.CONVERSION_UNSUPPORTED -> tr("変換式に未対応")
        UnsupportedReason.ECU_ID_MISMATCH -> tr("この ECU の定義がありません（ECU 接続後に判定）")
        UnsupportedReason.NOT_SUPPORTED_BY_ECU -> tr("ECU が非対応")
        UnsupportedReason.AMBIGUOUS -> tr("定義内で複数一致（推測しません）")
        UnsupportedReason.TRANSMISSION_NOT_SEEN -> tr("変速機のコンピューターの応答を確認できていません")
    }

    private class TooLarge : IOException("too large")

    private fun readCapped(uri: Uri): ByteArray {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("cannot open")
        input.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                if (out.size() + n > DailyCatalogBridge.MAX_IMPORT_BYTES) throw TooLarge()
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun displayName(uri: Uri): String = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.take(80) ?: "definition.xml"

    private companion object {
        const val PREFS = "daily_vehicle"
        const val DEFINITIONS = "definitions"
        const val FAULTS = "faults"
        const val LEARNING = "learning"
        val ADAPTER_DETACHED: String get() = tr("アダプターが外されました")
        val ADAPTER_ATTACHED: String get() = tr("接続されています（記録開始時に確認します）")
        const val KEY_MODE = "source_mode"
        const val KEY_DEBUG = "debug_mode"
        const val KEY_FAST_READS = "fast_reads"
        const val KEY_ECU_SALT = "ecu_key_salt"
        val DEVICE_KEYS = setOf(KEY_DEBUG, PrefsSafetyAckStore.KEY)
        val RESUME_MESSAGE: String get() = tr("アダプターが外れました。すぐに再接続すると ECU の読取を再開します")
        val STANDBY_LINE: String get() = tr("ECU 待機中（エンジン始動後に自動で読取）")
        val RUN_LOCKED_DEFINITION: String get() = tr("記録中（開始・停止の処理中を含む）は定義ファイルを変更できません")
        val RUN_LOCKED_ADAPTER: String get() = tr("記録中（開始・停止の処理中を含む）はアダプター確認できません")
    }
}
