package io.github.zawa356.romlogger.usb

import android.util.Log
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** What USB auto-start is doing; shown on the meter and in settings. */
sealed class UsbAutoStartStatus {
    data object Idle : UsbAutoStartStatus()
    /** The current run was started by an attach; a detach will stop it after the grace time. */
    data object RunningByUsb : UsbAutoStartStatus()
    /** Adapter detached during an attach-started run; the run stops at [stopAtMs] unless re-attached. */
    data class StopPending(val stopAtMs: Long) : UsbAutoStartStatus()
    /** The start request was refused (e.g. background FGS start restriction on API 31+). */
    data class StartFailed(val reason: String) : UsbAutoStartStatus()
}

/**
 * USB attach -> measurement start, detach -> delayed stop.
 *
 * Rules (no unconditional boot start, no always-on screen):
 * - Start only on a transition to "permission granted" for an attached device, only when
 *   enabled and only when no run is active. An already running (manual) run is untouched.
 * - A detach stops the run after [detachGraceMs] only if this controller started it. A
 *   re-attach within the grace time cancels the stop and keeps the same run (short
 *   connector glitches do not split runs). Manual runs keep recording GNSS/IMU on detach.
 * - If the run stops for any other reason (user stop, error), the controller forgets that
 *   it started it; a user stop is never undone while the adapter stays attached.
 *
 * Pure apart from [scope]; [start]/[stop] are the LoggerControl calls. [scope] must be
 * single-threaded (main): the inputs are handled without locks.
 */
class UsbAutoStartController(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val start: () -> Unit,
    private val stop: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val detachGraceMs: Long = DEFAULT_DETACH_GRACE_MS,
) {
    private val _status = MutableStateFlow<UsbAutoStartStatus>(UsbAutoStartStatus.Idle)
    val status: StateFlow<UsbAutoStartStatus> = _status.asStateFlow()

    private var usbGranted = false
    private var loggerActive = false
    private var startedByUsb = false
    private var pendingStop: Job? = null

    /** Collects both inputs. Call once (owner: AppGraph). */
    fun bind(usbState: StateFlow<UsbAttachState>, loggerState: StateFlow<LoggerState>) {
        scope.launch { loggerState.collect { onLoggerState(it) } }
        scope.launch { usbState.collect { onUsbState(it) } }
    }

    fun onUsbState(state: UsbAttachState) {
        val granted = state.isPermissionGranted()
        val wasGranted = usbGranted
        usbGranted = granted
        when {
            granted && !wasGranted -> onGranted()
            !granted && wasGranted && state == UsbAttachState.NONE -> onDetached()
        }
    }

    fun onLoggerState(state: LoggerState) {
        val active = state == LoggerState.LOGGING || state == LoggerState.STARTING
        val wasActive = loggerActive
        loggerActive = active
        if (active && !wasActive && _status.value is UsbAutoStartStatus.StartFailed) {
            _status.value = UsbAutoStartStatus.Idle // started by other means
        }
        if (wasActive && !active) {
            // Run ended (user stop, error, or our own delayed stop).
            startedByUsb = false
            cancelPendingStop()
            if (_status.value !is UsbAutoStartStatus.StartFailed) _status.value = UsbAutoStartStatus.Idle
        }
    }

    private fun onGranted() {
        if (pendingStop != null) {
            cancelPendingStop()
            if (startedByUsb) {
                Log.i(TAG, "adapter re-attached within grace; keeping the run")
                _status.value = UsbAutoStartStatus.RunningByUsb
                return
            }
        }
        if (loggerActive || !enabled()) return
        try {
            start()
            // loggerActive is left to the session: if the service fails to start, a later
            // attach can try again. A detach before STARTING still schedules the stop
            // (stopping a service that is not running is harmless).
            startedByUsb = true
            _status.value = UsbAutoStartStatus.RunningByUsb
            Log.i(TAG, "measurement started by USB attach")
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (IllegalStateException) etc.
            Log.w(TAG, "auto start refused: ${e.javaClass.simpleName}")
            _status.value = UsbAutoStartStatus.StartFailed(e.javaClass.simpleName)
        }
    }

    private fun onDetached() {
        if (_status.value is UsbAutoStartStatus.StartFailed) _status.value = UsbAutoStartStatus.Idle
        if (!startedByUsb) return
        cancelPendingStop()
        val stopAt = clock() + detachGraceMs
        _status.value = UsbAutoStartStatus.StopPending(stopAt)
        pendingStop = scope.launch {
            delay(detachGraceMs)
            pendingStop = null
            if (!usbGranted && startedByUsb) {
                Log.i(TAG, "adapter not re-attached; stopping the USB-started run")
                startedByUsb = false
                _status.value = UsbAutoStartStatus.Idle
                try { stop() } catch (e: RuntimeException) {
                    Log.w(TAG, "auto stop failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun cancelPendingStop() {
        pendingStop?.cancel()
        pendingStop = null
    }

    companion object {
        private const val TAG = "UsbAutoStart"
        /** Provisional (user decision pending): long enough for a connector glitch. */
        const val DEFAULT_DETACH_GRACE_MS = 60_000L
    }
}

/**
 * Permission is held for the current device. S2-A may add transport states
 * (connecting/connected); they must count as granted too.
 */
fun UsbAttachState.isPermissionGranted(): Boolean = this == UsbAttachState.ATTACHED_UNSUPPORTED

/** Meter label for the attach state (null = nothing to show). */
fun UsbAttachState.label(): String? = when (this) {
    UsbAttachState.NONE -> null
    UsbAttachState.PERMISSION_PENDING -> "USB許可待ち"
    UsbAttachState.PERMISSION_DENIED -> "USB許可なし"
    UsbAttachState.ATTACHED_UNSUPPORTED -> "USB接続（通信未対応）"
}

/**
 * One status text for the meter chip: attach state plus what auto-start is doing.
 * Null when nothing is attached and nothing is pending.
 */
fun usbStatusText(attach: UsbAttachState, auto: UsbAutoStartStatus, nowMs: Long): String? {
    val autoText = when (auto) {
        UsbAutoStartStatus.Idle -> null
        UsbAutoStartStatus.RunningByUsb -> "自動開始"
        is UsbAutoStartStatus.StopPending -> "切断: ${((auto.stopAtMs - nowMs).coerceAtLeast(0) + 999) / 1000}秒後に停止"
        is UsbAutoStartStatus.StartFailed -> "自動開始失敗（画面から開始してください）"
    }
    val attachText = attach.label()
    return listOfNotNull(attachText, autoText).takeIf { it.isNotEmpty() }?.joinToString(" / ")
}
