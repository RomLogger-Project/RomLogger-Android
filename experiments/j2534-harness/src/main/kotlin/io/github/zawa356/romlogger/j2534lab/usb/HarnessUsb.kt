package io.github.zawa356.romlogger.j2534lab.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeProbe
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeSelector
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbDeviceDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbEndpointDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import java.io.IOException

/**
 * Copies VID/PID and the interface/endpoint layout of a [UsbDevice] (same fields as the
 * product's UsbDescriptorMapper). Never reads serial number, manufacturer or product strings.
 */
internal fun UsbDevice.toDescriptor(): UsbDeviceDescriptor = UsbDeviceDescriptor(
    vendorId = vendorId,
    productId = productId,
    interfaces = (0 until interfaceCount).map { i ->
        val itf = getInterface(i)
        UsbInterfaceDescriptor(
            id = itf.id,
            interfaceClass = itf.interfaceClass,
            interfaceSubclass = itf.interfaceSubclass,
            endpoints = (0 until itf.endpointCount).map { e ->
                val ep = itf.getEndpoint(e)
                UsbEndpointDescriptor(ep.address, ep.type, ep.maxPacketSize)
            },
        )
    },
)

/**
 * Harness-own [UsbBulkIo] over [UsbDeviceConnection], modelled on the product's
 * AndroidUsbBulkIo (which lives in :app and is not reused, so the product stays untouched).
 * Differences on purpose:
 * - claimInterface(force = true), like the product: devices such as the XREAL Beam Pro bind the
 *   kernel cdc_acm driver to the OpenPort (/dev/ttyACM0), and a non-forced claim then always
 *   fails. A forced claim also takes the interface from another app, so do NOT run the
 *   adapter mode while the product app is using the same device (force-stop it first).
 * - Each failure names its stage (openDevice, claimInterface, ...) in the IOException message.
 * - Only called when UsbManager.hasPermission is already true; never requests permission.
 * Like the product, it sends the standard CDC SET_CONTROL_LINE_STATE (DTR/RTS) once.
 */
internal class HarnessUsbBulkIo private constructor(
    private val connection: UsbDeviceConnection,
    private val dataInterface: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val stillAttached: () -> Boolean,
) : UsbBulkIo {
    @Volatile
    private var closed = false
    private var fastFailures = 0

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        var off = 0
        while (off < bytes.size) {
            val n = connection.bulkTransfer(outEp, bytes, off, bytes.size - off, timeoutMs)
            if (n <= 0) return -1 // a partial write would desynchronise the adapter
            off += n
        }
        return off
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        val t0 = SystemClock.elapsedRealtime()
        val n = connection.bulkTransfer(inEp, buffer, 0, buffer.size, timeoutMs)
        if (n >= 0) { fastFailures = 0; return n }
        if (!stillAttached()) return -1
        // bulkTransfer reports timeout and failure both as negative: fast negatives are errors.
        val elapsed = SystemClock.elapsedRealtime() - t0
        fastFailures = if (elapsed < timeoutMs / 2) fastFailures + 1 else 0
        return if (fastFailures >= 3) -1 else 0
    }

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(dataInterface) } catch (_: RuntimeException) {}
        connection.close()
    }

    companion object {
        private const val CDC_SET_CONTROL_LINE_STATE = 0x22
        private const val CDC_REQUEST_TYPE = 0x21
        private const val DTR_RTS = 0x03

        fun open(manager: UsbManager, device: UsbDevice): HarnessUsbBulkIo {
            if (!manager.hasPermission(device)) throw IOException("no USB permission")
            val sel = when (val p = BulkPipeSelector.select(device.toDescriptor())) {
                is BulkPipeProbe.Found -> p.selection
                is BulkPipeProbe.Rejected -> throw IOException("no usable bulk pipe: ${p.reason}")
            }
            val itf = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { it.id == sel.interfaceId }
                ?: throw IOException("selected interface missing")
            val eps = (0 until itf.endpointCount).map { itf.getEndpoint(it) }
            val inEp = eps.firstOrNull { it.address == sel.inEndpoint.address } ?: throw IOException("bulk IN missing")
            val outEp = eps.firstOrNull { it.address == sel.outEndpoint.address } ?: throw IOException("bulk OUT missing")
            if (inEp.direction != UsbConstants.USB_DIR_IN || outEp.direction != UsbConstants.USB_DIR_OUT) {
                throw IOException("unexpected endpoint directions")
            }
            val conn = manager.openDevice(device) ?: throw IOException("openDevice failed")
            // Forced: see the class KDoc (kernel cdc_acm; never while the product uses the device).
            if (!conn.claimInterface(itf, true)) {
                conn.close()
                throw IOException("claimInterface failed (forced)")
            }
            val comm = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbInterfaceDescriptor.CLASS_CDC_COMM }
            if (comm != null) conn.controlTransfer(CDC_REQUEST_TYPE, CDC_SET_CONTROL_LINE_STATE, DTR_RTS, comm.id, null, 0, 1000)
            val name = device.deviceName
            return HarnessUsbBulkIo(conn, itf, inEp, outEp) { manager.deviceList.containsKey(name) }
        }
    }
}
