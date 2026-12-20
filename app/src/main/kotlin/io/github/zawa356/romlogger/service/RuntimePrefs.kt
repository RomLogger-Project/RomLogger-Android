package io.github.zawa356.romlogger.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-local runtime preferences (not part of AppSettings: they are never sent to or
 * changed by the Server, and they do not affect what is acquired).
 */
class RuntimePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val _usbAutoStart = MutableStateFlow(prefs.getBoolean(KEY_USB_AUTO_START, DEFAULT_USB_AUTO_START))

    /** Start measuring when the ECU adapter is attached and USB permission is granted. */
    val usbAutoStart: StateFlow<Boolean> = _usbAutoStart.asStateFlow()

    fun setUsbAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USB_AUTO_START, enabled).apply()
        _usbAutoStart.value = enabled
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

    companion object {
        const val FILE = "runtime_prefs"
        private const val KEY_USB_AUTO_START = "usb_auto_start"
        private const val KEY_PERMISSIONS_ASKED = "permissions_asked"
        private const val KEY_USB_STARTED_RUN = "usb_started_run"
        /** Provisional default (user decision pending): attach = intent to log. */
        const val DEFAULT_USB_AUTO_START = true
    }
}
