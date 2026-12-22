package io.github.zawa356.romlogger.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UsbAttachState { NONE, PERMISSION_PENDING, PERMISSION_DENIED, ATTACHED_UNSUPPORTED }

/** Identification by vendor/product ID only. Serial numbers are never read or logged. */
data class UsbDeviceKey(val vendorId: Int, val productId: Int) {
    override fun toString(): String = "%04x:%04x".format(vendorId, productId)
}

/**
 * Handles USB_DEVICE_ATTACHED / DETACHED for the (future) ECU adapter. Owns attach and
 * permission only; the byte transport (S2-A) starts after a granted state.
 *
 * Sprint 1: no adapter is supported, so a device that obtains permission ends in
 * ATTACHED_UNSUPPORTED. No interface is claimed and no bytes are sent to the device.
 * When the app was launched by the attach intent filter and the user accepted the
 * system dialog, permission is already granted and no second request is made.
 */
class UsbAttachHandler(context: Context) {
    private val appContext = context.applicationContext
    private val usbManager: UsbManager? = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _state = MutableStateFlow(UsbAttachState.NONE)
    val state: StateFlow<UsbAttachState> = _state.asStateFlow()
    private val _device = MutableStateFlow<UsbDeviceKey?>(null)
    val device: StateFlow<UsbDeviceKey?> = _device.asStateFlow()

    /** System name of the tracked device; a re-attached adapter gets a new one. Never logged. */
    private var deviceName: String? = null

    private var receiverRegistered = false

