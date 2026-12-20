package io.github.zawa356.romlogger

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        graph.usbAttach.handleIntent(intent)

        val settingsFlow = graph.settings.settings
        val presetFlow = settingsFlow
            .map { BuiltInDisplayPresets.resolve(it.activeDisplayPresetId) }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, BuiltInDisplayPresets.resolve(settingsFlow.value.activeDisplayPresetId))
        val usbFlow: StateFlow<String?> = graph.usbAttach.state
            .map { it.name }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, null)
        val holder = MeterStateHolder(
            lifecycleScope,
            graph.session.snapshot,
            presetFlow,
            spoolStats = spoolStatsFlow(),
            syncStatus = graph.sync.status,
            usbAttach = usbFlow,
        )
        // Only "configured or not" reaches the UI, never the token itself.
        val tokenConfigured = MutableStateFlow(graph.tokenStore.getToken() != null)

        setContent {
            RomLoggerRoot(
                holder.uiState,
                settingsFlow,
                tokenConfigured,
                BuiltInProfiles.IDS.toList(),
                RomLoggerCallbacks(
                    onSaveSettings = { s ->
                        graph.saveSettings(s)
                        tokenConfigured.value = graph.tokenStore.getToken() != null
                    },
                    // The token is bound to the server URL saved at this moment.
                    onSaveToken = { t ->
                        graph.saveToken(t.ifBlank { null })
                        tokenConfigured.value = graph.tokenStore.getToken() != null
                    },
                    onStart = { graph.loggingStoppedByUser = false; graph.loggerControl.requestStart() },
                    onStop = { graph.loggingStoppedByUser = true; graph.loggerControl.requestStop() },
                ),
            )
        }
    }

    /** Polls spool counters off the main thread; a failed read shows as unknown (null). */
    private fun spoolStatsFlow(): StateFlow<SpoolStats?> = flow {
        while (true) {
            emit(runCatching { graph.spool.stats() }.getOrNull())
            delay(2000)
        }
    }.flowOn(Dispatchers.IO).stateIn(lifecycleScope, SharingStarted.WhileSubscribed(5000), null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        graph.usbAttach.handleIntent(intent)
    }
}
