package io.github.zawa356.romlogger.service

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.core.acquisition.LoggerControl

/** [LoggerControl] that drives [MeasurementService] with intents. */
class ServiceLoggerControl(context: Context) : LoggerControl {
    private val appContext = context.applicationContext

    override fun requestStart() {
        // While it waits it is already in the foreground; a new start from the background could lose the location type.
        if (MeasurementService.startWhileWaiting()) return
        ContextCompat.startForegroundService(appContext, MeasurementService.startIntent(appContext))
    }

    override fun requestStop() {
        try {
            // Plain start is enough when the service is already running (it is foreground).
            appContext.startService(MeasurementService.stopIntent(appContext))
        } catch (e: IllegalStateException) {
            // Background start restriction: the service promotes itself before stopping.
            Log.i(TAG, "startService refused, using startForegroundService for stop")
            ContextCompat.startForegroundService(appContext, MeasurementService.stopIntent(appContext))
        }
    }

    private companion object { const val TAG = "ServiceLoggerControl" }
}
