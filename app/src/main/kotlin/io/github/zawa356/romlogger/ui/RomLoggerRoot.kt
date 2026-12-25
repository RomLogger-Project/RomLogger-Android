package io.github.zawa356.romlogger.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Actions the UI can request. The integrator maps them to SettingsRepository/TokenStore/LoggerControl. */
data class RomLoggerCallbacks(
    val onSaveSettings: (AppSettings) -> Unit,
    val onSaveToken: (String) -> Unit,
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    /** Pairing enrollment (Issue #27); the integrator runs it off the main thread. */
    val onEnroll: (url: String, code: String) -> Unit = { _, _ -> },
    /** S8: the user confirmed exactly this previewed text; hand it to the Android share sheet. */
    val onShareDiagnostics: (text: String) -> Unit = {},
    val onClearPeaks: () -> Unit = {},
)

private val BUILT_IN_CHOICES = BuiltInDisplayPresets.all.map { it.presetId to it }
private val NO_DIAGNOSTICS: StateFlow<DiagnosticsUi?> = MutableStateFlow(null)

enum class RomLoggerScreen { METER, SETTINGS, DIAGNOSTICS }

/** Root: meter screen + settings screen, switched by a saveable state (no nav library). */
@Composable
fun RomLoggerRoot(
    meter: MeterUiState,
    settings: AppSettings,
    tokenConfigured: Boolean,
    measurementProfileIds: List<String>,
    callbacks: RomLoggerCallbacks,
    /** Stored selection ID -> preset (S12: a received preset has its own ID). */
    displayPresets: List<Pair<String, DisplayPreset>> = BUILT_IN_CHOICES,
    runtime: RuntimeUi = RuntimeUi(),
    runtimeCallbacks: RuntimeCallbacks = RuntimeCallbacks(),
    enrollment: EnrollmentUi = EnrollmentUi(),
    vehicleCallbacks: VehicleCallbacks = VehicleCallbacks(),
    profileLabel: (String) -> String = { it },
    /** S8: collected only while the details screen is shown. */
    diagnostics: StateFlow<DiagnosticsUi?> = NO_DIAGNOSTICS,
    garage: GarageUi = GarageUi(),
    garageCallbacks: GarageCallbacks = GarageCallbacks(),
) {
    var screen by rememberSaveable { mutableStateOf(RomLoggerScreen.METER) }
    RomLoggerTheme {
        // Android 15 draws every app behind the system bars; a camera hole and the keyboard cover the edges too.
        // Zero where the system already keeps the window clear of them (head unit with Android 13).
        Box(Modifier.fillMaxSize().background(MeterColors.Background).safeDrawingPadding()) {
            when (screen) {
                RomLoggerScreen.METER -> MeterScreen(
                    meter.copy(vehicleName = garage.nameToShow), onOpenSettings = { screen = RomLoggerScreen.SETTINGS },
                    onStart = callbacks.onStart, onStop = callbacks.onStop,
                    onOpenDiagnostics = { screen = RomLoggerScreen.DIAGNOSTICS },
                    display = DisplayMenu(displayPresets.map { (id, p) -> id to displayPresetLabel(id, p) }, settings.activeDisplayPresetId,
                        onSelect = { callbacks.onSaveSettings(settings.copy(activeDisplayPresetId = it)) }, onClearPeaks = callbacks.onClearPeaks),
                )
                RomLoggerScreen.DIAGNOSTICS -> {
                    BackHandler { screen = RomLoggerScreen.METER }
                    val d by diagnostics.collectAsStateWithLifecycle()
                    DiagnosticsScreen(d, onBack = { screen = RomLoggerScreen.METER }, onShare = callbacks.onShareDiagnostics,
                        header = headerItems(meter))
                }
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
                        onBack = { screen = RomLoggerScreen.METER },
                        runtime = runtime,
                        runtimeCallbacks = runtimeCallbacks,
                        enrollment = enrollment.copy(target = garage.nameToShow,
                            pendingRecords = garage.active?.pendingRecords ?: meter.sync.pendingRecords),
                        enrollmentCallbacks = EnrollmentCallbacks(callbacks.onEnroll),
                        vehicle = meter.vehicle,
                        vehicleCallbacks = vehicleCallbacks,
                        sync = meter.sync,
                        profileLabel = profileLabel,
                        garage = garage,
                        garageCallbacks = garageCallbacks,
                    )
                }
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
    displayPresetChoices: StateFlow<List<Pair<String, DisplayPreset>>>? = null,
    runtime: StateFlow<RuntimeUi>? = null,
    runtimeCallbacks: RuntimeCallbacks = RuntimeCallbacks(),
    enrollment: StateFlow<EnrollmentUi>? = null,
    vehicleCallbacks: VehicleCallbacks = VehicleCallbacks(),
    profileLabel: (String) -> String = { it },
    /** S8: collected only while the details screen is shown. */
    diagnostics: StateFlow<DiagnosticsUi?> = NO_DIAGNOSTICS,
    garage: StateFlow<GarageUi>? = null,
    garageCallbacks: GarageCallbacks = GarageCallbacks(),
) {
    val m by meter.collectAsStateWithLifecycle()
    val s by settings.collectAsStateWithLifecycle()
    val t by tokenConfigured.collectAsStateWithLifecycle()
    val r = runtime?.collectAsStateWithLifecycle()?.value ?: RuntimeUi()
    val p = displayPresetChoices?.collectAsStateWithLifecycle()?.value ?: BUILT_IN_CHOICES
    val e = enrollment?.collectAsStateWithLifecycle()?.value ?: EnrollmentUi()
    RomLoggerRoot(m, s, t, measurementProfileIds, callbacks, p, r, runtimeCallbacks, e, vehicleCallbacks, profileLabel, diagnostics,
        garage?.collectAsStateWithLifecycle()?.value ?: GarageUi(), garageCallbacks)
}