    /**
     * USB_DEVICE_DETACHED is only delivered as a broadcast (never to the activity), so it is
     * received at runtime for the lifetime of the process (the handler is a process
     * singleton in AppGraph). System broadcasts reach a NOT_EXPORTED receiver.
     */
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) handleIntent(intent)
        }
    }

    init {
        try {
            ContextCompat.registerReceiver(appContext, detachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: RuntimeException) {
            Log.w(TAG, "detach receiver not registered: ${e.javaClass.simpleName}")
        }
    }
    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val dev = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            onPermissionResult(dev?.let { UsbDeviceKey(it.vendorId, it.productId) }, granted, dev?.deviceName)
        }
    }

    /**
     * Entry point for MainActivity.onCreate/onNewIntent and a detach receiver. Returns true
     * only for a USB_DEVICE_ATTACHED intent whose device is now the tracked adapter and holds
     * permission (the caller may then treat it as an explicit attach event).
     */
    fun handleIntent(intent: Intent?): Boolean {
        when (intent?.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                val dev = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (dev == null) {
                    onNoDevice()
                    return false
                }
                val mgr = usbManager
                if (mgr == null) {
                    onNoDevice()
                    return false
                }
                // An old launch intent replayed after a re-attach (activity recreated) names a device that is gone.
                if (runCatching { mgr.deviceList.containsKey(dev.deviceName) }.getOrDefault(true).not()) return false
                val key = UsbDeviceKey(dev.vendorId, dev.productId)
                onDeviceAttached(key, mgr.hasPermission(dev), dev.deviceName) {
                    requestPermission(mgr, dev)
                }
                return isGrantedCurrent(key)
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val dev = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                onDetached(dev?.let { UsbDeviceKey(it.vendorId, it.productId) }, dev?.deviceName)
            }
            else -> Unit
        }
        return false
    }

    /** True when [key] is the tracked device and it holds permission. */
    internal fun isGrantedCurrent(key: UsbDeviceKey): Boolean = _device.value == key && _state.value.isPermissionGranted()

    /**
     * Process start (e.g. sticky service restart): adopt an adapter that is already
     * attached AND already permitted. Never asks for permission here (no dialog without a
     * user-visible attach). Matches the same IDs as res/xml/usb_device_filter.xml.
     */
    fun scanAttached() {
        val mgr = usbManager ?: return
        val devices = try { mgr.deviceList.values } catch (e: RuntimeException) { return }
        val dev = devices.firstOrNull { UsbDeviceKey(it.vendorId, it.productId) in KNOWN_ADAPTERS && mgr.hasPermission(it) }
            ?: return
        onDeviceAttached(UsbDeviceKey(dev.vendorId, dev.productId), hasPermission = true, name = dev.deviceName) {}
    }

    internal fun onNoDevice() {
        _device.value = null
        deviceName = null
        _state.value = UsbAttachState.NONE
    }

    internal fun onDeviceAttached(key: UsbDeviceKey, hasPermission: Boolean, name: String? = null, request: () -> Unit) {
        // The same attach can arrive twice (onCreate + onNewIntent after a config change):
        // do not show a second permission dialog for a request already in flight.
        if (!hasPermission && _device.value == key && deviceName == name && _state.value == UsbAttachState.PERMISSION_PENDING) return
        // Keep tracking the adapter that already holds permission: a second matching device
        // must not hide the adapter's later detach (only one adapter is used at a time).
        val current = _device.value
        if (current != null && current != key && _state.value.isPermissionGranted()) {
            Log.i(TAG, "ignoring attach of $key while $current is in use")
            return
        }
        _device.value = key
        deviceName = name
        Log.i(TAG, "USB device attached $key")
        if (hasPermission) {
            _state.value = UsbAttachState.ATTACHED_UNSUPPORTED
            return
        }
        _state.value = UsbAttachState.PERMISSION_PENDING
        try {
            request()
        } catch (e: RuntimeException) {
            Log.w(TAG, "USB permission request failed: ${e.javaClass.simpleName}")
            _state.value = UsbAttachState.PERMISSION_DENIED
        }
    }

    internal fun onPermissionResult(key: UsbDeviceKey?, granted: Boolean, name: String? = null) {
        val current = _device.value
        // Ignore stale answers for a device that is no longer the current one.
        if (current == null || (key != null && key != current) || isOlderDevice(name)) return
        if (_state.value != UsbAttachState.PERMISSION_PENDING) return
        _state.value = if (granted) UsbAttachState.ATTACHED_UNSUPPORTED else UsbAttachState.PERMISSION_DENIED
        Log.i(TAG, "USB permission ${if (granted) "granted" else "denied"} for $current")
    }

    /**
     * [key] null = unknown device (treated as ours). A detach of another USB device (e.g. a
     * charger hub port or a different peripheral) leaves the adapter state untouched,
     * and so does a detach that arrives after the adapter is already back under a new name (a glitch
     * of a fraction of a second, e.g. while the engine is cranked).
     */
    internal fun onDetached(key: UsbDeviceKey? = null, name: String? = null) {
        val current = _device.value
        if (key != null && current != null && key != current || isOlderDevice(name)) return
        _device.value = null
        deviceName = null
        _state.value = UsbAttachState.NONE
    }

    /** [name] belongs to an earlier attachment, not to the tracked one (unknown names: false). */
    private fun isOlderDevice(name: String?): Boolean = name != null && deviceName != null && name != deviceName

    private fun requestPermission(mgr: UsbManager, dev: UsbDevice) {
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(appContext, permissionReceiver, IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        mgr.requestPermission(dev, permissionPendingIntent(appContext))
    }

    /** Unregisters the permission receiver (call from the owner's onDestroy). */
    fun close() {
        if (receiverRegistered) {
            try { appContext.unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
            receiverRegistered = false
        }
    }

    companion object {
        private const val TAG = "UsbAttachHandler"
        const val ACTION_USB_PERMISSION = "io.github.zawa356.romlogger.USB_PERMISSION"

        /** Keep in sync with res/xml/usb_device_filter.xml. */
        val KNOWN_ADAPTERS = setOf(UsbDeviceKey(0x0403, 0xcc4d), UsbDeviceKey(0x0403, 0x6001))

        /**
         * The system fills EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED into this intent, so it
         * must be FLAG_MUTABLE on API 31+; the explicit package keeps it safe (API 34 forbids
         * mutable implicit PendingIntents).
         */
        internal fun pendingIntentFlags(sdkInt: Int = Build.VERSION.SDK_INT): Int =
            if (sdkInt >= Build.VERSION_CODES.S) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT

        internal fun permissionIntent(context: Context): Intent =
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)

        internal fun permissionPendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(context, 0, permissionIntent(context), pendingIntentFlags())
    }
}
