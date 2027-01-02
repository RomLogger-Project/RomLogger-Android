package io.github.zawa356.romlogger

import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.activity.result.contract.ActivityResultContracts
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.service.PermissionSnapshot
import io.github.zawa356.romlogger.service.NoteLevel
import io.github.zawa356.romlogger.service.RuntimeNote
import io.github.zawa356.romlogger.service.RuntimePermissionPolicy
import io.github.zawa356.romlogger.ui.RuntimeCallbacks
import io.github.zawa356.romlogger.ui.RuntimeUi
import io.github.zawa356.romlogger.usb.usbStatusText
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AcquisitionModePolicy
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.ui.MeterStateHolder
import io.github.zawa356.romlogger.ui.RomLoggerCallbacks
import io.github.zawa356.romlogger.ui.RomLoggerRoot
import io.github.zawa356.romlogger.core.spool.SpoolStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class MainActivity : ComponentActivity() {
    private val graph get() = (application as RomLoggerApplication).graph

    /** Re-read on every resume: the user may change permissions in system settings. */
    private val permissions = MutableStateFlow<PermissionSnapshot?>(null)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
    }

    /** rc.7: only from the button in the settings, never at a start or while driving. */
    private val bluetoothPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.any { !it }) android.widget.Toast.makeText(this, tr("許可されていません。端末のアプリ設定からも許可できます"), android.widget.Toast.LENGTH_LONG).show()
        graph.vehicle?.refreshAdapters()
    }

    private fun missingBluetoothPermissions(): List<String> =
        io.github.zawa356.romlogger.bluetooth.BtPolicy.permissions(android.os.Build.VERSION.SDK_INT, scan = true).filter {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun requestBluetoothPermission() {
        val missing = missingBluetoothPermissions()
        if (missing.isNotEmpty()) bluetoothPermissionLauncher.launch(missing.toTypedArray()) else graph.vehicle?.refreshAdapters()
    }

    /** S6: the owner picks a logger definition XML (SAF); only the vehicle feature reads it. */
    private val definitionPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val vehicle = graph.vehicle
        if (uri != null && vehicle != null) vehicleAction("importDefinition") { vehicle.importDefinition(uri) }
    }

    /** Reading the owner is choosing a CSV file for. */
    private var learningCsvId: String? = null
    private val learningCsvPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val vehicle = graph.vehicle
        val id = learningCsvId
        if (uri != null && vehicle != null && id != null) vehicleAction("saveLearningCsv") { vehicle.saveLearningCsv(id, uri) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LEARNING_CSV, learningCsvId)
    }

    /** Vehicle feature actions run off the main thread (file/USB I/O); a failure never crashes the UI. */
    private fun vehicleAction(name: String, block: () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching(block).onFailure { android.util.Log.w("RomLogger", "vehicle $name failed: ${it.javaClass.simpleName}") }
        }
    }

    /** Launched anew and not shown yet. */
    private var opened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        learningCsvId = savedInstanceState?.getString(KEY_LEARNING_CSV)
        requestedOrientation = DeviceForm.orientation(DeviceForm.isPhone(this))
        graph.usbAutoStart // bind attach -> auto start before the first attach intent is handled
        val attachedGranted = graph.usbAttach.handleIntent(intent)
        // Cold start by the attach of an already permitted adapter: the scan made "granted" the
        // baseline, so start explicitly (once). A recreated activity (savedInstanceState) gets
        // the same launch intent again and must not repeat it; a launcher start never gets here.
        opened = savedInstanceState == null
        if (attachedGranted && savedInstanceState == null) graph.usbAutoStart.onAttachIntent(graph.usbAttach.state.value)
        refreshPermissions()
        startElapsedTick()
        if (savedInstanceState == null) maybeAutoPromptPermissions(launchedByUsbAttach = isUsbAttach(intent))

        val settingsFlow = graph.settings.settings
        // The user's own items need the loaded definition: the meter stays empty until it has been read.
        val firstPreset = if (settingsFlow.value.activeDisplayPresetId != SelectedItems.ID) graph.asShown(graph.displayReceiver.displayed())
            else io.github.zawa356.romlogger.core.config.display.DisplayPreset(1, SelectedItems.ID, 1, SelectedItems.NAME, emptyList())
        val definitionShown = (graph.vehicle?.ui ?: MutableStateFlow<io.github.zawa356.romlogger.vehicle.VehicleUi?>(null))
            .map { it?.let { v -> Triple(v.definition?.fingerprintShort, v.mode.obd, v.obd.makerSetId) } }.distinctUntilChanged()
        val measuredShown = graph.session.snapshot.map { it.loggerState to it.profileRevisionId }.distinctUntilChanged()
        val presetFlow = combine(settingsFlow, definitionShown, measuredShown) { _, _, _ -> graph.meterPreset() }
            // S12: a received preset (remote.<id>) comes from the local store; unknown IDs show Standard.
            .flowOn(Dispatchers.Default)
            .stateIn(lifecycleScope, SharingStarted.Eagerly, firstPreset)
        val presetChoices = combine(settingsFlow, graph.displayReceiver.status) { s, st -> graph.displayPresetChoices(s.activeDisplayPresetId, st) }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, BuiltInDisplayPresets.all.map { it.presetId to it })
        val usbFlow: StateFlow<String?> = combine(graph.usbAttach.state, graph.usbAutoStart.status, elapsedTick) { a, auto, now ->
            usbStatusText(a, auto, now)
        }.stateIn(lifecycleScope, SharingStarted.Eagerly, null)
        // Location notes depend on whether GNSS is synthetic (MOCK ignores the permission).
        fun notesFor(p: PermissionSnapshot?, s: AppSettings): List<RuntimeNote> =
            p?.let { RuntimePermissionPolicy.notes(it, AcquisitionModePolicy.syntheticGnss(graph.effectiveAcquisitionMode(s))) }
                ?: emptyList()
        val cautions: StateFlow<List<String>> = combine(permissions, settingsFlow) { p, s -> notesFor(p, s).filter { it.level == NoteLevel.CAUTION }.map(RuntimeNote::text) }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, emptyList())
        val infoNotes: StateFlow<List<String>> = combine(permissions, settingsFlow) { p, s -> notesFor(p, s).filter { it.level != NoteLevel.CAUTION }.map(RuntimeNote::text) }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, emptyList())
        val gnssGate = graph.gnssUploadGate
        // S13: changed by the sync cycle (Server instruction) or the button below.
        val aiSuspended = io.github.zawa356.romlogger.ui.pollingStateFlow(lifecycleScope, 1_000) { graph.remoteFlags.aiChangesSuspended }
        val runtimeUi: StateFlow<RuntimeUi> = combine(
            permissions, graph.runtimePrefs.usbAutoStart, usbFlow,
            combine(gnssGate.enabled, gnssGate.committing, gnssGate.failed) { on, pending, failed -> Triple(on, pending, failed) },
            combine(settingsFlow, graph.runtimePrefs.remoteChangesAllowed, graph.displayReceiver.status, aiSuspended) { s, remote, display, suspended ->
                Triple(s, remote, display to (suspended == true))
            },
        ) { p, auto, usb, gnss, (s, remotePermission, remoteState) ->
            val (display, suspended) = remoteState
            RuntimeUi(
                permissionNotes = notesFor(p, s),
                canRequestPermissions = p != null && RuntimePermissionPolicy.permissionsToRequest(p).isNotEmpty(),
                usbAutoStart = auto,
                usbStatus = usb,
                gnssUpload = gnss.first,
                gnssUploadPending = gnss.second,
                gnssUploadFailed = gnss.third,
                // S6 daily: GNSS/IMU are always measured with the vehicle path; the Lab switch does not apply.
                deviceSensorModeAvailable = graph.deviceSensorModeAllowed && graph.vehicle == null,
                deviceSensorMode = graph.effectiveAcquisitionMode(s) == AcquisitionMode.REAL_ECU_UNSUPPORTED,
                remoteTestAvailable = io.github.zawa356.romlogger.sync.RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED ||
                    io.github.zawa356.romlogger.variant.VariantPolicy.REMOTE_TEST_SESSION_ALLOWED,
                remotePermissionAvailable = io.github.zawa356.romlogger.variant.VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED,
                remotePermission = remotePermission,
                remoteDisplay = display,
                aiChangesSuspended = suspended,
            )
        }.stateIn(lifecycleScope, SharingStarted.Eagerly, RuntimeUi())
        val holder = MeterStateHolder(
            lifecycleScope,
            graph.session.snapshot,
            presetFlow,
            spoolStats = spoolStatsFlow(),
            syncStatus = graph.sync.status,
            usbAttach = usbFlow,
            notes = infoNotes,
            cautions = cautions,
            measurement = pollingStateFlowMeasurement(),
            // S6 review P2: daily shows the revision actually in use while recording (remote plan or
            // the resolved preset) and the next run's resolved preset otherwise; other builds unchanged.
            profileName = if (graph.vehicle == null) settingsFlow.map { profileName(it.activeMeasurementProfileId) }
                .stateIn(lifecycleScope, SharingStarted.Eagerly, profileName(settingsFlow.value.activeMeasurementProfileId))
            else io.github.zawa356.romlogger.ui.pollingStateFlow(lifecycleScope, 1_000) { dailyProfileName() },
            runStartedAtMs = io.github.zawa356.romlogger.ui.pollingStateFlow(lifecycleScope, 1_000) {
                graph.session.snapshot.value.runId?.let { graph.spool.run(it)?.startedAtMs }
            },
            // S6: null in builds without the vehicle feature (standard/fieldTest): no vehicle UI at all.
            vehicle = graph.vehicle?.ui ?: MutableStateFlow<io.github.zawa356.romlogger.vehicle.VehicleUi?>(null),
        )
        // Only "configured or not" reaches the UI, never the token itself.
        val tokenConfigured = MutableStateFlow(graph.tokenStore.getToken() != null)
        // Issue #27: enrollment state for settings (never the code or token).
        val enrollmentUi: StateFlow<io.github.zawa356.romlogger.ui.EnrollmentUi> =
            combine(graph.enrollment.state, settingsFlow, tokenConfigured) { st, s, _ ->
                io.github.zawa356.romlogger.ui.EnrollmentUi(st, s.vehicleDisplayName, graph.connectionScope() != null)
            }.stateIn(lifecycleScope, SharingStarted.Eagerly, io.github.zawa356.romlogger.ui.EnrollmentUi())

        val garageMessage = MutableStateFlow<String?>(null)
        // Unsent records per vehicle are counted only while a screen is shown.
        val pendingByVehicle = flow { while (true) { emit(runCatching { graph.spool.pendingByAssignment() }.getOrNull()); delay(5_000) } }
        val garageUi: StateFlow<io.github.zawa356.romlogger.ui.GarageUi> = combine(graph.vehicles.garage, settingsFlow, pendingByVehicle, garageMessage) { g, _, pending, message ->
            io.github.zawa356.romlogger.ui.GarageUi(g.vehicles.map { v ->
                val s = graph.vehicles.settingsOf(v.id)
                io.github.zawa356.romlogger.ui.GarageVehicleUi(v.id, s.vehicleDisplayName ?: v.name ?: tr("車両{0}", v.id),
                    registered = graph.vehicles.scopeOf(v.id) != null,
                    pendingRecords = pending?.let { p -> s.deviceId?.let { d -> s.vehicleId?.let { p[d to it] } } ?: 0L })
            }, g.active, message)
        }.flowOn(Dispatchers.IO).stateIn(lifecycleScope, SharingStarted.WhileSubscribed(5_000), io.github.zawa356.romlogger.ui.GarageUi())
        fun changeGarage(change: () -> String?) {
            lifecycleScope.launch(Dispatchers.IO) {
                garageMessage.value = change()
                tokenConfigured.value = graph.tokenStore.getToken() != null
            }
        }

        // S8: read once a second, only while the details screen is shown; nothing is kept from an earlier view.
        val diagnosticsFlow: StateFlow<io.github.zawa356.romlogger.ui.DiagnosticsUi?> = flow {
            while (true) {
                emit(runCatching { graph.diagnostics.read() }.getOrNull())
                delay(1_000)
            }
        }.flowOn(Dispatchers.IO).stateIn(lifecycleScope, SharingStarted.WhileSubscribed(0, 0), null)

        setContent {
            RomLoggerRoot(
                holder.uiState,
                settingsFlow,
                tokenConfigured,
                // S6 daily: only the product presets are recordable with the vehicle path.
                (if (graph.vehicle != null) listOf(SelectedItems.ID) + BuiltInProfiles.PRODUCT_IDS else BuiltInProfiles.IDS).toList(),
                RomLoggerCallbacks(
                    // A failed commit (StorageWriteException) keeps the previous values live; never crash the UI.
                    onSaveSettings = { s ->
                        runCatching { graph.saveSettings(s) }.onFailure { android.util.Log.w("RomLogger", "settings save failed: ${it.javaClass.simpleName}") }
                        tokenConfigured.value = graph.tokenStore.getToken() != null
                    },
                    // The token is bound to the server URL saved at this moment.
                    onSaveToken = { t ->
                        runCatching { graph.saveToken(t.ifBlank { null }) }.onFailure { android.util.Log.w("RomLogger", "token save failed: ${it.javaClass.simpleName}") }
                        tokenConfigured.value = graph.tokenStore.getToken() != null
                    },
                    onStart = {
                        graph.loggingStoppedByUser = false
                        graph.usbAutoStart.onManualStart()
                        graph.loggerControl.requestStart()
                    },
                    onStop = { graph.loggingStoppedByUser = true; graph.loggerControl.requestStop() },
                    onEnroll = { url, code ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            graph.enroll(url, code)
                            tokenConfigured.value = graph.tokenStore.getToken() != null
                        }
                    },
                    onShareDiagnostics = ::shareDiagnostics,
                    onClearPeaks = { graph.session.clearPeaks() },
                ),
                runtime = runtimeUi,
                runtimeCallbacks = RuntimeCallbacks(
                    onRequestPermissions = { requestPermissions() },
                    onOpenAppSettings = { startActivity(PermissionSnapshot.appSettingsIntent(this)) },
                    onSetUsbAutoStart = { graph.runtimePrefs.setUsbAutoStart(it) },
                    onSetGnssUpload = { graph.setGnssUpload(it) },
                    onSetDeviceSensorMode = { graph.setDeviceSensorMode(it) },
                    onSetRemotePermission = { on ->
                        val stored = graph.runtimePrefs.setRemoteChangesAllowed(on)
                        if (on) waitForRecordingRequests()
                        if (!stored) {
                            val msg = if (on) tr("遠隔変更の許可を保存できなかったため、OFFのままです")
                                else tr("OFFを保存できませんでした。今は止まっていますが、アプリの再起動後にONへ戻ることがあります")
                            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    },
                    onRemoteTestSession = { on ->
                        val msg = if (!on) { graph.remoteTestSession.end(); tr("遠隔計測変更の試験を終了しました") }
                        else when (val r = graph.remoteTestSession.enableByOwner()) {
                            is io.github.zawa356.romlogger.core.remote.RemoteTestSession.EnableResult.Enabled -> tr("遠隔計測変更の試験を開始しました（この記録のみ）")
                            is io.github.zawa356.romlogger.core.remote.RemoteTestSession.EnableResult.Refused ->
                                if (r.reason == "not_logging") tr("記録中のみ開始できます") else tr("このビルドでは利用できません")
                        }
                        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
                    },
                    onResumeAiChanges = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val ok = runCatching { graph.resumeAiChangesByOwner() }.isSuccess
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(this@MainActivity, if (ok) tr("遠隔変更の停止を解除しました") else tr("解除を保存できませんでした。停止したままです"),
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onAcknowledgeUnknown = {
                        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val n = runCatching { graph.acknowledgeUnknownRemoteCommands() }.getOrDefault(0)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                android.widget.Toast.makeText(this@MainActivity, tr("結果不明の遠隔指示 {0}件を確認済みにしました", n), android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                ),
                enrollment = enrollmentUi,
                vehicleCallbacks = graph.vehicle?.let { v ->
                    io.github.zawa356.romlogger.ui.VehicleCallbacks(
                        onPickDefinition = {
                            runCatching { definitionPicker.launch(arrayOf("text/xml", "application/xml", "*/*")) }
                                .onFailure { android.widget.Toast.makeText(this, tr("ファイル選択を開けませんでした"), android.widget.Toast.LENGTH_SHORT).show() }
                        },
                        onFetchServerDefinition = { vehicleAction("fetchServerDefinition") { v.fetchServerDefinition() } },
                        onLoadSyntheticDefinition = { vehicleAction("loadSyntheticDefinition") { v.loadSyntheticDefinition() } },
                        onCheckAdapter = { vehicleAction("checkAdapter") { v.checkAdapter() } },
                        onAcknowledgeSafety = { vehicleAction("setSafetyAcknowledged") { v.setSafetyAcknowledged(true) } },
                        onSetSourceMode = { m -> vehicleAction("setSourceMode") { v.setSourceMode(m) } },
                        onRequestBluetoothPermission = ::requestBluetoothPermission,
                        definitionSources = v::definitionSources,
                        onScanBluetooth = {
                            if (missingBluetoothPermissions().isNotEmpty()) requestBluetoothPermission()
                            else vehicleAction("scanBluetooth") { v.scanBluetooth() }
                        },
                        onSelectBluetoothDevice = { key -> vehicleAction("selectBluetoothDevice") { v.selectBluetoothDevice(key) } },
                        onSetBluetoothLink = { l -> vehicleAction("setBluetoothLink") { v.setBluetoothLink(l) } },
                        onSetMakerSet = { id -> vehicleAction("setMakerSet") { v.setMakerSet(id) } },
                        onReadFaults = { vehicleAction("readFaults") { v.readFaults() } },
                        onReadLearning = { vehicleAction("readLearning") { v.readLearning() } },
                        onSaveLearningCsv = { id, name ->
                            learningCsvId = id
                            runCatching { learningCsvPicker.launch(name) }
                                .onFailure { android.widget.Toast.makeText(this, tr("保存先の選択を開けませんでした"), android.widget.Toast.LENGTH_SHORT).show() }
                        },
                        onClearFaults = { codes -> vehicleAction("clearFaults") { v.clearFaults(codes) } },
                        onSetRiskyAllowed = { on -> vehicleAction("setRiskyAllowed") { v.setRiskyAllowed(on) } },
                        onSetFastReads = { on -> vehicleAction("setFastReads") { v.setFastReads(on) } },
                        expectedHzOf = { ids -> runCatching { v.expectedHz(ids) }.getOrNull() },
                        widgetOf = { id -> runCatching { SelectedItems.widget(id, graph.productVocabulary::find) { v.gauge(it) } }.getOrNull() },
                        onSetDebugMode = { on -> vehicleAction("setDebugMode") { v.setDebugMode(on) } },
                    )
                } ?: io.github.zawa356.romlogger.ui.VehicleCallbacks(),
                profileLabel = ::profileName,
                diagnostics = diagnosticsFlow,
                displayPresetChoices = presetChoices,
                garage = garageUi,
                garageCallbacks = io.github.zawa356.romlogger.ui.GarageCallbacks(
                    onSelect = { id -> changeGarage { graph.selectVehicle(id) } },
                    onAdd = { name -> changeGarage { graph.addVehicle(name) } },
                    onRemove = { id -> changeGarage { graph.removeVehicle(id) } },
                ),
            )
        }
    }

    /** S8: plain text only (no file, no URI grant); the user picks the target in the Android share sheet. */
    private fun shareDiagnostics(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        runCatching { startActivity(Intent.createChooser(send, tr("診断テキストを共有"))) }
            .onFailure { android.widget.Toast.makeText(this, tr("共有先を開けませんでした"), android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun profileName(id: String): String =
        when {
            id == SelectedItems.ID -> tr(SelectedItems.NAME)
            RemoteItems.isRemote(id) -> tr("遠隔計画")
            else -> BuiltInProfiles.byId(id)?.name ?: id
        }

    /** Daily meter: "<in use>（記録中）" from the session's revision, else "次回 <resolved preset>". Off the main thread. */
    private fun dailyProfileName(): String {
        val snap = graph.session.snapshot.value
        val revId = snap.profileRevisionId
        if (snap.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING && revId != null) {
            val rev = graph.spool.profileRevision(revId)
            val name = rev?.profileId?.let(::profileName) ?: tr("不明")
            return tr("{0}（記録中）", name)
        }
        return tr("次回 {0}", tr(profileName(graph.activeProfile().profileId)))
    }

    /** S5: measurement chips (journal/spool reads) once per second, off the main thread. */
    private fun pollingStateFlowMeasurement(): StateFlow<List<io.github.zawa356.romlogger.core.remote.MeasurementChip>?> =
        io.github.zawa356.romlogger.ui.pollingStateFlow(lifecycleScope, 1_000) { graph.measurementChips() }

    /** Polls spool counters off the main thread; a failed read shows as unknown (null). */
    private fun spoolStatsFlow(): StateFlow<SpoolStats?> = flow {
        while (true) {
            emit(runCatching { graph.spool.stats() }.getOrNull())
            delay(2000)
        }
    }.flowOn(Dispatchers.IO).stateIn(lifecycleScope, SharingStarted.WhileSubscribed(5000), null)

    /** A foldable changes between phone and tablet size without a new activity. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        requestedOrientation = DeviceForm.orientation(DeviceForm.isPhone(this))
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        graph.vehicle?.refreshAdapters()
    }

    private fun refreshPermissions() {
        permissions.value = PermissionSnapshot.read(this)
    }

    /** First user launch only; never from a USB-attach launch (may be while driving). */
    private fun maybeAutoPromptPermissions(launchedByUsbAttach: Boolean) {
        val p = permissions.value ?: return
        val prefs = graph.runtimePrefs
        if (!RuntimePermissionPolicy.shouldAutoPrompt(p, launchedByUsbAttach, prefs.permissionsAsked)) return
        prefs.permissionsAsked = true
        requestPermissions()
    }

    private fun requestPermissions() {
        val p = permissions.value ?: PermissionSnapshot.read(this)
        val wanted = RuntimePermissionPolicy.permissionsToRequest(p)
        if (wanted.isNotEmpty()) permissionLauncher.launch(wanted.toTypedArray())
    }

    private fun isUsbAttach(i: Intent?) = i?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED

    /** elapsedRealtime once per second while visible (countdown texts); idle when stopped. */
    private val elapsedTick = MutableStateFlow(SystemClock.elapsedRealtime())

    private fun startElapsedTick() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    elapsedTick.value = SystemClock.elapsedRealtime()
                    delay(1000)
                }
            }
        }
    }

    /** Nothing recorded and requests to start allowed: the service waits for them (it ignores this during a run). */
    private fun waitForRecordingRequests() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (io.github.zawa356.romlogger.service.MeasurementService.running || graph.runSequencer.runActive ||
                !graph.waitsForRecordingRequests()) return@launch
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(this@MainActivity,
                    io.github.zawa356.romlogger.service.MeasurementService.waitIntent(this@MainActivity))
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // After onCreate has handled an attach intent; a run it started is not started twice.
        graph.usbAutoStart.onAppShown(graph.usbAttach.state.value, opened)
        opened = false
        if (graph.runSequencer.runActive) runCatching { startService(io.github.zawa356.romlogger.service.MeasurementService.shownIntent(this)) }
        waitForRecordingRequests()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (graph.usbAttach.handleIntent(intent)) graph.usbAutoStart.onAttachIntent(graph.usbAttach.state.value)
    }

    private companion object { const val KEY_LEARNING_CSV = "learning_csv" }
}
