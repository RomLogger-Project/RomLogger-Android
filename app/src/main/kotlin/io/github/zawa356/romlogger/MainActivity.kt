package io.github.zawa356.romlogger

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.ui.MeterUiStateBuilder
import io.github.zawa356.romlogger.ui.RomLoggerCallbacks
import io.github.zawa356.romlogger.ui.RomLoggerRoot

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            // Placeholder until the integrator wires AppGraph (session/settings/token/control):
            // an empty session, so every widget shows 未取得. Nothing is persisted here.
            var settings by remember { mutableStateOf(AppSettings()) }
            RomLoggerRoot(
                meter = MeterUiStateBuilder.build(
                    MeterUiStateBuilder.emptySnapshot(), null, null,
                    BuiltInDisplayPresets.resolve(settings.activeDisplayPresetId),
                    usbAttach = null, notes = listOf("計測経路 未接続（統合前）"), nowMs = System.currentTimeMillis(),
                ),
                settings = settings,
                tokenConfigured = false,
                measurementProfileIds = listOf(settings.activeMeasurementProfileId),
                callbacks = RomLoggerCallbacks(
                    onSaveSettings = { settings = it },
                    onSaveToken = {},
                    onStart = {},
                    onStop = {},
                ),
            )
        }
    }
}
