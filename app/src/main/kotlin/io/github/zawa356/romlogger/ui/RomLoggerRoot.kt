package io.github.zawa356.romlogger.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import kotlinx.coroutines.flow.StateFlow

/** Actions the UI can request. The integrator maps them to SettingsRepository/TokenStore/LoggerControl. */
data class RomLoggerCallbacks(
    val onSaveSettings: (AppSettings) -> Unit,
    val onSaveToken: (String) -> Unit,
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    /** Pairing enrollment (Issue #27); the integrator runs it off the main thread. */
    val onEnroll: (url: String, code: String) -> Unit = { _, _ -> },
)

enum class RomLoggerScreen { METER, SETTINGS }

/** Root: meter screen + settings screen, switched by a saveable state (no nav library). */
@Composable
fun RomLoggerRoot(
    meter: MeterUiState,
    settings: AppSettings,
    tokenConfigured: Boolean,
    measurementProfileIds: List<String>,
    callbacks: RomLoggerCallbacks,
    displayPresets: List<DisplayPreset> = BuiltInDisplayPresets.all,
    runtime: RuntimeUi = RuntimeUi(),
    runtimeCallbacks: RuntimeCallbacks = RuntimeCallbacks(),
    enrollment: EnrollmentUi = EnrollmentUi(),
    vehicleCallbacks: VehicleCallbacks = VehicleCallbacks(),
    profileLabel: (String) -> String = { it },
) {
    var screen by rememberSaveable { mutableStateOf(RomLoggerScreen.METER) }
    RomLoggerTheme {
        when (screen) {
            RomLoggerScreen.METER -> MeterScreen(
                meter, onOpenSettings = { screen = RomLoggerScreen.SETTINGS },
                onStart = callbacks.onStart, onStop = callbacks.onStop,
            )
            RomLoggerScreen.SETTINGS -> {
                BackHandler { screen = RomLoggerScreen.METER }
                SettingsScreen(
                    settings = settings,
                    tokenConfigured = tokenConfigured,
                    displayPresets = displayPresets,
                    measurementProfileIds = measurementProfileIds,
                    loggerState = meter.loggerState,
                    onSaveSettings = callbacks.onSaveSettings,
                    onSaveToken = callbacks.onSaveToken,
                    onStart = callbacks.onStart,
                    onStop = callbacks.onStop,
                    onBack = { screen = RomLoggerScreen.METER },
                    runtime = runtime,
                    runtimeCallbacks = runtimeCallbacks,
                    enrollment = enrollment.copy(pendingRecords = meter.sync.pendingRecords),
                    enrollmentCallbacks = EnrollmentCallbacks(callbacks.onEnroll),
                    vehicle = meter.vehicle,
                    vehicleCallbacks = vehicleCallbacks,
                    sync = meter.sync,
                    profileLabel = profileLabel,
                )
            }
        }
    }
}

/** Flow-based overload for wiring from AppGraph (collects with lifecycle awareness). */
@Composable
fun RomLoggerRoot(
    meter: StateFlow<MeterUiState>,
    settings: StateFlow<AppSettings>,
    tokenConfigured: StateFlow<Boolean>,
    measurementProfileIds: List<String>,
    callbacks: RomLoggerCallbacks,
    displayPresets: List<DisplayPreset> = BuiltInDisplayPresets.all,
    runtime: StateFlow<RuntimeUi>? = null,
    runtimeCallbacks: RuntimeCallbacks = RuntimeCallbacks(),
    enrollment: StateFlow<EnrollmentUi>? = null,
    vehicleCallbacks: VehicleCallbacks = VehicleCallbacks(),
    profileLabel: (String) -> String = { it },
) {
    val m by meter.collectAsStateWithLifecycle()
    val s by settings.collectAsStateWithLifecycle()
    val t by tokenConfigured.collectAsStateWithLifecycle()
    val r = runtime?.collectAsStateWithLifecycle()?.value ?: RuntimeUi()
    val e = enrollment?.collectAsStateWithLifecycle()?.value ?: EnrollmentUi()
    RomLoggerRoot(m, s, t, measurementProfileIds, callbacks, displayPresets, r, runtimeCallbacks, e, vehicleCallbacks, profileLabel)
}
