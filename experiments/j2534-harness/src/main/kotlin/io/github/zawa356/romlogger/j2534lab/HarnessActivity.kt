package io.github.zawa356.romlogger.j2534lab

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import io.github.zawa356.romlogger.j2534lab.bt.BtModes
import io.github.zawa356.romlogger.j2534lab.usb.HarnessUsbBulkIo
import io.github.zawa356.romlogger.j2534lab.usb.toDescriptor

/**
 * J2534 lab harness (Issue #50, research only; separate applicationId, not the product).
 *
 *   adb shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode synthetic
 *   ... --es mode enumerate     UsbManager.deviceList only (no permission request, no open)
 *   ... --es mode adapter       only if this app already has USB permission; no WriteMsgs
 *   ... --es mode can-adapter   same condition; CAN channels on an adapter without a vehicle, no transmit
 *   ... --es mode grant         asks the USB permission dialog (owner present only)
 *   ... --es mode bt-list|bt-connect|bt-grant   Bluetooth adapters, see [BtModes] (ATI/AT@1 only)
 *   ... --es mode elm-read --ei index N --ez vehicle_ok true   generic OBD-II reads on a vehicle, only
 *                               with the owner's explicit vehicle_ok; see [BtModes]
 *
 * Every result is one JSON object per line on logcat tag J2534LAB and on screen; the last
 * line of a run has "type":"summary". Optional `--es run <id>` adds "run":"<id>" to each line. Modes run on a worker thread, one at a time.
 */
class HarnessActivity : Activity() {
    private lateinit var text: TextView
    private val shown = StringBuilder()
    private var receiverRegistered = false

    @Volatile
    private var busy = false

    /** Caller-chosen tag (--es run <id>) copied into every JSON line so a script can pick its run. */
    @Volatile
    private var runTag: String? = null

    private val btModes = BtModes(this, ::emit)

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            emit(Json.obj("type" to "summary", "mode" to "grant", "result" to if (granted) "GRANTED" else "DENIED"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 12f; setTextIsSelectable(true) }
        setContentView(ScrollView(this).apply { addView(text) })
        start(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        start(intent)
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
            receiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        btModes.onPermissionsResult(requestCode)
    }

    private fun start(intent: Intent?) {
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_SYNTHETIC
        runTag = intent?.getStringExtra(EXTRA_RUN)?.filter { it.isLetterOrDigit() || it == '-' || it == '_' }?.take(40)
        if (busy) { emit(Json.obj("type" to "summary", "mode" to mode, "result" to "BUSY")); return }
        busy = true
        emit(Json.obj("type" to "start", "mode" to mode, "sdk" to Build.VERSION.SDK_INT, "vm" to (System.getProperty("java.vm.name") ?: "?"),
            "vm_version" to (System.getProperty("java.vm.version") ?: "?")))
        Thread({
            try {
                when (mode) {
                    MODE_SYNTHETIC -> runSynthetic()
                    MODE_ENUMERATE -> runEnumerate()
                    MODE_ADAPTER -> runAdapter()
                    MODE_CAN_ADAPTER -> runCanAdapter()
                    MODE_GRANT -> runOnUiThread { requestGrant() }
                    else -> if (!btModes.handle(mode, intent)) emit(Json.obj("type" to "summary", "mode" to mode, "result" to "UNKNOWN_MODE",
                        "modes" to listOf(MODE_SYNTHETIC, MODE_ENUMERATE, MODE_ADAPTER, MODE_CAN_ADAPTER, MODE_GRANT) + BtModes.MODES))
                }
            } catch (e: Throwable) {
                emit(Json.obj("type" to "summary", "mode" to mode, "result" to "CRASH", "error" to "${e.javaClass.name}: ${e.message}"))
            } finally {
                busy = false
            }
        }, "j2534lab-$mode").start()
    }

    private fun runSynthetic() {
        val vm = "${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")} (API ${Build.VERSION.SDK_INT})"
        val r = SyntheticSuite(vm).run { emit(it.toJson()) }
        emit(r.summaryJson())
    }

    private fun usbManager(): UsbManager? = getSystemService(Context.USB_SERVICE) as? UsbManager

    private fun runEnumerate() {
        val m = usbManager()
        if (m == null) { emit(Json.obj("type" to "summary", "mode" to "enumerate", "result" to "NO_USB_HOST_SERVICE")); return }
        val devices = m.deviceList.values.map { EnumeratedDevice(it.toDescriptor(), m.hasPermission(it)) }
        EnumerateReport.lines(devices).forEach(::emit)
    }

    private fun findOpenPort(m: UsbManager): UsbDevice? = m.deviceList.values.firstOrNull {
        it.vendorId == EnumerateReport.OPENPORT_VID && it.productId == EnumerateReport.OPENPORT_PID
    }

    private fun runAdapter() {
        val m = usbManager()
        val device = m?.let(::findOpenPort)
        if (m == null || device == null) {
            emit(Json.obj("type" to "summary", "mode" to "adapter", "result" to "NO_DEVICE"))
            return
        }
        // hasPermission is checked here and again inside HarnessUsbBulkIo.open; never requested.
        val probe = AdapterProbe(m.hasPermission(device), UsbBulkIoFactory { HarnessUsbBulkIo.open(m, device) }, SystemClock)
        emit(probe.run().toJson())
    }

    private fun runCanAdapter() {
        val m = usbManager()
        val device = m?.let(::findOpenPort)
        if (m == null || device == null) {
            emit(Json.obj("type" to "summary", "mode" to MODE_CAN_ADAPTER, "result" to "NO_DEVICE"))
            return
        }
        // Same permission rule as runAdapter: checked, never requested.
        val probe = CanAdapterProbe(m.hasPermission(device), UsbBulkIoFactory { HarnessUsbBulkIo.open(m, device) }, SystemClock)
        val r = probe.run { emit(it.toJson()) }
        emit(r.summaryJson())
    }

    private fun requestGrant() {
        val m = usbManager()
        val device = m?.let(::findOpenPort)
        if (m == null || device == null) { emit(Json.obj("type" to "summary", "mode" to "grant", "result" to "NO_DEVICE")); return }
        if (m.hasPermission(device)) { emit(Json.obj("type" to "summary", "mode" to "grant", "result" to "ALREADY_GRANTED")); return }
        if (!receiverRegistered) {
            val filter = IntentFilter(ACTION_PERMISSION)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(permissionReceiver, filter)
            receiverRegistered = true
        }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getBroadcast(this, 1, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
        emit(Json.obj("type" to "info", "mode" to "grant", "detail" to "USB permission dialog shown; waiting for the owner"))
        m.requestPermission(device, pi)
    }

    private fun emit(raw: String) {
        val tag = runTag
        val line = if (tag != null && raw.startsWith("{")) "{\"run\":\"$tag\"," + raw.substring(1) else raw
        Log.i(TAG, line)
        runOnUiThread {
            shown.append(line).append('\n')
            text.text = shown
        }
    }

    companion object {
        const val TAG = "J2534LAB"
        const val EXTRA_MODE = "mode"
        const val EXTRA_RUN = "run"
        const val MODE_SYNTHETIC = "synthetic"
        const val MODE_ENUMERATE = "enumerate"
        const val MODE_ADAPTER = "adapter"
        const val MODE_CAN_ADAPTER = CanAdapterProbe.MODE
        const val MODE_GRANT = "grant"
        private const val ACTION_PERMISSION = "io.github.zawa356.romlogger.j2534lab.USB_PERMISSION"
    }
}
