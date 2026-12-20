package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeProbe
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeSelector
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import java.io.IOException

/**
 * S3-B transport plumbing: the CDC data interface bulk pipe of an attached adapter over
 * [UsbDeviceConnection]. Opening requires USB permission (handled by the attach code).
 * Only the interface chosen by [BulkPipeSelector] is claimed; no vendor control requests
 * are issued except the standard CDC SET_CONTROL_LINE_STATE (DTR/RTS on) when
 * [assertDtrRts] is true, which public notes describe hosts doing for this adapter.
 *
 * `bulkTransfer` reports a timeout and a failure both as a negative value, so a negative
 * read is a disconnect only if [stillAttached] says the device is gone.
 */
class AndroidUsbBulkIo private constructor(
    private val connection: UsbDeviceConnection,
    private val dataInterface: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val stillAttached: () -> Boolean,
) : UsbBulkIo {
    @Volatile
    private var closed = false

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        var off = 0
        while (off < bytes.size) {
            val n = connection.bulkTransfer(outEp, bytes, off, bytes.size - off, timeoutMs)
            // A partial write is a failure: the adapter would read the next line as payload.
            if (n <= 0) return -1
            off += n
        }
        return off
    }

    private var fastFailures = 0

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        val t0 = SystemClock.elapsedRealtime()
        val n = connection.bulkTransfer(inEp, buffer, 0, buffer.size, timeoutMs)
        if (n >= 0) { fastFailures = 0; return n }
        if (!stillAttached()) return -1
        // A negative result well before the timeout is an endpoint error, not a timeout.
        val elapsed = SystemClock.elapsedRealtime() - t0
        fastFailures = if (elapsed < timeoutMs / 2) fastFailures + 1 else 0
        return if (fastFailures >= MAX_FAST_FAILURES) -1 else 0
    }

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(dataInterface) } catch (_: RuntimeException) {}
        connection.close()
    }

    companion object {
        private const val CDC_SET_CONTROL_LINE_STATE = 0x22
        private const val CDC_REQUEST_TYPE = 0x21 // host-to-device, class, interface
        private const val DTR_RTS = 0x03
        private const val MAX_FAST_FAILURES = 3

        /** Opens [device]; throws [IOException] if permission, layout or claim fails. */
        fun open(manager: UsbManager, device: UsbDevice, assertDtrRts: Boolean = true): AndroidUsbBulkIo {
            if (!manager.hasPermission(device)) throw IOException("no USB permission")
            val probe = BulkPipeSelector.select(UsbDescriptorMapper.toDescriptor(device))
            val sel = when (probe) {
                is BulkPipeProbe.Found -> probe.selection
                is BulkPipeProbe.Rejected -> throw IOException("no usable bulk pipe: ${probe.reason}")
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
            if (!conn.claimInterface(itf, true)) {
                conn.close()
                throw IOException("claimInterface failed")
            }
            if (assertDtrRts) {
                val comm = (0 until device.interfaceCount).map { device.getInterface(it) }
                    .firstOrNull { it.interfaceClass == UsbInterfaceDescriptor.CLASS_CDC_COMM }
                if (comm != null) {
                    conn.controlTransfer(CDC_REQUEST_TYPE, CDC_SET_CONTROL_LINE_STATE, DTR_RTS, comm.id, null, 0, 1000)
                }
            }
            val name = device.deviceName
            return AndroidUsbBulkIo(conn, itf, inEp, outEp) { manager.deviceList.containsKey(name) }
        }
    }
}
