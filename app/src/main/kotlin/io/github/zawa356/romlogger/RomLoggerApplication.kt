package io.github.zawa356.romlogger

import android.app.Application
import io.github.zawa356.romlogger.sync.SyncScheduler

class RomLoggerApplication : Application() {
    /** Composition root. Created once per process. */
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        SyncScheduler.schedule(this)
    }
}
