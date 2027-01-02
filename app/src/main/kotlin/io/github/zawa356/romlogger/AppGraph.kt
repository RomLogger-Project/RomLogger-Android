package io.github.zawa356.romlogger

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.ExecutorTicker
import io.github.zawa356.romlogger.core.acquisition.LoggerControl
import io.github.zawa356.romlogger.core.acquisition.MeasurementSession
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.MockGnssSource
import io.github.zawa356.romlogger.core.acquisition.MockImuSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.Ticker
import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AcquisitionModePolicy
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.ActiveConfiguration
import io.github.zawa356.romlogger.core.remote.AppliedMeasurementView
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.MeasurementStatusText
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteFlags
import io.github.zawa356.romlogger.core.remote.SuspendAiChangesHandler
import io.github.zawa356.romlogger.core.remote.display.DisplayReceiverHost
import io.github.zawa356.romlogger.core.remote.display.RemoteDisplayPresetReceiver
import io.github.zawa356.romlogger.core.remote.display.RemoteDisplayStatus
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.MeasuredDisplay
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayUnits
import io.github.zawa356.romlogger.core.remote.SwitchRecovery
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.GnssUploadGate
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.LiveScopedAgentApi
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.RequestTimingLog
import io.github.zawa356.romlogger.core.sync.UploadBacklogLog
import io.github.zawa356.romlogger.core.sync.StatusReporter
import io.github.zawa356.romlogger.core.sync.BacklogLane
import io.github.zawa356.romlogger.core.sync.SendOrder
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.UnsupportedEcuSource
import io.github.zawa356.romlogger.data.AndroidSqlDriver
import io.github.zawa356.romlogger.data.VehicleGarage
import io.github.zawa356.romlogger.sensors.AndroidGnssSource
import io.github.zawa356.romlogger.sensors.AndroidImuSource
import io.github.zawa356.romlogger.service.ServiceLoggerControl
import io.github.zawa356.romlogger.sync.BackgroundCycle
import io.github.zawa356.romlogger.sync.OtherVehiclesSync
import io.github.zawa356.romlogger.sync.TelemetryThen
import io.github.zawa356.romlogger.sync.RemoteCommandPolicy
import io.github.zawa356.romlogger.service.RuntimePrefs
import io.github.zawa356.romlogger.usb.UsbAttachHandler
import io.github.zawa356.romlogger.usb.UsbAutoStartController
import io.github.zawa356.romlogger.usb.AlarmStopTimer
import io.github.zawa356.romlogger.variant.VariantPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.concurrent.withLock

private const val SYNC_LOG = "RomLoggerSync"

