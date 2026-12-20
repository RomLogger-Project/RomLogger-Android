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
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MockApplyMeasurementPlanHandler
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteFlags
import io.github.zawa356.romlogger.core.remote.SuspendAiChangesHandler
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.AgentApiFactory
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.LiveScopedAgentApi
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.StatusReporter
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.UnsupportedEcuSource
import io.github.zawa356.romlogger.data.AndroidSqlDriver
import io.github.zawa356.romlogger.data.KeystoreTokenStore
import io.github.zawa356.romlogger.data.SharedPrefsSettingsRepository
import io.github.zawa356.romlogger.sensors.AndroidGnssSource
import io.github.zawa356.romlogger.sensors.AndroidImuSource
import io.github.zawa356.romlogger.service.ServiceLoggerControl
import io.github.zawa356.romlogger.sync.BackgroundCycle
import io.github.zawa356.romlogger.usb.UsbAttachHandler
import java.util.concurrent.Executors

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

    val settings: SettingsRepository by lazy { SharedPrefsSettingsRepository(appContext) }
    private val keystoreTokens by lazy { KeystoreTokenStore(appContext) }
    val tokenStore: TokenStore get() = keystoreTokens

    /** Saves a token bound to the currently configured server origin (null URL -> cleared). */
    fun saveToken(token: String?) {
        keystoreTokens.setTokenFor(token, ConnectionScopes.originOf(settings.settings.value.serverBaseUrl))
    }

    /** Settings change: a token entered for another server is discarded, never forwarded. */
    fun saveSettings(newSettings: AppSettings) {
        settings.update { newSettings }
        val origin = ConnectionScopes.originOf(newSettings.serverBaseUrl)
        if (keystoreTokens.getTokenOrigin() != null && keystoreTokens.getTokenOrigin() != origin) {
            keystoreTokens.setToken(null)
        }
    }

    /** Live connection target: URL + token bound to it + assignment, read atomically per call. */
    fun connectionScope(): ConnectionScope? = ConnectionScopes.current(settings.settings.value, keystoreTokens)
    val loggerControl: LoggerControl by lazy { ServiceLoggerControl(appContext) }
    val usbAttach: UsbAttachHandler by lazy { UsbAttachHandler(appContext) }

    val spool: Spool by lazy { SqliteSpool(sqlDriver, SystemClock) }

    val session: MeasurementSession by lazy {
        SessionManager(spool, SystemClock, UuidGenerator, { settings.settings.value })
    }

    private val ticker: Ticker by lazy {
        ExecutorTicker(Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mock-sources").apply { isDaemon = true } }, SystemClock)
    }

    private val apiFactory: AgentApiFactory by lazy { OkHttpAgentApi.factory() }

    /** For status and remote commands: refuses bodies for another device/vehicle than the live scope. */
    private val api: AgentApi by lazy { LiveScopedAgentApi(::connectionScope, apiFactory) }

    /** Telemetry: pins one scope per cycle and applies results only while it is unchanged. */
    private val engine: SyncEngine by lazy {
        SyncEngine(spool, apiFactory, ::connectionScope, SystemClock, UuidGenerator)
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

    @Volatile var loggingStoppedByUser: Boolean = false

    val remote: RemoteCommandProcessor by lazy {
        RemoteCommandProcessor(
            api, journal, { settings.settings.value }, SystemClock, UuidGenerator,
            handlers = mapOf(
                RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(remoteFlags),
                // Server b9f97cd never delivers this action and wire v1 has no plan payload:
                // disabled in production wiring (mock/test only).
                RemoteActions.APPLY_MEASUREMENT_PLAN to MockApplyMeasurementPlanHandler(
                    enabled = false, validatePlan = { false }, applyPlan = { false }, isPlanActive = { false }),
            ),
            localGate = DefaultLocalSafetyGate(
                remoteChangesPaused = { false },
                loggingStoppedByUser = { loggingStoppedByUser },
                aiChangesSuspended = { remoteFlags.aiChangesSuspended },
            ),
            localState = {
                val s = snapshotForCurrentAssignment()
                LocalRemoteState(currentRunId = s.runId, observedProfileRevisionId = s.profileRevisionId)
            },
        )
    }

    private val statusReporter by lazy {
        StatusReporter(api, { settings.settings.value }, SystemClock, BuildConfig.VERSION_NAME)
    }

    /** Single sync responsibility: telemetry + periodic status + remote command poll. */
    val sync: SyncRunner by lazy {
        BackgroundCycle(engine, SystemClock,
            statusReport = { statusReporter.report(snapshotForCurrentAssignment(), spool.stats()) },
            remoteReconcile = { remote.reconcile() },
            remotePoll = { remote.pollOnce() },
            purgeAcked = {
                val st = settings.settings.value
                spool.purgeAcked(st.ackedRetentionDays * 86_400_000L, st.maxAckedBytes)
            })
    }

    private val revisionFactory by lazy { ProfileRevisionFactory(UuidGenerator, SystemClock) }
    private var lastRevision: ProfileRevision? = null
    private var lastRevisionScope: Pair<String?, String?>? = null

    /** Built-in measurement profile vocabulary (StandardParameters, no external definition file). */
    val definitionFingerprint = "romlogger-standard-parameters-v1"

    @Synchronized
    fun activeProfileRevision(): ProfileRevision {
        val s = settings.settings.value
        val profile = BuiltInProfiles.byId(s.activeMeasurementProfileId) ?: BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        // Server registers a revision for one device/vehicle (409 PROFILE_SCOPE otherwise):
        // never reuse a revision across an assignment change.
        val scope = s.deviceId to s.vehicleId
        val reusable = if (scope == lastRevisionScope) lastRevision else null
        val rev = revisionFactory.createOrReuse(profile, definitionFingerprint, reusable)
        lastRevision = rev
        lastRevisionScope = scope
        return rev
    }

    fun ecuTargetHz(): Double =
        (BuiltInProfiles.byId(settings.settings.value.activeMeasurementProfileId) ?: BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!).ecuTargetHz

    /**
     * MOCK: synthetic ECU/GNSS/IMU (labelled SYNTHETIC end to end).
     * REAL_ECU_UNSUPPORTED: ECU source reports UNSUPPORTED (no accepted USB transport yet);
     * Android GNSS/IMU are measured.
     */
    fun sourcesFor(revision: ProfileRevision): List<SourceBinding> {
        val s = settings.settings.value
        val ecuIds = revision.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val gnssIds = revision.parameters.filter { it.channel == ChannelKind.GNSS }.map { it.parameterId }
        val imuIds = revision.parameters.filter { it.channel == ChannelKind.IMU }.map { it.parameterId }
        val out = ArrayList<SourceBinding>()
        when (s.acquisitionMode) {
            AcquisitionMode.MOCK -> {
                if (ecuIds.isNotEmpty()) out += SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ecuIds, ecuTargetHz()))
                if (gnssIds.isNotEmpty()) out += SourceBinding(MockGnssSource(ticker), AcquisitionRequest(gnssIds, s.gnssHz))
                if (imuIds.isNotEmpty()) out += SourceBinding(MockImuSource(ticker), AcquisitionRequest(imuIds, s.imuHz))
            }
            AcquisitionMode.REAL_ECU_UNSUPPORTED -> {
                if (ecuIds.isNotEmpty()) out += SourceBinding(UnsupportedEcuSource(), AcquisitionRequest(ecuIds, ecuTargetHz()))
                if (gnssIds.isNotEmpty()) out += SourceBinding(AndroidGnssSource(appContext), AcquisitionRequest(gnssIds, s.gnssHz))
                if (imuIds.isNotEmpty()) out += SourceBinding(AndroidImuSource(appContext), AcquisitionRequest(imuIds, s.imuHz))
            }
        }
        return out
    }

}
