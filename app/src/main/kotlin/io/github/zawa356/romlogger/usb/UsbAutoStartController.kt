package io.github.zawa356.romlogger.usb

import android.util.Log
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Fires a callback at an elapsedRealtime deadline. Production: [AlarmStopTimer] (keeps
 * counting in deep sleep); tests: a fake. [schedule] replaces any earlier schedule.
 */
interface StopTimer {
    fun schedule(atElapsedMs: Long, onFire: () -> Unit)
    fun cancel()
}

/**
 * USB attach -> measurement start, detach -> delayed stop.
 *
 * One rule: while enabled, an attached adapter with permission is recorded.
 * - A run starts when the adapter is attached, when the app is opened, updated or shown again, and after
 *   the device slept (ignition off). Not while one is active.
 * - A user stop ([userStopped], also the remote safety gate's input) holds only until one of these: the
 *   adapter is attached (also after a short glitch: cranking the engine is one), the app is opened anew or
 *   updated, or the device slept for at least [detachGraceMs]. Coming back from another screen is none of
 *   them. The start ends the user stop ([clearUserStop]).
 * - A detach stops the run after [detachGraceMs] if this controller started it, or the user did with the
 *   adapter in place ([onManualStart]): a run left open would keep the next attach from starting one. A
 *   re-attach within the grace time cancels the stop and keeps the same run (short
 *   connector glitches do not split runs). Any other run keeps recording GNSS/IMU on detach.
 * - "Started by USB" is persisted ([persist]) so that after a sticky service restart
 *   (process death) a run with no adapter attached is still stopped after the grace time.
 *   A start that USB leaves alone clears it.
 * - If the run stops for any other reason (user stop, error), the controller forgets that
 *   it started it.
 *
 * [clock] is elapsedRealtime (counts in deep sleep). Pure apart from [scope] and [timer];
 * [start]/[stop] are the LoggerControl calls. All inputs must arrive on one thread (main).
 */
