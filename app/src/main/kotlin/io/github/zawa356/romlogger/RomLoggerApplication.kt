package io.github.zawa356.romlogger

import android.app.Application
import android.content.res.Configuration
import io.github.zawa356.romlogger.core.i18n.Texts
import io.github.zawa356.romlogger.sync.SyncScheduler

class RomLoggerApplication : Application() {
    /** Composition root. Created once per process. */
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        useLanguageOf(resources.configuration)
        graph = AppGraph(this)
        SyncScheduler.schedule(this)
    }

    /** The screens are recreated after this; a text that is already part of a state changes with its next update. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        useLanguageOf(newConfig)
    }
}

internal fun useLanguageOf(c: Configuration) = Texts.use(c.locales[0].language)
