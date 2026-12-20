package io.github.zawa356.romlogger.debug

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
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.usb.OpenPortProbe

/**
 * DEBUG-ONLY bench probe for S3-A (adapter NOT connected to a vehicle).
 *
 *   adb shell am start -n io.github.zawa356.romlogger/.debug.OpenPortProbeActivity
 *   adb shell am start -n io.github.zawa356.romlogger/.debug.OpenPortProbeActivity --ez open_channel true
 *
 * Finds the attached 0403:CC4D, asks for USB permission if needed, then runs
 * [OpenPortProbe] off the main thread: `ati`, `atr 16`, `ata`, and with open_channel=true
 * also `ato3`/`atf3`/`atc3`/`ata` (refused when pin 16 > 3,000 mV). No SSM request is sent.
 * Output (screen and logcat tag OpenPortProbe): VID:PID/endpoint layout, firmware text,
 * pin 16 mV, channel result. Serial numbers are never read.
 */
class OpenPortProbeActivity : Activity() {
    private lateinit var text: TextView
    private var receiverRegistered = false
    private var openChannel = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) findDevice()?.let { startProbe(it) } else show("USB permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply { setPadding(32, 32, 32, 32); textSize = 14f }
        setContentView(ScrollView(this).apply { addView(text) })
        openChannel = intent?.getBooleanExtra(EXTRA_OPEN_CHANNEL, false) == true
        val manager = getSystemService(Context.USB_SERVICE) as? UsbManager
        if (manager == null) { show("no USB host service"); return }
        val device = findDevice()
        if (device == null) {
            show(STATUS_NO_DEVICE)
            return
        }
        if (manager.hasPermission(device)) {
            startProbe(device)
        } else {
            show("requesting USB permission for %04x:%04x".format(device.vendorId, device.productId))
            ContextCompat.registerReceiver(this, permissionReceiver, IntentFilter(ACTION_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
            val pi = PendingIntent.getBroadcast(this, 1, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
            manager.requestPermission(device, pi)
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun findDevice(): UsbDevice? {
        val manager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        return manager.deviceList.values.firstOrNull {
            UsbAdapterCatalog.classify(it.vendorId, it.productId) == VehicleAdapterKind.OPENPORT2
        }
    }

    private fun startProbe(device: UsbDevice) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        show("probing (open_channel=$openChannel)…")
        Thread({
            val r = OpenPortProbe.run(manager, device, openChannel)
            val lines = buildString {
                appendLine("layout: ${r.layout}")
                appendLine("firmware: ${r.firmware ?: "-"}")
                appendLine("pin16_mV: ${r.batteryMillivolts ?: "-"}")
                appendLine("open_channel: $openChannel")
                appendLine("channel_opened_and_released: ${r.channelOpenedAndReleased}")
                appendLine("error: ${r.error ?: "-"}")
                appendLine("close: ${r.close}")
                appendLine("close_confirmed: ${r.closeConfirmed}")
                appendLine("out_of_sync: ${r.outOfSync}")
                appendLine("failed_step: ${r.failedStep ?: "-"}")
                appendLine("discarded_bytes: ${r.discardedBytes}")
                appendLine("reply_numbers_echoed: ${r.replyNumbersEchoed}")
                appendLine("stale_replies_dropped: ${r.staleRepliesDropped}")
                appendLine("unmatched_replies (${r.unmatchedReplies.size}):")
                r.unmatchedReplies.forEachIndexed { i, u -> appendLine("  [$i] $u") }
                append("result: ${if (r.error == null) "PASS" else "STOPPED"}")
            }
            runOnUiThread { show(lines) }
        }, "openport-probe").start()
    }

    private fun show(s: String) {
        text.text = s
        Log.i(TAG, s.replace('\n', ' '))
    }

    companion object {
        private const val TAG = "OpenPortProbe"
        const val EXTRA_OPEN_CHANNEL = "open_channel"
        const val STATUS_NO_DEVICE = "no OpenPort 2.0 (0403:cc4d) attached"
        private const val ACTION_PERMISSION = "io.github.zawa356.romlogger.debug.OPENPORT_PROBE_PERMISSION"
    }
}
