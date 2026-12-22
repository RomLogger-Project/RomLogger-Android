package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.remote.MeasurementChip
import io.github.zawa356.romlogger.core.spool.SpoolStats
import io.github.zawa356.romlogger.core.sync.SyncStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Samples the input flows at a fixed period (default 100 ms = at most 10 recompositions
 * per second, independent of how fast sources publish) and builds [MeterUiState].
 * The periodic tick also moves widgets to STALE when no new value arrives.
 *
 * Integrator wiring example (activity or ViewModel scope):
 * ```
 * MeterStateHolder(lifecycleScope, graph.session.snapshot, presetFlow,
 *     spoolStats = pollingStateFlow(lifecycleScope, 2000) { graph.spool.stats() },
 *     syncStatus = graph.sync.status)
 * ```
 */
class MeterStateHolder(
    scope: CoroutineScope,
    private val snapshot: StateFlow<SessionSnapshot>,
    private val preset: StateFlow<DisplayPreset>,
    private val spoolStats: StateFlow<SpoolStats?> = MutableStateFlow(null),
    private val syncStatus: StateFlow<SyncStatus?> = MutableStateFlow(null),
    private val usbAttach: StateFlow<String?> = MutableStateFlow(null),
    private val notes: StateFlow<List<String>> = MutableStateFlow(emptyList()),
    private val cautions: StateFlow<List<String>> = MutableStateFlow(emptyList()),
    private val measurement: StateFlow<List<MeasurementChip>?> = MutableStateFlow(emptyList()),
    /** S6: selected measurement profile name. */
    private val profileName: StateFlow<String?> = MutableStateFlow(null),
    /** S6: start time (epoch ms) of the current run, null when unknown. */
    private val runStartedAtMs: StateFlow<Long?> = MutableStateFlow(null),
    /** S6: vehicle feature state; stays null in builds without it. */
    private val vehicle: StateFlow<io.github.zawa356.romlogger.vehicle.VehicleUi?> = MutableStateFlow(null),
    private val clock: () -> Long = System::currentTimeMillis,
    periodMs: Long = DEFAULT_PERIOD_MS,
) {
    private fun current(): MeterUiState = MeterUiStateBuilder.build(
        snapshot.value, spoolStats.value, syncStatus.value, preset.value, usbAttach.value, notes.value, clock(),
        cautions.value, measurement.value ?: emptyList(),
        profileName = profileName.value, runStartedAtMs = runStartedAtMs.value, vehicle = vehicle.value,
    )

    val uiState: StateFlow<MeterUiState> = channelFlow {
        // The polled inputs run only while something collects them; reading `.value` alone would leave
        // them at their initial value for ever. Collected here, so they run exactly while the meter is shown.
        for (input in listOf(spoolStats, measurement, profileName, runStartedAtMs)) launch { input.collect { } }
        while (true) {
            send(current())
            delay(periodMs)
        }
    }.distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), current())

    companion object {
        const val DEFAULT_PERIOD_MS = 100L
    }
}

/**
 * Polls a blocking reader (e.g. `spool.stats()`) off the main thread. A failing read
 * yields null ("unknown"), never a fabricated value.
 */
fun <T> pollingStateFlow(
    scope: CoroutineScope,
    periodMs: Long,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    read: () -> T?,
): StateFlow<T?> = flow {
    while (true) {
        emit(runCatching(read).getOrNull())
        delay(periodMs)
    }
}.flowOn(dispatcher).stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)