class UsbAutoStartController(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val userStopped: () -> Boolean,
    private val start: () -> Unit,
    private val stop: () -> Unit,
    private val timer: StopTimer,
    private val clock: () -> Long,
    persistedStartedByUsb: Boolean = false,
    private val persist: (Boolean) -> Unit = {},
    private val detachGraceMs: Long = DEFAULT_DETACH_GRACE_MS,
    private val clearUserStop: () -> Unit = {},
    /** Total deep sleep since boot (elapsedRealtime - uptimeMillis). */
    private val sleptMs: () -> Long = { 0L },
) {
    private val _status = MutableStateFlow<UsbAutoStartStatus>(UsbAutoStartStatus.Idle)
    val status: StateFlow<UsbAutoStartStatus> = _status.asStateFlow()

    private var usbGranted = false
    /** An adapter is attached, whatever its permission. */
    private var usbAttached = false
    private var loggerActive = false
    private var startedByUsb = persistedStartedByUsb
    /** Our own stop was requested and the session has not reported it yet. */
    private var stopping = false
    /** A start was queued behind that stop: the run ending is not the one this controller now owns. */
    private var restartQueued = false
    /** Non-null while a delayed stop is pending (elapsedRealtime). */
    private var stopDeadline: Long? = null
    /** Invalidates timer callbacks that belong to a cancelled schedule. */
    private var generation = 0
    /**
     * A start was requested in this process and the session has not reported it yet:
     * duplicate attach events must not request a second start. Cleared when the run
     * becomes active, on detach (a re-plug may retry) and when the start is refused.
     */
    private var startPending = false
    /** [sleptMs] when [onAppShown] last looked; null = not yet in this process. */
    private var sleptAtShown: Long? = null

    /** Collects both inputs. Call once (owner: AppGraph), after the attached-device scan. */
    fun bind(usbState: StateFlow<UsbAttachState>, loggerState: StateFlow<LoggerState>) {
        // The current values are a baseline, not events: an adapter that is already attached
        // when the process starts does not start a run by itself (see [onAppShown]).
        usbGranted = usbState.value.isPermissionGranted()
        usbAttached = usbState.value != UsbAttachState.NONE
        loggerActive = loggerState.value.let { it == LoggerState.LOGGING || it == LoggerState.STARTING }
        if (startedByUsb && loggerActive && !usbGranted) scheduleStop()
        scope.launch { usbState.collect { onUsbState(it) } }
        scope.launch { loggerState.collect { onLoggerState(it) } }
    }

    fun onUsbState(state: UsbAttachState) {
        val granted = state.isPermissionGranted()
        val wasGranted = usbGranted
        usbGranted = granted
        val wasAttached = usbAttached
        usbAttached = state != UsbAttachState.NONE
        when {
            granted && !wasGranted -> onGranted()
            wasAttached && !usbAttached -> onDetached()
        }
    }

    fun onLoggerState(state: LoggerState) {
        val active = state == LoggerState.LOGGING || state == LoggerState.STARTING
        val wasActive = loggerActive
        loggerActive = active
        if (active && !wasActive) {
            startPending = false
            if (_status.value is UsbAutoStartStatus.StartFailed) _status.value = UsbAutoStartStatus.Idle
            // Sticky restart of a USB-started run while the adapter is absent.
            if (startedByUsb && !usbGranted && stopDeadline == null) {
                Log.i(TAG, "USB-started run active without adapter; scheduling stop")
                scheduleStop()
            } else if (startedByUsb && usbGranted) {
                _status.value = UsbAutoStartStatus.RunningByUsb
            }
        }
        if (wasActive && !active) {
            stopping = false
            if (restartQueued) {
                restartQueued = false
                return // the queued run is still ours
            }
            // Run ended (user stop, error, or our own delayed stop).
            setStartedByUsb(false)
            cancelPendingStop()
            if (_status.value !is UsbAutoStartStatus.StartFailed) _status.value = UsbAutoStartStatus.Idle
        }
    }

    /**
     * The user started a run from the UI. While enabled and with the adapter in place it is a run like any
     * other: it ends with a detach, and the next attach starts the next one. Otherwise USB leaves it alone.
     */
    fun onManualStart() {
        if (enabled() && usbGranted) return own()
        setStartedByUsb(false)
        cancelPendingStop()
        _status.value = UsbAutoStartStatus.Idle
    }

    /** A run was asked for remotely with the adapter attached: like one started by the attach, it ends with a detach. */
    fun onRemoteStart() = own()

    private fun own() {
        cancelPendingStop()
        setStartedByUsb(true)
        _status.value = UsbAutoStartStatus.RunningByUsb
    }

    /**
     * An explicit USB_DEVICE_ATTACHED intent reached the app for the adapter now tracked by
     * the attach handler ([state] is its state after handling the intent). This is an event,
     * unlike the baseline taken in [bind]: when the process was cold-started by the attach of
     * an adapter that already holds permission, the scan in AppGraph has made "granted" the
     * baseline and no granted transition follows, so this starts the run (once). A plain
     * launcher start never calls this. A pending permission is handled by [onUsbState].
     */
    fun onAttachIntent(state: UsbAttachState) {
        if (!state.isPermissionGranted()) return
        usbGranted = true
        usbAttached = true
        onGranted()
    }

    /**
     * The app came to the front with the adapter in [state]. [opened]: launched anew, not brought back from
     * another screen; the first look of this process and the first one after a long sleep count the same.
     */
    fun onAppShown(state: UsbAttachState, opened: Boolean = false) {
        val slept = sleptMs()
        val since = sleptAtShown
        sleptAtShown = slept
        if (userStopped() && !opened && since != null && slept - since < detachGraceMs) return
        startIfAttached(state)
    }

    /** The app was updated, which ended its process and the run with it. */
    fun onAppUpdated(state: UsbAttachState) = startIfAttached(state)

    private fun startIfAttached(state: UsbAttachState) {
        if (!state.isPermissionGranted() || stopDeadline != null) return
        usbGranted = true
        usbAttached = true
        onGranted()
    }

    /** The service refused the start (no definition yet, busy, ...): the next occasion tries again. */
    fun onStartRefused() {
        startPending = false
        if (loggerActive) return
        setStartedByUsb(false)
        _status.value = UsbAutoStartStatus.Idle
    }

    private fun onGranted() {
        val deadline = stopDeadline
        if (deadline != null) {
            cancelPendingStop()
            if (startedByUsb && clock() >= deadline) {
                // The device slept past the deadline: the old run ends now, this drive gets its own run.
                Log.i(TAG, "adapter re-attached after grace; ending the previous run")
                requestOwnStop()
            } else if (startedByUsb) {
                Log.i(TAG, "adapter re-attached within grace; keeping the run")
                _status.value = UsbAutoStartStatus.RunningByUsb
                return
            }
        }
        if ((loggerActive && !stopping) || startPending || !enabled()) return
        try {
            startPending = true
            start() // while [stopping]: the service starts it right after the stop
            restartQueued = stopping
            clearUserStop()
            // loggerActive is left to the session: if the service fails to start, a later
            // attach can try again. A detach before STARTING still schedules the stop
            // (stopping a service that is not running is harmless).
            setStartedByUsb(true)
            _status.value = UsbAutoStartStatus.RunningByUsb
            Log.i(TAG, "measurement started by USB attach or app start")
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (IllegalStateException) etc.
            startPending = false
            Log.w(TAG, "auto start refused: ${e.javaClass.simpleName}")
            _status.value = UsbAutoStartStatus.StartFailed(e.javaClass.simpleName)
        }
    }

    private fun onDetached() {
        startPending = false
        if (_status.value is UsbAutoStartStatus.StartFailed) _status.value = UsbAutoStartStatus.Idle
        // A stop already pending (re-attached without permission, gone again) keeps its deadline.
        if (startedByUsb && stopDeadline == null) scheduleStop()
    }

    private fun scheduleStop() {
        cancelPendingStop()
        val g = generation
        val deadline = clock() + detachGraceMs
        stopDeadline = deadline
        _status.value = UsbAutoStartStatus.StopPending(deadline)
        timer.schedule(deadline) { onDeadline(g) }
    }

    private fun onDeadline(g: Int) {
        val deadline = stopDeadline ?: return
        if (g != generation) return // stale callback of a cancelled schedule
        if (clock() < deadline) {
            timer.schedule(deadline) { onDeadline(g) } // early wake-up: wait for the rest
            return
        }
        stopDeadline = null
        if (usbGranted || !startedByUsb) return
        Log.i(TAG, "adapter not re-attached; stopping the USB-started run")
        requestOwnStop()
    }

    private fun requestOwnStop() {
        setStartedByUsb(false)
        _status.value = UsbAutoStartStatus.Idle
        stopping = loggerActive
        try { stop() } catch (e: RuntimeException) {
            Log.w(TAG, "auto stop failed: ${e.javaClass.simpleName}")
        }
    }

    private fun cancelPendingStop() {
        generation++
        if (stopDeadline != null) {
            stopDeadline = null
            timer.cancel()
        }
    }

    private fun setStartedByUsb(value: Boolean) {
        if (startedByUsb == value) return
        startedByUsb = value
        persist(value)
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
    UsbAttachState.PERMISSION_PENDING -> tr("USB許可待ち")
    UsbAttachState.PERMISSION_DENIED -> tr("USB許可なし")
    UsbAttachState.ATTACHED_UNSUPPORTED -> tr("USB接続")
}

/**
 * One status text for the meter chip: attach state plus what auto-start is doing.
 * Null when nothing is attached and nothing is pending.
 */
fun usbStatusText(attach: UsbAttachState, auto: UsbAutoStartStatus, nowMs: Long): String? {
    val autoText = when (auto) {
        UsbAutoStartStatus.Idle -> null
        UsbAutoStartStatus.RunningByUsb -> tr("自動開始")
        is UsbAutoStartStatus.StopPending -> tr("切断: {0}秒後に停止", ((auto.stopAtMs - nowMs).coerceAtLeast(0) + 999) / 1000)
        is UsbAutoStartStatus.StartFailed -> tr("自動開始失敗（画面から開始してください）")
    }
    val attachText = attach.label()
    return listOfNotNull(attachText, autoText).takeIf { it.isNotEmpty() }?.joinToString(" / ")
}
