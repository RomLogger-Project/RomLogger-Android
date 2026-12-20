package io.github.zawa356.romlogger.usb

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * [StopTimer] that keeps counting in deep sleep.
 *
 * A coroutine delay alone runs on uptime (stops while the CPU sleeps), so the deadline
 * is also armed as an inexact ELAPSED_REALTIME_WAKEUP alarm (setAndAllowWhileIdle: no
 * exact-alarm permission needed; Doze may defer it to the next maintenance window).
 * Whichever fires first calls back on the main thread; the controller ignores stale or
 * early callbacks by checking the deadline against elapsedRealtime.
 *
 * The alarm targets a receiver registered at runtime (explicit package, NOT_EXPORTED):
 * a pending stop only matters while this process lives, so no manifest receiver is needed.
 */
class AlarmStopTimer(context: Context, private val scope: CoroutineScope) : StopTimer {
    private val appContext = context.applicationContext
    private val alarms = appContext.getSystemService(AlarmManager::class.java)
    private var onFire: (() -> Unit)? = null
    private var fallback: Job? = null
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_DETACH_STOP) onFire?.invoke()
        }
    }

    override fun schedule(atElapsedMs: Long, onFire: () -> Unit) {
        cancel()
        this.onFire = onFire
        ensureReceiver()
        try {
            alarms?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pendingIntent())
        } catch (e: RuntimeException) {
            Log.w(TAG, "alarm not set: ${e.javaClass.simpleName}; relying on the in-process timer")
        }
        fallback = scope.launch {
            delay((atElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            this@AlarmStopTimer.onFire?.invoke()
        }
    }

    override fun cancel() {
        onFire = null
        fallback?.cancel()
        fallback = null
        try { alarms?.cancel(pendingIntent()) } catch (_: RuntimeException) {}
    }

    private fun ensureReceiver() {
        if (receiverRegistered) return
        ContextCompat.registerReceiver(appContext, receiver, IntentFilter(ACTION_DETACH_STOP),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun pendingIntent(): PendingIntent = PendingIntent.getBroadcast(
        appContext, REQUEST_CODE, Intent(ACTION_DETACH_STOP).setPackage(appContext.packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "AlarmStopTimer"
        const val ACTION_DETACH_STOP = "io.github.zawa356.romlogger.USB_DETACH_STOP"
        private const val REQUEST_CODE = 2001
    }
}
