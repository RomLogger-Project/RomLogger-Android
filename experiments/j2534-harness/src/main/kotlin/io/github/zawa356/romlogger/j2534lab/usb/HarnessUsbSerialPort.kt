package io.github.zawa356.romlogger.j2534lab.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.CdcAcmLink
import io.github.zawa356.romlogger.j2534.stream.FtdiLink
import io.github.zawa356.romlogger.j2534.stream.UsbSerialLink
import io.github.zawa356.romlogger.j2534.stream.UsbSerialPort
import io.github.zawa356.romlogger.j2534lab.EnumerateReport
import java.io.IOException

/**
 * [UsbSerialPort] over UsbDeviceConnection for ELM327 USB cables. Requires an existing USB
 * permission and never asks for one. No harness mode uses it yet (links.md).
 */
internal class HarnessUsbSerialPort private constructor(
    private val connection: UsbDeviceConnection,
    private val dataInterface: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val stillAttached: () -> Boolean,
) : UsbSerialPort {
    /** Held during every transfer, so that [close] never frees the connection under one. */
    private val io = Any()

    @Volatile
    private var closed = false
    private var released = false
    private var fastFailures = 0

    override val inPacketSize: Int = inEp.maxPacketSize

    override fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, timeoutMs: Int): Int = synchronized(io) {
        if (closed) -1 else connection.controlTransfer(requestType, request, value, index, data, data.size, timeoutMs)
    }

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int = synchronized(io) {
        var off = 0
        while (off < bytes.size) {
            val n = if (closed) -1 else connection.bulkTransfer(outEp, bytes, off, bytes.size - off, timeoutMs)
            if (n <= 0) return -1
            off += n
        }
        off
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = synchronized(io) {
        if (closed) return -1
        val wait = maxOf(1, timeoutMs) // 0 would wait forever
        val t0 = SystemClock.elapsedRealtime()
        val n = connection.bulkTransfer(inEp, buffer, 0, buffer.size, wait)
        if (n >= 0) { fastFailures = 0; return n }
        if (!stillAttached()) return -1
        // Timeout and failure are both negative; repeated immediate ones are failures.
        // Very short waits cannot be told apart, so only an unplugged device ends those.
        val fast = wait >= 20 && SystemClock.elapsedRealtime() - t0 < wait / 2
        fastFailures = if (fast) fastFailures + 1 else 0
        if (fastFailures >= 3) -1 else 0
    }

    override fun close() {
        closed = true // ends a running write between two transfers
        synchronized(io) { // waits for at most one transfer
            if (released) return
            released = true
            try { connection.releaseInterface(dataInterface) } catch (_: RuntimeException) {}
            connection.close()
        }
    }

    companion object {
        /** Opens [device] as CDC-ACM or a supported FTDI cable; anything else is an [IOException]. */
        fun openLink(manager: UsbManager, device: UsbDevice, baud: Int = UsbSerialLink.DEFAULT_BAUD): ByteStreamLink {
            // The OpenPort also shows a CDC-ACM layout but is not a serial cable.
            if (device.vendorId == EnumerateReport.OPENPORT_VID && device.productId == EnumerateReport.OPENPORT_PID) {
                throw IOException("the OpenPort is not a serial cable")
            }
            if (!manager.hasPermission(device)) throw IOException("no USB permission")
            val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
            if (FtdiLink.supports(device.vendorId, device.productId)) {
                val itf = interfaces.firstOrNull() ?: throw IOException("no USB interface")
                return FtdiLink.open(open(manager, device, itf), baud)
            }
            val comm = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == ACM_SUBCLASS }
            val data = interfaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            if (comm == null || data == null) throw IOException("neither CDC-ACM nor a supported FTDI cable")
            return CdcAcmLink.open(open(manager, device, data), comm.id, baud)
        }

        private const val ACM_SUBCLASS = 2

        private fun open(manager: UsbManager, device: UsbDevice, itf: UsbInterface): HarnessUsbSerialPort {
            val bulk = (0 until itf.endpointCount).map { itf.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val inEp = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: throw IOException("bulk IN missing")
            val outEp = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: throw IOException("bulk OUT missing")
            val conn = manager.openDevice(device) ?: throw IOException("openDevice failed")
            // Forced, because a kernel serial driver may hold the interface (see HarnessUsbBulkIo).
            if (!conn.claimInterface(itf, true)) {
                conn.close()
                throw IOException("claimInterface failed (forced)")
            }
            val name = device.deviceName
            return HarnessUsbSerialPort(conn, itf, inEp, outEp) { manager.deviceList.containsKey(name) }
        }
    }
}
