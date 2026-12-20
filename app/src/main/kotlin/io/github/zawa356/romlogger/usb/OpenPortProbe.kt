package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortChannelPolicy
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import java.io.IOException

/**
 * Bench probe for S3-A (adapter NOT connected to a vehicle). Blocking: call off the main
 * thread. Steps, each stopping on failure:
 * 1. identify: `ati`, `atr 16` (pin 16 voltage), `ata`.
 * 2. if [openChannel] and pin 16 shows no vehicle: open ISO 9141 K-line 4800 with a
 *    pass-all filter, then release it (`atc3`, `ata`). No SSM request is ever sent.
 *
 * The result holds firmware text, pin 16 mV and the USB layout only (no serial number).
 */
object OpenPortProbe {
    private const val TAG = "OpenPortProbe"

    data class Result(
        val layout: String,
        val firmware: String?,
        val batteryMillivolts: Int?,
        val channelOpenedAndReleased: Boolean,
        val error: String?,
    )

    fun run(manager: UsbManager, device: UsbDevice, openChannel: Boolean): Result {
        val layout = UsbDescriptorMapper.toDescriptor(device).layoutSummary()
        if (UsbAdapterCatalog.classify(device.vendorId, device.productId) != VehicleAdapterKind.OPENPORT2) {
            return Result(layout, null, null, false, "not an OpenPort 2.0 VID/PID").also { log(it) }
        }
        val io = try {
            AndroidUsbBulkIo.open(manager, device)
        } catch (e: IOException) {
            return Result(layout, null, null, false, "open: ${e.message}").also { log(it) }
        }
        val session = OpenPortSession(io, SystemClock)
        return try {
            val id = session.identify()
            var opened = false
            var err: String? = null
            if (openChannel) {
                try {
                    session.openSsmTransport(OpenPortChannelPolicy.ADAPTER_ONLY)
                    opened = true
                } catch (e: IOException) {
                    err = "channel: ${e.message}"
                }
            }
            Result(layout, id.firmware, id.batteryMillivolts, opened, err)
        } catch (e: IOException) {
            Result(layout, session.identity?.firmware, session.identity?.batteryMillivolts, false, "identify: ${e.message}")
        } finally {
            session.close()
        }.also { log(it) }
    }

    private fun log(r: Result) = Log.i(TAG, r.toString())
}