/**
 * Composition point (owned by the integrator). Wires the S1 task implementations.
 * One SQLiteDatabase is shared by SqliteSpool and CommandJournal; the platform
 * SQLiteDatabase is thread-safe and transactions are thread-bound.
 */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext

    val sqlDriver: AndroidSqlDriver by lazy {
        val file = appContext.getDatabasePath("romlogger.db")
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.enableWriteAheadLogging()
        AndroidSqlDriver(db)
    }

    /** The vehicles this device records; settings, token, adapter and definition belong to the one in use. */
    val vehicles: VehicleGarage by lazy {
        if (BuildConfig.DAILY_VEHICLE) VehicleGarage(appContext, defaultDisplayPresetId = BuiltInDisplayPresets.MONITOR)
        else VehicleGarage(appContext)
    }
    val settings: SettingsRepository get() = vehicles.settings
    val tokenStore: TokenStore get() = vehicles.tokens

    /** Settings/token writes and live-scope snapshots, serialized (see ScopedCredentials). */
    private val credentials by lazy { ScopedCredentials(settings, tokenStore) }

    /** Saves a token bound to the currently configured server origin (null URL -> cleared). */
    fun saveToken(token: String?) { credentials.saveToken(token); requestSync() }

    /** Settings change: a token entered for another server is discarded, never forwarded. */
    fun saveSettings(newSettings: AppSettings) { credentials.saveSettings(newSettings); requestSync() }

    /**
     * S11: the registration or what can be measured has changed; sync soon also when nothing is being
     * recorded. Only schedules background work: never blocks, never fails the caller.
     */
    fun requestSync() {
        runCatching { io.github.zawa356.romlogger.sync.SyncScheduler.requestAfterChange(appContext) }
            .onFailure { android.util.Log.w("RomLogger", "sync not scheduled: ${it.javaClass.simpleName}") }
    }

    /** Live connection target: URL + token bound to it + assignment, one consistent snapshot. */
    fun connectionScope(): ConnectionScope? =
        // S4-B: the field test candidate never talks to a Server (local recording only).
        if (VariantPolicy.SERVER_SYNC_ALLOWED) credentials.current() else null

    fun scopeOf(vehicleId: String): ConnectionScope? = if (VariantPolicy.SERVER_SYNC_ALLOWED) vehicles.scopeOf(vehicleId) else null

    /** Held by a registration (which writes to the vehicle in use) and by every change of the vehicles. */
    private val vehicleChange = java.util.concurrent.locks.ReentrantLock()

    /** Registers the vehicle in use; blocks on the network. */
    fun enroll(url: String, code: String) = vehicleChange.withLock { enrollment.submit(url, code) }

    /** Uses another vehicle from now on. Null = done, else why not. */
    fun selectVehicle(id: String): String? = changeVehicles { vehicles.activate(id) }

    /** Adds a vehicle and uses it; it has no adapter, definition or registration yet. */
    fun addVehicle(name: String): String? = changeVehicles { vehicles.activate(vehicles.add(name)) }

    /** Deletes the settings and the registration of a vehicle that is not in use. Its records stay. */
    fun removeVehicle(id: String): String? = changeVehicles {
        vehicles.remove(id)
        vehicle?.onVehicleRemoved(id)
    }

    private fun changeVehicles(change: () -> Unit): String? {
        if (!vehicleChange.tryLock()) return tr("登録が終わってから操作してください")
        try {
            if (!runSequencer.tryBeginExclusiveMaintenance()) return tr("記録中や処理中は車両を変更できません")
            try {
                val before = vehicles.garage.value.active
                credentials.exclusively(change)
                if (vehicles.garage.value.active != before) {
                    vehicle?.onVehicleChanged()
                    enrollment.reset()
                }
            } finally {
                runSequencer.endMaintenance()
            }
            requestSync()
            return null
        } catch (e: io.github.zawa356.romlogger.core.config.StorageWriteException) {
            return tr("設定を保存できませんでした")
        } finally {
            vehicleChange.unlock()
        }
    }

    /** Pairing enrollment (Issue #27): one exchange, then an atomic switch; refused while recording. */
    val enrollment: io.github.zawa356.romlogger.core.enrollment.EnrollmentController by lazy {
        io.github.zawa356.romlogger.core.enrollment.EnrollmentController(
            if (VariantPolicy.SERVER_SYNC_ALLOWED) io.github.zawa356.romlogger.core.enrollment.OkHttpEnrollmentApi()
            else io.github.zawa356.romlogger.core.enrollment.EnrollmentApi { _, _ ->
                throw java.io.IOException("Server connection is disabled in the field test build")
            },
            { c ->
                credentials.applyEnrollment(c.baseUrl, c.deviceId, c.vehicleId, c.vehicleDisplayName, c.deviceToken)
                requestSync()
            },
            isRecording = {
                session.snapshot.value.loggerState.let {
                    it == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING ||
                        it == io.github.zawa356.romlogger.core.acquisition.LoggerState.STARTING
                }
            },
            clock = SystemClock,
        )
    }
    /**
     * S6: read-only ECU path of the daily product candidate (build type `release` only); null in
     * standard debug/release and fieldTest, where the normal UI shows no vehicle section.
     */
    val vehicle: io.github.zawa356.romlogger.vehicle.VehicleFeature? by lazy {
        io.github.zawa356.romlogger.variant.VariantModules.vehicleFeature(this)
    }

    val loggerControl: LoggerControl by lazy { ServiceLoggerControl(appContext) }
    val usbAttach: UsbAttachHandler by lazy { UsbAttachHandler(appContext) }

    /** Process-lifetime main scope for UI-independent runtime glue (USB auto-start). */
    private val appScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    /** S6: the daily candidate starts with USB auto-start and GNSS upload OFF (explicit opt-in). */
    val runtimePrefs: RuntimePrefs by lazy {
        if (BuildConfig.DAILY_VEHICLE) RuntimePrefs(appContext, defaultUsbAutoStart = false, defaultGnssUpload = false)
        else RuntimePrefs(appContext)
    }

    /** rc.7: false while the vehicle is read over Bluetooth; the USB adapter then neither starts nor ends a run. */
    fun usesUsbAdapter(): Boolean = vehicle?.ui?.value?.mode != io.github.zawa356.romlogger.vehicle.VehicleSourceMode.ELM327_BLUETOOTH

    private fun usbStartsRuns(): Boolean =
        VariantPolicy.USB_AUTO_START_ALLOWED && runtimePrefs.usbAutoStart.value && usesUsbAdapter()

    /**
     * USB attach -> start, detach -> delayed stop (S2-C). Touched by MainActivity and
     * MeasurementService so it is bound whenever the process has UI or a running service.
     */
    val usbAutoStart: UsbAutoStartController by lazy {
        UsbAutoStartController(
            appScope,
            // S4-B: never in the field test candidate (vehicle reads start only by hand).
            enabled = ::usbStartsRuns,
            // The flag is also the remote safety gate's input. Every start clears it.
            userStopped = { loggingStoppedByUser },
            clearUserStop = { loggingStoppedByUser = false },
            start = { loggerControl.requestStart() },
            stop = { loggerControl.requestStop() },
            timer = AlarmStopTimer(appContext, appScope),
            clock = android.os.SystemClock::elapsedRealtime,
            persistedStartedByUsb = runtimePrefs.usbStartedRun,
            persist = { runtimePrefs.usbStartedRun = it },
            sleptMs = ::sleptMs,
        ).also { c ->
            usbAttach.scanAttached() // adopt an already attached + permitted adapter first
            c.bind(usbAttach.state, session.snapshot.map { it.loggerState }.stateIn(appScope, SharingStarted.Eagerly, session.snapshot.value.loggerState))
            // S6: an adapter detach ends the vehicle link at once (GNSS/IMU of a manual run keep recording).
            vehicle?.let { v ->
                appScope.launch {
                    var attached = usbAttach.state.value != io.github.zawa356.romlogger.usb.UsbAttachState.NONE
                    usbAttach.state.collect { st ->
                        val now = st != io.github.zawa356.romlogger.usb.UsbAttachState.NONE
                        if (now) runCatching { v.onUsbAttached() }
                        else if (attached) runCatching { v.onUsbDetached() }
                        attached = now
                    }
                }
            }
        }
    }

    val spool: Spool by lazy {
        SqliteSpool(sqlDriver, SystemClock).also {
            // S3-D(1): a persisted OFF applies from the first append (and withholds leftovers).
            if (!runtimePrefs.gnssUpload.value) it.setGnssUploadEnabled(false)
        }
    }

    /** S3-D(1) device-local GNSS upload switch (default ON); see [setGnssUpload]. */
    val gnssUploadGate: GnssUploadGate by lazy {
        GnssUploadGate(runtimePrefs.gnssUpload.value, { spool }, runtimePrefs::commitGnssUpload)
    }
    private val gnssUploadCommits = Executors.newSingleThreadExecutor()

    /** UI tap: shown and honored by the sender at once; applied in tap order off the main thread. */
    fun setGnssUpload(enabled: Boolean) {
        gnssUploadGate.request(enabled)
        gnssUploadCommits.execute { runCatching { gnssUploadGate.commit(enabled) } }
    }

    /** S8: read-only state of the connection details and last-run screen. */
    val diagnostics: io.github.zawa356.romlogger.diagnostics.DiagnosticsSource by lazy {
        io.github.zawa356.romlogger.diagnostics.DiagnosticsSource(this)
    }

    val session: MeasurementSession by lazy {
        SessionManager(spool, SystemClock, UuidGenerator, { settings.settings.value })
    }

    private val ticker: Ticker by lazy {
        ExecutorTicker(Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mock-sources").apply { isDaemon = true } }, SystemClock)
    }

    val apiFactory: AgentApiFactory by lazy {
        OkHttpAgentApi.factory(OkHttpAgentApi.defaultClient().newBuilder()
            .eventListenerFactory(RequestTimingLog { android.util.Log.i(SYNC_LOG, it) }).build())
    }

    /** For status and remote commands: refuses bodies for another device/vehicle than the live scope. */
    private val api: AgentApi by lazy { LiveScopedAgentApi(::connectionScope, apiFactory) }

    /** Telemetry: pins one scope per cycle and applies results only while it is unchanged. */
    private val engine: SyncEngine by lazy {
        SyncEngine(spool, apiFactory, ::connectionScope, SystemClock, UuidGenerator, gnssGate = gnssUploadGate,
            // S13: a remote result is accepted only with its profile registered.
            requiredProfiles = { remote.profilesAwaitedByResults(it) }, order = SendOrder.NEWEST)
    }

    /** Unsent records from earlier, in a stream of their own beside [sync] (run it through SyncCoordinator.backlog). */
    val backlogSync: SyncRunner by lazy {
        BacklogLane(SyncEngine(spool, apiFactory, ::connectionScope, SystemClock, UuidGenerator, gnssGate = gnssUploadGate,
            order = SendOrder.BACKLOG), engine.status)
    }

    /** Records of the other vehicles, each sent with its own registration only. */
    private val otherVehicles by lazy {
        OtherVehiclesSync({ vehicles.garage.value.let { g -> g.active to g.vehicles.map { it.id } } }, SystemClock) { id ->
            TelemetryThen(SyncEngine(spool, apiFactory, { scopeOf(id) }, SystemClock, UuidGenerator, gnssGate = gnssUploadGate)) {
                vehicle?.sendLearning(id) ?: false
            }
        }
    }

    /**
     * Run-bound fields (run/segment/profile) are reported only when the current run was
     * recorded under the configured assignment; otherwise they are omitted.
     */
    private fun snapshotForCurrentAssignment(): SessionSnapshot {
        val snap = session.snapshot.value
        val runId = snap.runId ?: return snap
        val s = settings.settings.value
        val run = spool.run(runId)
        return if (run != null && run.deviceId == s.deviceId && run.vehicleId == s.vehicleId) snap
        else snap.copy(runId = null, segmentId = null, profileRevisionId = null)
    }

    private val journal: CommandJournal by lazy { CommandJournal(sqlDriver, SystemClock) }
    val remoteFlags: RemoteFlags by lazy { RemoteFlags(journal) }

    private fun sleptMs() = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis()

    private val userStop: io.github.zawa356.romlogger.core.acquisition.UserStop by lazy {
        io.github.zawa356.romlogger.core.acquisition.UserStop(runtimePrefs.loadUserStop(), runtimePrefs::saveUserStop,
            android.os.SystemClock::elapsedRealtime, ::sleptMs) {
            runCatching {
                android.provider.Settings.Global.getInt(appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
            }.getOrNull()
        }
    }

    /** Set by every stop of the user (app, notification); ended by a start of the user, a new drive or a requested start. */
    var loggingStoppedByUser: Boolean
        get() = userStop.active
        set(value) = if (value) userStop.stop() else userStop.clear()

    /** The one place that decides whether the Server may pass on a request to start a recording. */
    private fun recordingStartAllowed(): Boolean =
        VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED && runtimePrefs.remoteChangesAllowed.value

    /** After a recording the service stays to wait for such a request (not with a Server that has none). */
    fun waitsForRecordingRequests(): Boolean = recordingStartAllowed() && recordingReceiver.supported != false &&
        settings.settings.value.let { it.deviceId != null && it.vehicleId != null } && connectionScope() != null

    /** The adapter is attached and may be used. */
    fun usbReady(): Boolean = usbAttach.state.value == io.github.zawa356.romlogger.usb.UsbAttachState.ATTACHED_UNSUPPORTED

    /** Recording start v1: the owner's request, passed on by the Server, starts a recording like the start button. */
    val recordingReceiver: io.github.zawa356.romlogger.core.remote.recording.RecordingStartReceiver by lazy {
        io.github.zawa356.romlogger.core.remote.recording.RecordingStartReceiver(api, sqlDriver, SystemClock,
            android.os.SystemClock::elapsedRealtime, UuidGenerator,
            io.github.zawa356.romlogger.core.remote.recording.RecordingHost(
                scope = { settings.settings.value.let { it.deviceId to it.vehicleId } },
                permitted = ::recordingStartAllowed,
                aiSuspended = { remoteFlags.aiChangesSuspended },
                ready = { io.github.zawa356.romlogger.service.MeasurementService.running },
                view = ::recordingView,
                userStoppedAtMs = { userStop.atElapsedMs },
                start = {
                    val needsAdapter = vehicle?.let { it.ui.value.mode.usesUsb } ?: false
                    if (needsAdapter && !usbReady()) io.github.zawa356.romlogger.core.remote.recording.StartAttempt.NotYet
                    else if (io.github.zawa356.romlogger.service.MeasurementService.startByRequest())
                        io.github.zawa356.romlogger.core.remote.recording.StartAttempt.Requested
                    else io.github.zawa356.romlogger.core.remote.recording.StartAttempt.NotYet
                },
                stop = { runId -> if (session.snapshot.value.runId == runId) loggerControl.requestStop() },
                clearUserStop = { userStop.clear() },
            ))
    }

    private fun recordingView(): io.github.zawa356.romlogger.core.remote.recording.RecordingView {
        val s = session.snapshot.value
        val phase = runSequencer.currentPhase
        val run = s.runId.takeIf { s.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING }
        val revision = s.profileRevisionId
        val busy = phase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STARTING ||
            phase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STOPPING
        return io.github.zawa356.romlogger.core.remote.recording.RecordingView(
            runId = run,
            busy = busy,
            ecuRecorded = !busy && run != null && revision != null &&
                s.sources[io.github.zawa356.romlogger.core.model.ChannelKind.ECU]?.status ==
                io.github.zawa356.romlogger.core.acquisition.SourceStatus.RUNNING && session.ecuValuePersisted(run, revision),
            storageFailed = s.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.ERROR,
        )
    }

    /** Server wire extensions: M3 (Server #147, Wire v1.3) in the Field Test build, LEGACY otherwise. */
    private val contractFeatures =
        if (VariantPolicy.REMOTE_CONTRACT_M3) io.github.zawa356.romlogger.core.remote.RemoteContractFeatures.M3
        else RemoteCommandPolicy.CONTRACT_FEATURES

    /**
     * Set only by the fieldTest build's vehicle session while it runs (S4-B): source bindings for a
     * remote profile switch. Null in standard builds (nothing sets it there).
     */
    @Volatile var externalSourceBindings: ((MeasurementProfile, ProfileRevision) -> List<SourceBinding>)? = null

    /** Fingerprint of the owner's definition XML while a field session runs (recorded in remote revisions). */
    @Volatile var externalDefinitionFingerprint: String? = null

    /**
     * S5-A1: owner-enabled remote measurement test session. Only a build with
     * [RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED] (none of the standard builds) can enable
     * it, from the device UI, for the current run only.
     */
    val remoteTestSession: RemoteTestSession by lazy {
        // S4-B: true only in the integrated Field Test build (VariantPolicy of src/fieldTest).
        RemoteTestSession(RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED || VariantPolicy.REMOTE_TEST_SESSION_ALLOWED, SystemClock::nowMs, {
            session.snapshot.value.let { if (it.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING) it.runId else null }
        })
    }

    /**
     * S5-A1: `apply_measurement_plan` wired to the recording session (same run, new segment).
     * RemoteConfigFlags.PRODUCTION keeps the flag off; only the owner enables it (test session or stored permission).
     * Mock vocabulary (StandardParameterCatalog) until a user definition XML is wired (S4-B).
     */
    val remotePlan: RemotePlanRuntime by lazy {
        RemotePlanRuntime(
            flags = RemoteConfigFlags.PRODUCTION,
            testSession = remoteTestSession,
            journal = journal,
            session = session,
            spool = spool,
            // S6: the vehicle catalog's vocabulary in the daily build (StandardParameterCatalog otherwise).
            translator = MeasurementPlanTranslator(productVocabulary,
                // GNSS/IMU go on as in the device's own profile (a field vehicle session reads the ECU only).
                defaults = { if (externalSourceBindings == null) activeProfile() else null }),
            revisions = revisionFactory,
            definitionFingerprint = { externalDefinitionFingerprint ?: activeDefinitionFingerprint() },
            // A field vehicle session supplies its own (definition-bound) ECU source; else the product
            // sources (daily: vehicle.ecuBindings(remoteSwitch = true); a refusal keeps the old profile).
            bindings = { p, r -> externalSourceBindings?.invoke(p, r) ?: sourcesFor(r, p, remoteSwitch = true) },
            scope = { settings.settings.value.let { it.deviceId to it.vehicleId } },
            measuredSourcesBound = { externalSourceBindings != null || vehicle != null || effectiveAcquisitionMode() != AcquisitionMode.MOCK },
            features = contractFeatures,
            // S6 review P1-4: daily refuses GNSS/IMU-only plans before applying (the ECU link could not
            // come back within the run); every other build keeps the contract feature.
            sensorOnlyPlansAllowed = if (vehicle != null) false else contractFeatures.multiObservedRevisions,
            // S6 review P1-1: daily reports verified only once the new ECU link delivered a value.
            switchReadiness = vehicle?.let { v -> { p: MeasurementProfile -> dailySwitchReadiness(v, p) } },
            // S10: stored owner permission (product builds, default OFF).
            ownerPermission = { VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED && runtimePrefs.remoteChangesAllowed.value },
            recovery = vehicle?.let(::dailySwitchRecovery),
            // The next recordings go on with these items, like the display chosen with them.
            onVerified = { p ->
                if (vehicle != null) runCatching { settings.update { RemoteItems.remember(it, p) } }
                    .onFailure { android.util.Log.w("RomLogger", "remote items not kept: ${it.javaClass.simpleName}") }
            },
        )
    }

    /** S13: back to the previous measurement, once, after a failed daily switch. */
    private fun dailySwitchRecovery(v: io.github.zawa356.romlogger.vehicle.VehicleFeature) = object : SwitchRecovery {
        override fun refusal(failure: String): String? =
            if (switchAborted(session.snapshot.value.runId)) "logging_stopping" else v.restoreRefusal(failure)
        override fun bindings(previous: ActiveConfiguration): List<SourceBinding> =
            vehicleSourcesFor(v, previous.revision, previous.profile, remoteSwitch = true, restore = true)
        override fun awaitRestored(previous: ActiveConfiguration): String? {
            val run = session.snapshot.value.runId
            return v.awaitRestored(io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons.SWITCH_READY_TIMEOUT_MS) { switchAborted(run) }
        }
        override fun evidence() = v.switchEvidence()
    }

    /** A local stop or the end of [run] ends every wait of a remote switch and prevents going back. */
    private fun switchAborted(run: String?): Boolean {
        val snap = session.snapshot.value
        return loggingStoppedByUser || snap.loggerState != io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING ||
            snap.runId != run || runSequencer.currentPhase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STOPPING
    }

    /** P1-1: bounded wait for the new ECU link of a daily switch; a local stop / run end aborts it. */
    private fun dailySwitchReadiness(v: io.github.zawa356.romlogger.vehicle.VehicleFeature, p: MeasurementProfile): String? {
        if (p.ecuParameters.isEmpty()) return null
        val run = session.snapshot.value.runId
        return v.awaitSwitchReady(io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons.SWITCH_READY_TIMEOUT_MS) { switchAborted(run) }
    }

    /**
     * S6 review P1-2/P1-3: process-wide order of run start/stop (MeasurementService) and device
     * maintenance (adapter check, definition import, source mode: DailyVehicleFeature).
     */
    val runSequencer = io.github.zawa356.romlogger.core.acquisition.RunSequencer()

    val remote: RemoteCommandProcessor by lazy {
        RemoteCommandProcessor(
            api, journal, { settings.settings.value }, SystemClock, UuidGenerator,
            handlers = mapOf(
                RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(remoteFlags),
                // Disabled unless the owner allowed it on this device (S5 test session, S10 stored permission).
                RemoteActions.APPLY_MEASUREMENT_PLAN to remotePlan.handler,
            ),
            localGate = DefaultLocalSafetyGate(
                remoteChangesPaused = { false },
                // A run that is being stopped for any reason (S10: also USB loss) takes no change either.
                loggingStoppedByUser = {
                    loggingStoppedByUser ||
                        runSequencer.currentPhase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STOPPING
                },
                aiChangesSuspended = { remoteFlags.aiChangesSuspended },
            ),
            localState = {
                val s = snapshotForCurrentAssignment()
                LocalRemoteState(currentRunId = s.runId, observedProfileRevisionId = s.profileRevisionId,
                    observedProfileRevisionIds = if (s.runId != null) remotePlan.observedRevisionIds() else emptyList())
            },
            // Only new commands: results of earlier ones are delivered also while OFF or stopped (S13).
            enabled = { RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED || remotePlan.remoteTrafficAllowed() },
            // Server #144-#146 extensions stay off until the Server publishes the confirmed contract.
            features = contractFeatures,
            profileRegistered = { scope, id -> spool.isProfileRegistered(id, scope) },
            mayClaim = {
                val s = session.snapshot.value
                s.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING &&
                    s.sources[io.github.zawa356.romlogger.core.model.ChannelKind.ECU]
                        ?.let { it.status == io.github.zawa356.romlogger.core.acquisition.SourceStatus.RUNNING } ?: true
            },
        )
    }

    /**
     * Local user decision after checking the device (Server M3 #144 resolves its side by operator
     * CLI and does not notify the device): stop listing `unknown` remote commands in reconcile.
     * Never re-executes them. Returns how many were closed.
     */
    fun acknowledgeUnknownRemoteCommands(): Int =
        journal.openEntries().filter { it.state == io.github.zawa356.romlogger.core.remote.CommandState.UNKNOWN }
            .count { remote.acknowledgeUnknownByUser(it.commandId) }

    /**
     * S13: the owner ends the Server's `suspend_ai_changes` on the device. The only way to clear it: not
     * the permission switch, a restart, a new run or the Server. Nothing refused meanwhile is applied later.
     */
    fun resumeAiChangesByOwner() = remoteFlags.resumeAiChangesByUser()

    /** Meter chips: configuration in effect, last remote request, missing/stale values (S5-A1). */
    fun measurementChips(nowMs: Long = SystemClock.nowMs()): List<MeasurementChip> {
        val snap = session.snapshot.value
        val rev = snap.profileRevisionId?.let { runCatching { spool.profileRevision(it) }.getOrNull() }
        val summary = runCatching { remotePlan.summary() }.getOrNull()
        return MeasurementStatusText.chips(summary, AppliedMeasurementView.build(snap, rev, nowMs), remoteTestSession.remainingMs(),
            remotePermissionActive = remotePlan.permissionActive(), aiChangesSuspended = remoteFlags.aiChangesSuspended)
    }

    /**
     * S12: display presets from the Server. Same stored owner permission as measurement changes, but a
     * separate path: it only changes AppSettings.activeDisplayPresetId (what the meter shows).
     */
    val displayReceiver: RemoteDisplayPresetReceiver by lazy {
        RemoteDisplayPresetReceiver(api, sqlDriver, SystemClock, UuidGenerator, DisplayReceiverHost(
            scope = { settings.settings.value.let { it.deviceId to it.vehicleId } },
            permitted = { VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED && runtimePrefs.remoteChangesAllowed.value },
            stopReason = { "ai_changes_suspended".takeIf { remoteFlags.aiChangesSuspended } },
            appliedPlan = { remotePlan.handler.currentAppliedPlan() },
            snapshot = { session.snapshot.value },
            selectedPresetId = { settings.settings.value.activeDisplayPresetId },
            selectPreset = { id -> runCatching { settings.update { it.copy(activeDisplayPresetId = id) } }.isSuccess },
            lookup = { productVocabulary.find(it) },
            ownPreset = ::ownDisplayPreset,
            waiting = { io.github.zawa356.romlogger.service.MeasurementService.running },
        )).also { receiver ->
            if (VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED) appScope.launch(Dispatchers.IO) {
                // Only settles requests left open by a process end or an old version.
                session.snapshot.map { it.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING }
                    .distinctUntilChanged()
                    .collectLatest { logging ->
                        while (true) {
                            runCatching { receiver.tick() }
                            delay(if (logging) 1_000 else 30_000)
                        }
                    }
            }
        }
    }

    /**
     * The chosen display preset; while recording, a built-in one gets the measured items in the places of
     * ECU items that are not measured. A layout whose items were named one by one (own items, received
     * preset) is shown as asked for. The choice itself, also as reported to the Server, stays as it is.
     */
    fun meterPreset(): DisplayPreset {
        val chosen = displayReceiver.displayed()
        return asShown(if (BuiltInDisplayPresets.byId(chosen.presetId) == null) chosen else withMeasuredItems(chosen))
    }

    /** With the look and the units of this device. */
    fun asShown(p: DisplayPreset): DisplayPreset {
        val builtIn = BuiltInDisplayPresets.byId(p.presetId) != null
        val pressure = settings.settings.value.pressureUnit
        return p.copy(widgets = p.widgets.map { DisplayUnits.of(if (builtIn) SelectedItems.suited(it) else it, pressure) })
    }

    private fun withMeasuredItems(chosen: DisplayPreset): DisplayPreset {
        val snap = session.snapshot.value
        if (vehicle == null || snap.loggerState != io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING) return chosen
        val measured = snap.profileRevisionId?.let { id -> runCatching { spool.profileRevision(id) }.getOrNull() }?.parameters ?: return chosen
        return MeasuredDisplay.of(chosen, measured.map { it.parameterId }) { id ->
            SelectedItems.widget(id, { measured.firstOrNull { p -> p.parameterId == it } }) { vehicle?.gauge(it) }
        }
    }

    /** Built-in presets plus the received one (the shown one, else the newest of this vehicle), as id -> preset. */
    fun displayPresetChoices(selectedId: String, status: RemoteDisplayStatus): List<Pair<String, DisplayPreset>> {
        val shown = displayReceiver.resolve(selectedId)?.let { selectedId to it }
        val received = shown ?: status.customPreset?.let { p -> status.customPresetId?.let { it to p } }
        // Only the name is used here; the meter gets the widgets from [ownDisplayPreset].
        val own = DisplayPreset(1, SelectedItems.ID, 1, SelectedItems.NAME, emptyList())
            .takeIf { settings.settings.value.selectedDisplayParameters.isNotEmpty() }
        return listOfNotNull(own?.let { it.presetId to it }) + BuiltInDisplayPresets.all.map { it.presetId to it } + listOfNotNull(received)
    }

    /** The user's own items take their name and unit from the loaded definition, which may have to be read first: not on the main thread. */
    private fun ownDisplayPreset(selectedId: String): DisplayPreset? =
        if (selectedId == SelectedItems.ID) SelectedItems.display(settings.settings.value, productVocabulary::find) { vehicle?.gauge(it) } else null

    private val statusReporter by lazy {
        StatusReporter(api, { settings.settings.value }, SystemClock, BuildConfig.VERSION_NAME) { snapshot ->
            // A Server without the recording start contract refuses the key.
            if (recordingReceiver.supported != true) null
            else io.github.zawa356.romlogger.core.sync.LoggerStateReason.of(snapshot, loggingStoppedByUser,
                startsByItself = usbStartsRuns())
        }
    }

    /** S11: what this device can measure -> Server capability snapshot (product builds; nothing elsewhere). */
    private val capabilitySync by lazy {
        io.github.zawa356.romlogger.core.capability.CapabilitySync(sqlDriver, ::connectionScope, apiFactory,
            view = { registrationKey -> vehicle?.capabilityView(registrationKey) },
            loggerVersion = BuildConfig.VERSION_NAME, clock = SystemClock, ids = UuidGenerator)
    }

    private val purges by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "spool-purge").apply { isDaemon = true } }
    }

    /** Single sync responsibility: telemetry + periodic status + remote command poll + capability snapshot. */
    val sync: SyncRunner by lazy {
        BackgroundCycle(engine, SystemClock,
            statusReport = { statusReporter.report(snapshotForCurrentAssignment(), spool.stats()) },
            remoteReconcile = { remote.reconcile() },
            remotePoll = { remote.pollOnce() },
            displayPoll = { displayReceiver.pollOnce() },
            recordingPoll = { recordingReceiver.pollOnce() },
            recordingUrgent = { recordingReceiver.working || recordingReceiver.hasPendingResults() },
            // S5: 2 s claim polling only while recording with remote changes enabled.
            remoteFast = {
                session.snapshot.value.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING &&
                    (RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED || remotePlan.remoteTrafficAllowed())
            },
            // S13: results waiting for the network do not wait for the slow poll.
            remoteResultsPending = { remote.hasPendingResults() },
            purgeAcked = {
                val st = settings.settings.value
                // Minutes with days of records: sending and remote requests must not wait for it.
                purges.execute {
                    runCatching { spool.purgeAcked(st.ackedRetentionDays * 86_400_000L, st.maxAckedBytes) }
                        .onFailure { android.util.Log.w("RomLogger", "purge failed: ${it.javaClass.simpleName}") }
                }
            },
            definitionSync = { vehicle?.syncServerDefinition() ?: false },
            capabilitySync = { capabilitySync.runOnce() },
            otherVehicles = { otherVehicles.runOnce() },
            learningUpload = { vehicle?.sendLearning(vehicles.garage.value.active) ?: false },
            onTelemetry = { batches, result ->
                UploadBacklogLog.line(batches, result, spool.stats(), SystemClock.nowMs())?.let { android.util.Log.i(SYNC_LOG, it) }
            })
    }

    /**
     * Profile / remote-plan ECU vocabulary: the active definition catalog of the daily vehicle
     * path (nothing when none is loaded), StandardParameterCatalog in every other build.
     */
    val productVocabulary: io.github.zawa356.romlogger.core.definitions.ParameterCatalog =
        object : io.github.zawa356.romlogger.core.definitions.ParameterCatalog {
            override fun find(parameterId: String) = vehicle.let { v ->
                if (v == null) StandardParameterCatalog.find(parameterId) else v.catalog()?.find(parameterId)
            }
        }

    private val revisionFactory by lazy { ProfileRevisionFactory(UuidGenerator, SystemClock, productVocabulary) }
    private var lastRevision: ProfileRevision? = null
    private var lastRevisionScope: Pair<String?, String?>? = null

    /** Built-in measurement profile vocabulary (StandardParameters, no external definition file). */
    val definitionFingerprint = "romlogger-standard-parameters-v1"

    /** Definition fingerprint recorded in revisions: the vehicle catalog's in the daily build. */
    fun activeDefinitionFingerprint(): String = vehicle.let { v ->
        if (v == null) definitionFingerprint
        else v.definitionFingerprint() ?: refuseStart(tr("定義XMLが読み込まれていません（設定 > 車両）"))
    }

    /** S6: reports a vehicle start refusal to the vehicle UI and throws it (no fallback to synthetic). */
    fun refuseStart(message: String): Nothing {
        runCatching { vehicle?.onStartRefused(message) }
        throw io.github.zawa356.romlogger.vehicle.VehicleStartRefused(message)
    }

    /**
     * S6: what started the next run (set by MeasurementService right before it binds sources);
     * the daily vehicle path opens the ECU on an automatic start only when the user allowed it.
     */
    @Volatile var runStartTrigger: io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger =
        io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger.MANUAL

    @Synchronized
    fun activeProfileRevision(): ProfileRevision {
        val s = settings.settings.value
        val profile = activeProfile(s)
        // Server registers a revision for one device/vehicle (409 PROFILE_SCOPE otherwise):
        // never reuse a revision across an assignment change.
        val scope = s.deviceId to s.vehicleId
        val reusable = if (scope == lastRevisionScope) lastRevision else null
        val fingerprint = activeDefinitionFingerprint()
        vehicle?.let {
            // Never drop items silently: a preset the loaded definition cannot map is refused.
            val unknown = profile.ecuParameters.filter { id -> productVocabulary.find(id) == null }
            if (unknown.isNotEmpty() && it.ui.value.mode.obd) {
                refuseStart(tr("「{0}」に、この接続では使えない項目が{1}つあります。計測する項目を選び直してください", tr(profile.name), unknown.size))
            }
            if (unknown.isNotEmpty()) {
                refuseStart(tr("計測プロファイル「{0}」の項目が定義にありません: ", tr(profile.name)) +
                    unknown.joinToString { id -> io.github.zawa356.romlogger.core.model.StandardParameters.byId(id)?.name ?: id } +
                    tr("。別のプロファイルを選ぶか定義ファイルを確認してください"))
            }
        }
        val rev = try {
            revisionFactory.createOrReuse(profile, fingerprint, reusable)
        } catch (e: io.github.zawa356.romlogger.core.config.profile.InvalidProfileException) {
            if (vehicle == null) throw e
            refuseStart(tr("計測プロファイル「{0}」は使えません（{1}）", tr(profile.name), e.message))
        }
        lastRevision = rev
        lastRevisionScope = scope
        return rev
    }

    fun ecuTargetHz(): Double = activeProfile(settings.settings.value).ecuTargetHz

    /**
     * Profile of the next run. S6 daily: only the product presets (BuiltInProfiles.PRODUCT), the
     * user's own items ([SelectedItems]) and those of the last remote plan ([RemoteItems]) are offered; a
     * stored ID outside them (e.g. the AppSettings default "standard") starts vehicle_monitor. Other builds: unchanged.
     */
    fun activeProfile(s: AppSettings = settings.settings.value): MeasurementProfile =
        if (vehicle != null) {
            SelectedItems.profile(s)?.takeIf { it.profileId == s.activeMeasurementProfileId }
                ?: RemoteItems.profile(s) { productVocabulary.find(it) != null }
                ?: BuiltInProfiles.PRODUCT.firstOrNull { it.profileId == s.activeMeasurementProfileId }
                ?: BuiltInProfiles.byId(BuiltInProfiles.VEHICLE_MONITOR)!!
        } else {
            BuiltInProfiles.byId(s.activeMeasurementProfileId) ?: BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        }

    /**
     * S3-C C-6: the measured GNSS/IMU mode (ECU UNSUPPORTED) is a Lab/debug aid and is
     * offered in debug builds only; release builds always record MOCK (see AcquisitionModePolicy).
     */
    val deviceSensorModeAllowed: Boolean = BuildConfig.DEBUG

    /** Mode used for the next run (a stored mode the build does not allow falls back to MOCK). */
    fun effectiveAcquisitionMode(s: AppSettings = settings.settings.value): AcquisitionMode =
        // S6 daily: GNSS/IMU are always the phone's measured sensors (the ECU comes from the vehicle path).
        if (vehicle != null) AcquisitionMode.REAL_ECU_UNSUPPORTED
        else AcquisitionModePolicy.effective(s.acquisitionMode, deviceSensorModeAllowed)

    /** Settings switch; applies from the next start (sources are bound once per run). */
    fun setDeviceSensorMode(enabled: Boolean) {
        val mode = if (enabled && deviceSensorModeAllowed) AcquisitionMode.REAL_ECU_UNSUPPORTED else AcquisitionMode.MOCK
        runCatching { settings.update { it.copy(acquisitionMode = mode) } } // failed commit keeps the previous mode
    }

    /**
     * MOCK: synthetic ECU/GNSS/IMU (labelled SYNTHETIC end to end).
     * REAL_ECU_UNSUPPORTED (debug builds only): ECU source reports UNSUPPORTED and opens no
     * adapter (nothing is sent to OpenPort/KKL); Android GNSS/IMU are measured and report
     * PERMISSION_DENIED/UNAVAILABLE instead of values when they cannot measure.
     * One run never mixes synthetic and measured sources of the same channel.
     */
    fun sourcesFor(revision: ProfileRevision, profile: MeasurementProfile? = null, remoteSwitch: Boolean = false): List<SourceBinding> {
        val s = settings.settings.value
        vehicle?.let { v -> return vehicleSourcesFor(v, revision, profile, remoteSwitch) }
        // A remote plan's profile carries its own rates (S5); the built-in profiles use settings.
        val ecuHz = profile?.ecuTargetHz ?: ecuTargetHz()
        val gnssHz = profile?.gnssHz ?: s.gnssHz
        val imuHz = profile?.imuHz ?: s.imuHz
        val ecuIds = revision.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val gnssIds = revision.parameters.filter { it.channel == ChannelKind.GNSS }.map { it.parameterId }
        val imuIds = revision.parameters.filter { it.channel == ChannelKind.IMU }.map { it.parameterId }
        val out = ArrayList<SourceBinding>()
        when (effectiveAcquisitionMode(s)) {
            AcquisitionMode.MOCK -> {
                if (ecuIds.isNotEmpty()) out += SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ecuIds, ecuHz))
                if (gnssIds.isNotEmpty()) out += SourceBinding(MockGnssSource(ticker), AcquisitionRequest(gnssIds, gnssHz))
                if (imuIds.isNotEmpty()) out += SourceBinding(MockImuSource(ticker), AcquisitionRequest(imuIds, imuHz))
            }
            AcquisitionMode.REAL_ECU_UNSUPPORTED -> {
                if (ecuIds.isNotEmpty()) out += SourceBinding(UnsupportedEcuSource(), AcquisitionRequest(ecuIds, ecuHz))
                if (gnssIds.isNotEmpty()) out += SourceBinding(AndroidGnssSource(appContext), AcquisitionRequest(gnssIds, gnssHz))
                if (imuIds.isNotEmpty()) out += SourceBinding(AndroidImuSource(appContext), AcquisitionRequest(imuIds, imuHz))
            }
        }
        return out
    }

    /**
     * S6 daily: ECU from the read-only vehicle path ([io.github.zawa356.romlogger.vehicle.VehicleFeature.ecuBindings],
     * MEASURED over OpenPort or SYNTHETIC from the synthetic SSM ECU), GNSS/IMU from the phone
     * (measured; their failures are reported on their own channel, never as ECU failures).
     * A refusal ([io.github.zawa356.romlogger.vehicle.VehicleStartRefused]) propagates: the start
     * (or remote switch) does not happen; nothing falls back to synthetic data.
     */
    private fun vehicleSourcesFor(
        v: io.github.zawa356.romlogger.vehicle.VehicleFeature,
        revision: ProfileRevision,
        profile: MeasurementProfile?,
        remoteSwitch: Boolean,
        restore: Boolean = false,
    ): List<SourceBinding> {
        val s = settings.settings.value
        val ecuHz = profile?.ecuTargetHz ?: ecuTargetHz()
        val ecuIds = revision.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val gnssIds = revision.parameters.filter { it.channel == ChannelKind.GNSS }.map { it.parameterId }
        val imuIds = revision.parameters.filter { it.channel == ChannelKind.IMU }.map { it.parameterId }
        val out = ArrayList<SourceBinding>()
        if (ecuIds.isNotEmpty()) {
            try {
                out += if (restore) v.restoreBindings(ecuIds, ecuHz) else v.ecuBindings(ecuIds, ecuHz, remoteSwitch)
            } catch (e: io.github.zawa356.romlogger.vehicle.VehicleStartRefused) {
                if (!remoteSwitch) runCatching { v.onStartRefused(e.userMessage) }
                throw e
            }
        }
        if (gnssIds.isNotEmpty()) out += SourceBinding(AndroidGnssSource(appContext), AcquisitionRequest(gnssIds, profile?.gnssHz ?: s.gnssHz))
        if (imuIds.isNotEmpty()) out += SourceBinding(AndroidImuSource(appContext), AcquisitionRequest(imuIds, profile?.imuHz ?: s.imuHz))
        return out
    }
}
