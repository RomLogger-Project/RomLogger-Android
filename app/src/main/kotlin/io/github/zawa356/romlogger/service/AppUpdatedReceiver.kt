package io.github.zawa356.romlogger.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.zawa356.romlogger.RomLoggerApplication

/** An update ends the process; with the adapter attached the recording goes on without opening the app. */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val graph = (context.applicationContext as RomLoggerApplication).graph
        graph.usbAutoStart.onAppUpdated(graph.usbAttach.state.value)
    }
}
