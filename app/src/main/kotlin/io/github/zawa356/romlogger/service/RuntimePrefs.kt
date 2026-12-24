package io.github.zawa356.romlogger.service

import android.content.Context
import io.github.zawa356.romlogger.core.acquisition.StoredUserStop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-local runtime preferences (not part of AppSettings: they are never sent to or
 * changed by the Server, and they do not affect what is acquired).
 */
class RuntimePrefs(
    context: Context,
    /** S6: the daily candidate passes false (auto-start only after the owner turns it on). */
    private val defaultUsbAutoStart: Boolean = DEFAULT_USB_AUTO_START,
    /** S6: the daily candidate passes false (GNSS is sent only after explicit permission). */
    private val defaultGnssUpload: Boolean = DEFAULT_GNSS_UPLOAD,
) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val _usbAutoStart = MutableStateFlow(prefs.getBoolean(KEY_USB_AUTO_START, defaultUsbAutoStart))

    /** Start measuring when the ECU adapter is attached and USB permission is granted. */
    val usbAutoStart: StateFlow<Boolean> = _usbAutoStart.asStateFlow()

    fun setUsbAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USB_AUTO_START, enabled).apply()
        _usbAutoStart.value = enabled
    }

    private val _gnssUpload = MutableStateFlow(
        // Missing or wrong type: the decided default (ON).
        runCatching { prefs.getBoolean(KEY_GNSS_UPLOAD, defaultGnssUpload) }.getOrDefault(defaultGnssUpload),
    )

    /** S3-D(1) Send GNSS observations to the Server. Local recording is not affected. */
    val gnssUpload: StateFlow<Boolean> = _gnssUpload.asStateFlow()

    /**
     * Durable write (commit(), not apply(): an OFF lost by a kill would send GNSS after restart).
     * Returns false if it was not written. Called through GnssUploadGate only.
     */
    fun commitGnssUpload(enabled: Boolean): Boolean {
        // Issue #31(1): a failed OFF would read as ON after a restart; retry before reporting it.
        val ok = commitWithRetry { prefs.edit().putBoolean(KEY_GNSS_UPLOAD, enabled).commit() }
        _gnssUpload.value = enabled
        return ok
    }

    // Missing or wrong type: OFF. A new key on purpose: an earlier per-run test session never turns it on.
    private val _remoteChangesAllowed = MutableStateFlow(
        runCatching { prefs.getBoolean(KEY_REMOTE_CHANGES_ALLOWED, false) }.getOrDefault(false),
    )

    /** S10: the owner allows remote measurement changes (product builds; see VariantPolicy). */
    val remoteChangesAllowed: StateFlow<Boolean> = _remoteChangesAllowed.asStateFlow()

    /**
     * Durable write; device UI only. OFF takes effect at once even when it could not be stored;
     * ON only when stored. Returns false if it was not written.
     */
    fun setRemoteChangesAllowed(allowed: Boolean): Boolean {
        if (!allowed) _remoteChangesAllowed.value = false
        val ok = commitWithRetry { prefs.edit().putBoolean(KEY_REMOTE_CHANGES_ALLOWED, allowed).commit() }
        if (allowed && ok) _remoteChangesAllowed.value = true
        // A failed commit keeps ON in the in-memory map; a later write of another key would store it.
        if (allowed && !ok) runCatching { prefs.edit().putBoolean(KEY_REMOTE_CHANGES_ALLOWED, false).apply() }
        return ok
    }

    /** True once the first-launch permission dialog has been shown. */
    var permissionsAsked: Boolean
        get() = prefs.getBoolean(KEY_PERMISSIONS_ASKED, false)
        set(value) { prefs.edit().putBoolean(KEY_PERMISSIONS_ASKED, value).apply() }

    /**
     * The current run was started by USB attach (survives process death so that a sticky
     * restart without the adapter still ends after the detach grace time).
     */
    var usbStartedRun: Boolean
        get() = prefs.getBoolean(KEY_USB_STARTED_RUN, false)
        set(value) { prefs.edit().putBoolean(KEY_USB_STARTED_RUN, value).apply() }

    /** The last user stop (see UserStop); durable, because the process may end while nothing is recorded. */
    fun loadUserStop(): StoredUserStop? = runCatching {
        if (!prefs.contains(KEY_USER_STOP_AT)) null
        else StoredUserStop(prefs.getLong(KEY_USER_STOP_AT, 0), prefs.getLong(KEY_USER_STOP_SLEPT, 0),
            prefs.getInt(KEY_USER_STOP_BOOT, -1).takeIf { it >= 0 })
    }.getOrNull()

    fun saveUserStop(stop: StoredUserStop?) {
        commitWithRetry {
            prefs.edit().apply {
                if (stop == null) { remove(KEY_USER_STOP_AT); remove(KEY_USER_STOP_SLEPT); remove(KEY_USER_STOP_BOOT) }
                else { putLong(KEY_USER_STOP_AT, stop.atElapsedMs); putLong(KEY_USER_STOP_SLEPT, stop.sleptMs); putInt(KEY_USER_STOP_BOOT, stop.boot ?: -1) }
            }.commit()
        }
    }

    /** The service waits for a start and records nothing: a restart by the system must not begin a recording. */
    var serviceWaiting: Boolean
        get() = runCatching { prefs.getBoolean(KEY_SERVICE_WAITING, false) }.getOrDefault(false)
        set(value) { if (serviceWaiting != value) commitWithRetry { prefs.edit().putBoolean(KEY_SERVICE_WAITING, value).commit() } }

    companion object {
        /** Attempts for a durable write before it is reported as failed (Issue #31). */
        const val COMMIT_ATTEMPTS = 3

        /** Pure retry loop (unit-tested): true as soon as one write reports success. */
        internal fun commitWithRetry(attempts: Int = COMMIT_ATTEMPTS, write: () -> Boolean): Boolean {
            repeat(attempts.coerceAtLeast(1)) {
                if (runCatching(write).getOrDefault(false)) return true
            }
            return false
        }

        const val FILE = "runtime_prefs"
        private const val KEY_USB_AUTO_START = "usb_auto_start"
        private const val KEY_PERMISSIONS_ASKED = "permissions_asked"
        private const val KEY_USB_STARTED_RUN = "usb_started_run"
        private const val KEY_GNSS_UPLOAD = "gnss_upload_enabled"
        private const val KEY_REMOTE_CHANGES_ALLOWED = "remote_measurement_changes_allowed"
        private const val KEY_USER_STOP_AT = "user_stop_elapsed_ms"
        private const val KEY_USER_STOP_SLEPT = "user_stop_slept_ms"
        private const val KEY_USER_STOP_BOOT = "user_stop_boot"
        private const val KEY_SERVICE_WAITING = "service_waiting"
        /** User decision (S3 instructions §1): GNSS upload is ON by default. */
        const val DEFAULT_GNSS_UPLOAD = true
        /** Provisional default (user decision pending): attach = intent to log. */
        const val DEFAULT_USB_AUTO_START = true
    }
}
