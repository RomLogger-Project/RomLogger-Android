package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession

/**
 * Bench probe for S3-A (adapter NOT connected to a vehicle). Blocking: call off the main
 * thread. Steps, each stopping on failure:
 * 1. identify: `ati`, `atr 16` (pin 16 voltage), `ata`.
 * 2. if [openChannel] and pin 16 shows no vehicle: open ISO 9141 K-line 4800 with a
 *    pass-all filter, then release it (`atc3`, `ata`). No SSM request is ever sent.
 *
 * The result holds firmware text, pin 16 mV and the USB layout only (no serial number).
 * Launched only from the debug-build OpenPortProbeActivity (app/src/debug).
 */
object OpenPortProbe {
    private const val TAG = "OpenPortProbe"

    data class Result(
        val layout: String,
        val firmware: String?,
        val batteryMillivolts: Int?,
        /** The channel opened AND the adapter acknowledged both `atc3` and `ata` at close. */
        val channelOpenedAndReleased: Boolean,
        val error: String?,
        /** Step that failed, e.g. "identify:ata" (null on success). */
        val failedStep: String? = null,
        /** Last unmatched adapter replies (ASCII, <= 64 chars each, <= 16 entries). */
        val unmatchedReplies: List<String> = emptyList(),
        val discardedBytes: Long = 0,
        /** The adapter echoed command numbers in its replies (false on firmware 1.15.4340). */
        val replyNumbersEchoed: Boolean = false,
        val staleRepliesDropped: Int = 0,
        /** How close ended, e.g. "atc3=ACKED ata=ACKED"; "-" when the session never started. */
        val close: String = "-",
        /** True when `ata` (and `atc3` if a channel was open) was acknowledged. */
        val closeConfirmed: Boolean = false,
        /** A command went unanswered; later replies could not be trusted. */
        val outOfSync: Boolean = false,
    )

    fun run(manager: UsbManager, device: UsbDevice, openChannel: Boolean): Result {
        val layout = UsbDescriptorMapper.toDescriptor(device).layoutSummary()
        if (UsbAdapterCatalog.classify(device.vendorId, device.productId) != VehicleAdapterKind.OPENPORT2) {
            return Result(layout, null, null, false, "not an OpenPort 2.0 VID/PID").also { log(it) }
        }
        val io = try {
            AndroidUsbBulkIo.open(manager, device)
        } catch (e: Exception) {
            return Result(layout, null, null, false, "open: ${e.message}").also { log(it) }
        }
        val session = OpenPortSession(io, SystemClock)
        var opened = false
        var err: String? = null
        try {
            session.identify()
            if (openChannel) {
                try {
                    session.openSsmTransport()
                    opened = true
                } catch (e: Exception) {
                    err = "channel: ${e.message}"
                }
            }
        } catch (e: Exception) {
            err = "identify: ${e.message}"
        }
        // Snapshot before close(): atc3/ata replies are not diagnostic (a failed identify already sent its ata).
        val diag = session.diagnostics()
        session.close()
        val report = session.closeReport
        val closeConfirmed = report?.confirmed == true
        if (err == null && !closeConfirmed) err = "close: not confirmed (${report?.summary() ?: "no report"})"
        return Result(
            layout = layout,
            firmware = session.partialFirmware,
            batteryMillivolts = session.partialBatteryMillivolts,
            channelOpenedAndReleased = opened && closeConfirmed,
            error = err,
            failedStep = diag.failedStep,
            unmatchedReplies = diag.recentUnmatched,
            discardedBytes = diag.discardedBytes,
            replyNumbersEchoed = diag.adapterNumbersReplies,
            staleRepliesDropped = diag.staleRepliesDropped,
            close = report?.summary() ?: "-",
            closeConfirmed = closeConfirmed,
            outOfSync = diag.outOfSync,
        ).also { log(it) }
    }

    private fun log(r: Result) = Log.i(TAG, r.toString())
}
