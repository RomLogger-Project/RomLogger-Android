package io.github.zawa356.romlogger.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.MainActivity
import io.github.zawa356.romlogger.RomLoggerApplication
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.vehicle.VehicleStartRefused
import io.github.zawa356.romlogger.sync.SyncCoordinator
import io.github.zawa356.romlogger.core.sync.SyncPacing
import io.github.zawa356.romlogger.sync.SyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground measurement service.
 *
 * - ACTION_START: promote to foreground, start a NEW run via the session.
 * - ACTION_STOP: session.stop() (flush + logging_stop), then leave foreground and stopSelf.
 * - null intent (START_STICKY restart after process death): the in-memory session of the
 *   new process starts a NEW run; the previous run is never resumed.
 * - While running, a low-latency sync loop calls graph.sync.runOnce() every
 *   [SyncPacing.INTERVAL_MS] (without the pause while a backlog is being sent) through [SyncCoordinator.shared] (single-flight with WorkManager).
 */
class MeasurementService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var syncJob: Job? = null
    /** S10: a start that arrived while the previous run was still stopping (main thread only). */
    private var startAfterStop = false

    private val graph get() = (application as RomLoggerApplication).graph

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Keep the USB detach watch alive while measuring without UI (sticky restart,
        // activity closed): a detach of the adapter can then still end an attach-started run.
        try { graph.usbAutoStart } catch (e: RuntimeException) {
            Log.w(TAG, "usb auto-start not bound: ${e.javaClass.simpleName}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always promote first: we may have been started via startForegroundService (also for
        // STOP when the app was in the background) and must call startForeground within 5 s.
        if (!promoteToForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP, ACTION_USER_STOP -> {
                // S10: same meaning as the stop button in the app (no restart by a USB glitch, no remote change).
                if (isUserStop(intent?.action)) graph.loggingStoppedByUser = true
                startAfterStop = false
                stopMeasurement()
            }
            else -> startMeasurement(restarted = intent == null)
        }
        return START_STICKY
    }

    /**
     * S6 review P1-2: start and stop are serialized by [io.github.zawa356.romlogger.core.acquisition.RunSequencer]
     * (one worker, one generation per run). A stop during the start cancels it before it binds or
     * opens anything; the queued stop then ends what the start began (session + vehicle link).
     */
    private fun startMeasurement(restarted: Boolean) {
        if (restarted) Log.i(TAG, "sticky restart: starting a new run")
        val seq = graph.runSequencer
        val callbacks = object : io.github.zawa356.romlogger.core.acquisition.RunSequencer.Callbacks {
            override fun start(attempt: io.github.zawa356.romlogger.core.acquisition.RunSequencer.Attempt) {
                val g = graph
                // S6: the daily vehicle path opens the ECU on an automatic start only when allowed.
                g.runStartTrigger = when {
                    restarted -> RunStartTrigger.PROCESS_RESTART
                    g.runtimePrefs.usbStartedRun -> RunStartTrigger.USB_ATTACH
                    else -> RunStartTrigger.MANUAL
                }
                val rev = g.activeProfileRevision()   // definition load / validation (may be slow)
                attempt.ensureActive()
                val sources = g.sourcesFor(rev)       // daily: creates the run's vehicle authorization
                attempt.ensureActive()                // stop meanwhile: nothing started, authorization revoked below
                g.session.start(rev, sources)
                startSyncLoop()
                endRunOnWriteFailure(attempt.generation)
            }

            override fun cancelled(attempt: io.github.zawa356.romlogger.core.acquisition.RunSequencer.Attempt) {
                Log.i(TAG, "start cancelled by a stop")
                runCatching { graph.vehicle?.onRunEnded(attempt.generation) }
            }

            override fun failed(attempt: io.github.zawa356.romlogger.core.acquisition.RunSequencer.Attempt, error: Throwable) {
                when (error) {
                    // Never a silent fallback to synthetic data: the run does not start, the user sees why.
                    is VehicleStartRefused -> { Log.w(TAG, "vehicle start refused"); notifyStartRefused(error.userMessage) }
                    is NotImplementedError -> Log.e(TAG, "session not wired (pre-integration build)")
                    else -> {
                        Log.e(TAG, "session start failed: ${error.javaClass.simpleName}")
                        val m = "記録を開始できませんでした。設定を確認してから開始し直してください"
                        notifyStartRefused(m)
                        runCatching { graph.vehicle?.onStartRefused(m) }
                    }
                }
                runCatching { graph.vehicle?.onRunEnded(attempt.generation) }
                leaveForegroundLater(attempt.generation)
            }
        }
        when (seq.requestStart(callbacks) { attempt ->
            val m = "アダプター確認または定義ファイルの読込中のため開始できませんでした。終わってから開始し直してください"
            notifyStartRefused(m)
            runCatching { graph.vehicle?.onStartRefused(m) }
            runCatching { graph.vehicle?.onRunEnded(attempt.generation) }
            leaveForegroundLater(attempt.generation)
        }) {
            is io.github.zawa356.romlogger.core.acquisition.RunSequencer.StartDecision.Accepted -> startAfterStop = false
            // Already starting/recording: keeps running. Still stopping: started once that stop is done.
            io.github.zawa356.romlogger.core.acquisition.RunSequencer.StartDecision.Busy ->
                if (seq.currentPhase != io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.RUNNING &&
                    seq.currentPhase != io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STARTING) startAfterStop = true
        }
    }

    /** S8 (#66): skipped when a newer start was accepted meanwhile; that run keeps the service. */
    private fun leaveForegroundLater(generation: Long) {
        scope.launch(Dispatchers.Main) {
            val seq = graph.runSequencer
            while (seq.currentPhase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.STOPPING) delay(20)
            when {
                seq.currentGeneration != generation -> Unit
                // S10: a start that arrived while this run was stopping.
                startAfterStop -> { startAfterStop = false; startMeasurement(restarted = false) }
                else -> leaveForegroundAndStop()
            }
        }
    }

    /**
     * S8 (#66): a storage write failure ends the session by itself (ERROR). End the run here as well;
     * otherwise the sequencer stays RUNNING and every later start or adapter check is refused. The
     * session keeps showing ERROR and the reason until the next start.
     */
    private fun endRunOnWriteFailure(generation: Long) {
        scope.launch {
            val end = graph.session.snapshot.first { it.loggerState != LoggerState.STARTING && it.loggerState != LoggerState.LOGGING }
            if (end.loggerState != LoggerState.ERROR || graph.runSequencer.currentGeneration != generation) return@launch
            Log.w(TAG, "recording ended by a storage failure")
            endRun()
        }
    }

    /** Queues the end of the current run. False when nothing was starting or recording. */
    private fun endRun(): Boolean = graph.runSequencer.requestStop { generation, _ ->
        syncJob?.cancel()
        endSession(generation)
        requestSyncAfterStop()
        leaveForegroundLater(generation)
    }

    private fun startSyncLoop() {
        syncJob?.cancel()
        syncJob = scope.launch {
            while (isActive) {
                val startedNanos = System.nanoTime()
                var pause = SyncPacing.INTERVAL_MS
                try {
                    val result = SyncCoordinator.shared.runCycleIfIdle { graph.sync }
                    pause = SyncPacing.pauseMs(result, graph.sync.lastBatchFull, (System.nanoTime() - startedNanos) / 1_000_000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "sync cycle failed: ${e.javaClass.simpleName}")
                } catch (e: NotImplementedError) {
                    Log.w(TAG, "sync not wired; stopping sync loop")
                    return@launch
                }
                delay(pause)
            }
        }
    }

    private fun stopMeasurement() {
        syncJob?.cancel()
        if (!endRun()) {
            // Nothing starting or recording (or a stop already queued, which releases the service itself).
            if (graph.runSequencer.currentPhase == io.github.zawa356.romlogger.core.acquisition.RunSequencer.Phase.IDLE) {
                requestSyncAfterStop()
                leaveForegroundAndStop()
            }
        }
    }

    /** session.stop() (no-op when not started) + the vehicle end of exactly this run. Worker thread. */
    private fun endSession(generation: Long) {
        try {
            graph.session.stop()
        } catch (e: Exception) {
            Log.e(TAG, "session stop failed: ${e.javaClass.simpleName}")
        } catch (e: NotImplementedError) {
            Log.e(TAG, "session not wired (pre-integration build)")
        }
        runCatching { graph.vehicle?.onRunEnded(generation) }
    }

    /**
     * The low-latency loop ends with the run: hand the leftovers (flushed by stop) to an
     * immediate one-time drain instead of the 15 min periodic job (S3-C finding 3). Unique
     * KEEP work and SyncCoordinator keep it single-flight; it waits for a network.
     */
    private fun requestSyncAfterStop() {
        try {
            SyncScheduler.requestNow(applicationContext)
        } catch (e: RuntimeException) {
            Log.w(TAG, "immediate sync not scheduled: ${e.javaClass.simpleName}")
        }
    }

    private fun leaveForegroundAndStop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // Destroyed without an explicit stop (e.g. system / task removal): close the run on the
        // sequencer worker (after any start in progress); a later restart begins a new run anyway.
        runCatching { graph.runSequencer.requestStop { generation, _ -> endSession(generation) } }
        super.onDestroy()
    }

    private fun promoteToForeground(): Boolean {
        ensureChannel(this)
        val notification = buildNotification()
        val types = foregroundTypes(this)
        return try {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
            } catch (e: SecurityException) {
                val withoutLocation = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION.inv()
                if (withoutLocation == types) throw e
                // Location type can be refused while the app is in the background (while-in-use
                // rule). Keep ECU logging alive with connectedDevice only; GNSS may then stop.
                Log.w(TAG, "location FGS type refused; continuing with connectedDevice only")
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, withoutLocation)
            }
            true
        } catch (e: RuntimeException) {
            // e.g. ForegroundServiceStartNotAllowedException (API 31+) or SecurityException.
            Log.e(TAG, "startForeground failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** S6: separate, dismissible notification for a refused start (the FGS notification goes away). */
    private fun notifyStartRefused(message: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 33 && !hasPermission(this, Manifest.permission.POST_NOTIFICATIONS)) return
            val open = PendingIntent.getActivity(this, 2,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(REFUSED_NOTIFICATION_ID, NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("記録を開始できません")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        } catch (e: RuntimeException) {
            Log.w(TAG, "refusal notification failed: ${e.javaClass.simpleName}")
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, userStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("RomLogger 計測中")
            .setContentText("記録と送信をバックグラウンドで継続しています")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    companion object {
        private const val TAG = "MeasurementService"
        const val ACTION_START = "io.github.zawa356.romlogger.action.START_MEASUREMENT"
        const val ACTION_STOP = "io.github.zawa356.romlogger.action.STOP_MEASUREMENT"
        /** Stop pressed by the user in the notification. */
        const val ACTION_USER_STOP = "io.github.zawa356.romlogger.action.USER_STOP_MEASUREMENT"
        const val CHANNEL_ID = "measurement"
        const val NOTIFICATION_ID = 1001
        const val REFUSED_NOTIFICATION_ID = 1002

        fun startIntent(context: Context): Intent =
            Intent(context, MeasurementService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, MeasurementService::class.java).setAction(ACTION_STOP)

        internal fun userStopIntent(context: Context): Intent = stopIntent(context).setAction(ACTION_USER_STOP)

        /** The USB grace stop uses [ACTION_STOP] and is not a user stop. */
        internal fun isUserStop(action: String?): Boolean = action == ACTION_USER_STOP

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "計測サービス", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "計測中の常駐通知"
                    setShowBadge(false)
                }
            )
        }

        /**
         * connectedDevice always; location only when a location permission is granted
         * (API 34+ throws SecurityException for the location type without it). Types are
         * ignored before API 29 (ServiceCompat handles that).
         */
        fun foregroundTypes(context: Context): Int = foregroundTypes(
            Build.VERSION.SDK_INT,
            hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ||
                hasPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION),
        )

        internal fun foregroundTypes(sdkInt: Int, locationGranted: Boolean): Int {
            if (sdkInt < Build.VERSION_CODES.Q) return 0
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (locationGranted) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            return t
        }

        private fun hasPermission(context: Context, p: String) =
            ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    }
}
