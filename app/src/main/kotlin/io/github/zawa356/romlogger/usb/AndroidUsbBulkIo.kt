package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.SystemClock
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeProbe
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeSelector
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor
import io.github.zawa356.romlogger.core.vehicle.openport.PendingBulkPipe
import io.github.zawa356.romlogger.core.vehicle.openport.PendingBulkReader
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * S3-B transport plumbing: the CDC data interface bulk pipe of an attached adapter over
 * [UsbDeviceConnection]. Opening requires USB permission (handled by the attach code).
 * Only the interface chosen by [BulkPipeSelector] is claimed; no vendor control requests
 * are issued except the standard CDC SET_CONTROL_LINE_STATE (DTR/RTS on) when
 * [assertDtrRts] is true, which public notes describe hosts doing for this adapter.
 *
 * Reading uses one [UsbRequest] of a single packet that stays queued across timeouts
 * ([PendingBulkReader]): `bulkTransfer` drops what it already received when it times out. One
 * packet per request, because a larger request completes only at a short packet and would hold
 * back a full one.
 */
class AndroidUsbBulkIo private constructor(
    private val connection: UsbDeviceConnection,
    private val dataInterface: UsbInterface,
    private val inPipe: RequestPipe,
    private val outEp: UsbEndpoint,
    stillAttached: () -> Boolean,
) : UsbBulkIo {
    private val reader = PendingBulkReader(inPipe, SystemMonotonicClock, stillAttached)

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

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int =
        if (closed) -1 else reader.read(buffer, timeoutMs)

    override fun close() {
        if (closed) return
        closed = true
        inPipe.close()
        try { connection.releaseInterface(dataInterface) } catch (_: RuntimeException) {}
        connection.close()
    }

    /** The bulk IN [UsbRequest]; the only request queued on this connection. */
    private class RequestPipe(private val connection: UsbDeviceConnection, private val endpoint: UsbEndpoint) : PendingBulkPipe {
        private val request = UsbRequest()
        private val packet = ByteBuffer.allocateDirect(endpoint.maxPacketSize)
        private var queued = false

        fun initialize(): Boolean = request.initialize(connection, endpoint)

        override fun queue(): Boolean {
            packet.clear()
            queued = request.queue(packet)
            return queued
        }

        override fun await(timeoutMs: Int): ByteArray? {
            // null without an exception: the wait ended early or failed; the request is still queued.
            val done = try { connection.requestWait(timeoutMs.toLong()) } catch (_: TimeoutException) { null }
            if (done == null) return null
            check(done === request) { "unexpected USB request" }
            queued = false
            packet.flip()
            return ByteArray(packet.remaining()).also { packet.get(it) }
        }

        override fun close() {
            if (queued) {
                // Take the request back before its buffer goes away; a detached device may not return it.
                request.cancel()
                try { connection.requestWait(CANCEL_WAIT_MS) } catch (_: TimeoutException) {} catch (_: RuntimeException) {}
            }
            request.close()
        }
    }

    private object SystemMonotonicClock : Clock {
        override fun nowMs(): Long = SystemClock.elapsedRealtime()
    }

    companion object {
        private const val CDC_SET_CONTROL_LINE_STATE = 0x22
        private const val CDC_REQUEST_TYPE = 0x21 // host-to-device, class, interface
        private const val DTR_RTS = 0x03
        private const val CANCEL_WAIT_MS = 100L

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
            val inPipe = RequestPipe(conn, inEp)
            if (!inPipe.initialize()) {
                inPipe.close()
                conn.releaseInterface(itf)
                conn.close()
                throw IOException("bulk IN request failed")
            }
            if (assertDtrRts) {
                val comm = (0 until device.interfaceCount).map { device.getInterface(it) }
                    .firstOrNull { it.interfaceClass == UsbInterfaceDescriptor.CLASS_CDC_COMM }
                if (comm != null) {
                    conn.controlTransfer(CDC_REQUEST_TYPE, CDC_SET_CONTROL_LINE_STATE, DTR_RTS, comm.id, null, 0, 1000)
                }
            }
            val name = device.deviceName
            return AndroidUsbBulkIo(conn, itf, inPipe, outEp) { manager.deviceList.containsKey(name) }
        }
    }
}
