package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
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
            if (n <= 0) return if (off > 0) off else -1
            off += n
        }
        return off
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        val n = connection.bulkTransfer(inEp, buffer, 0, buffer.size, timeoutMs)
        if (n >= 0) return n
        return if (stillAttached()) 0 else -1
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

        /** Opens [device]; throws [IOException] if permission, layout or claim fails. */
        fun open(manager: UsbManager, device: UsbDevice, assertDtrRts: Boolean = true): AndroidUsbBulkIo {
            if (!manager.hasPermission(device)) throw IOException("no USB permission")
            val probe = BulkPipeSelector.select(UsbDescriptorMapper.toDescriptor(device))
            val sel = (probe as? BulkPipeProbe.Found)?.selection
                ?: throw IOException("no usable bulk pipe: ${(probe as BulkPipeProbe.Rejected).reason}")
            val itf = (0 until device.interfaceCount).map { device.getInterface(it) }.first { it.id == sel.interfaceId }
            val eps = (0 until itf.endpointCount).map { itf.getEndpoint(it) }
            val inEp = eps.first { it.address == sel.inEndpoint.address }
            val outEp = eps.first { it.address == sel.outEndpoint.address }
            check(inEp.direction == UsbConstants.USB_DIR_IN && outEp.direction == UsbConstants.USB_DIR_OUT)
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
