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
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.vehicle.VehicleStartRefused
import io.github.zawa356.romlogger.sync.SyncCoordinator
import io.github.zawa356.romlogger.sync.SyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground measurement service.
 *
 * - ACTION_START: promote to foreground, start a NEW run via the session.
 * - ACTION_STOP: session.stop() (flush + logging_stop), then leave foreground and stopSelf.
 * - null intent (START_STICKY restart after process death): the in-memory session of the
 *   new process starts a NEW run; the previous run is never resumed.
 * - While running, a low-latency sync loop calls graph.sync.runOnce() every
 *   [SYNC_INTERVAL_MS] through [SyncCoordinator.shared] (single-flight with WorkManager).
 */
class MeasurementService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var syncJob: Job? = null
    @Volatile private var running = false
    @Volatile private var stopping = false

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
            ACTION_STOP -> stopMeasurement()
            else -> startMeasurement(restarted = intent == null)
        }
        return START_STICKY
    }

    private fun startMeasurement(restarted: Boolean) {
        if (running || stopping) return
        running = true
        if (restarted) Log.i(TAG, "sticky restart: starting a new run")
        scope.launch(Dispatchers.IO) {
            try {
                val g = graph
                // S6: the daily vehicle path opens the ECU on an automatic start only when allowed.
                g.runStartTrigger = when {
                    restarted -> RunStartTrigger.PROCESS_RESTART
                    g.runtimePrefs.usbStartedRun -> RunStartTrigger.USB_ATTACH
                    else -> RunStartTrigger.MANUAL
                }
                val rev = g.activeProfileRevision()
                g.session.start(rev, g.sourcesFor(rev))
                startSyncLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: VehicleStartRefused) {
                // Never a silent fallback to synthetic data: the run does not start, the user sees why.
                Log.w(TAG, "vehicle start refused")
                notifyStartRefused(e.userMessage)
                runCatching { graph.vehicle?.onRunEnded() }
                failAndStop()
            } catch (e: Exception) {
                Log.e(TAG, "session start failed: ${e.javaClass.simpleName}")
                failAndStop()
            } catch (e: NotImplementedError) {
                Log.e(TAG, "session not wired (pre-integration build)")
                failAndStop()
            }
        }
    }

    private suspend fun failAndStop() {
        running = false
        withContext(Dispatchers.Main) { leaveForegroundAndStop() }
    }

    private fun startSyncLoop() {
        syncJob?.cancel()
        syncJob = scope.launch {
            while (isActive) {
                try {
                    SyncCoordinator.shared.runCycleIfIdle { graph.sync }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "sync cycle failed: ${e.javaClass.simpleName}")
                } catch (e: NotImplementedError) {
                    Log.w(TAG, "sync not wired; stopping sync loop")
                    return@launch
                }
                delay(SYNC_INTERVAL_MS)
            }
        }
    }

    private fun stopMeasurement() {
        if (stopping) return
        stopping = true
        syncJob?.cancel()
        scope.launch(Dispatchers.IO) {
            try {
                if (running) graph.session.stop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "session stop failed: ${e.javaClass.simpleName}")
            } catch (e: NotImplementedError) {
                Log.e(TAG, "session not wired (pre-integration build)")
            }
            running = false
            runCatching { graph.vehicle?.onRunEnded() }
            requestSyncAfterStop()
            withContext(Dispatchers.Main) { leaveForegroundAndStop() }
        }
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
        if (running && !stopping) {
            // Destroyed without an explicit stop (e.g. system / task removal): close the run
            // off the main thread; a later restart begins a new run anyway.
            running = false
            Thread({
                try { graph.session.stop() } catch (e: Exception) {
                    Log.w(TAG, "session stop on destroy failed: ${e.javaClass.simpleName}")
                } catch (e: NotImplementedError) { /* not wired */ }
                runCatching { graph.vehicle?.onRunEnded() }
            }, "measurement-stop").start()
        }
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
        val stop = PendingIntent.getService(this, 1, stopIntent(this),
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
        const val CHANNEL_ID = "measurement"
        const val NOTIFICATION_ID = 1001
        const val REFUSED_NOTIFICATION_ID = 1002
        const val SYNC_INTERVAL_MS = 2_000L

        fun startIntent(context: Context): Intent =
            Intent(context, MeasurementService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, MeasurementService::class.java).setAction(ACTION_STOP)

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
