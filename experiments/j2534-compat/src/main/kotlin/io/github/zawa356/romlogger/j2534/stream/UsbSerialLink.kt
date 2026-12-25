package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** An opened and claimed USB serial interface, reduced to what the chip protocols need. */
interface UsbSerialPort : AutoCloseable {
    /** wMaxPacketSize of the bulk IN endpoint. */
    val inPacketSize: Int

    /** Host-to-device control transfer; negative on failure. */
    fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, timeoutMs: Int): Int

    /** Writes all of [bytes] or returns a negative number. */
    fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int

    /** Bytes stored in [buffer], 0 when nothing arrived in time, negative when the device is gone. */
    fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int

    /** Idempotent, any thread; may wait for a transfer in progress to end. */
    override fun close()
}

/**
 * Common part of the USB serial links. Reads whole USB packets into an own buffer (a smaller
 * caller buffer would make the host controller drop bytes) and hands them out piecewise.
 * Transfers are cut into slices so that [close] ends a blocked [read] within [SLICE_MS].
 */
abstract class UsbSerialLink protected constructor(
    override val kind: String,
    protected val port: UsbSerialPort,
) : ByteStreamLink {
    private val raw = ByteArray(port.inPacketSize.also { require(it > 0) { "packet size" } } * 16)
    private var from = 0
    private var to = 0

    @Volatile
    private var closed = false

    @Volatile
    private var broken: String? = null

    /** Compacts [length] received bytes at the start of [packet] to payload only; returns its size. */
    @Throws(IOException::class)
    protected open fun payload(packet: ByteArray, length: Int): Int = length

    protected fun control(what: String, requestType: Int, request: Int, value: Int, index: Int, data: ByteArray = ByteArray(0)) {
        if (port.controlOut(requestType, request, value, index, data, WRITE_TIMEOUT_MS) < 0) throw IOException("$kind: $what failed")
    }

    override fun write(bytes: ByteArray) {
        checkUsable()
        if (bytes.isNotEmpty() && port.bulkOut(bytes, WRITE_TIMEOUT_MS) != bytes.size) throw lost("write failed")
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        require(buffer.isNotEmpty()) { "empty buffer" }
        checkUsable()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        while (from == to) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceIn(1, SLICE_MS.toLong())
            val n = port.bulkIn(raw, left.toInt())
            checkUsable()
            if (n < 0) throw lost("connection lost")
            from = 0
            to = try {
                payload(raw, n)
            } catch (e: IOException) {
                to = 0
                throw lost(e.message ?: "bad packet")
            }
            if (from == to && System.nanoTime() - deadline >= 0) return 0
        }
        val n = minOf(buffer.size, to - from)
        raw.copyInto(buffer, 0, from, from + n)
        from += n
        return n
    }

    private fun checkUsable() {
        if (closed) throw IOException("link is closed")
        broken?.let { throw IOException(it) }
    }

    private fun lost(what: String): IOException {
        if (closed) return IOException("link is closed")
        return IOException("$kind: $what").also { broken = it.message }
    }

    override fun close() {
        closed = true
        try { port.close() } catch (_: Exception) {}
    }

    companion object {
        const val SLICE_MS = 200
        private const val WRITE_TIMEOUT_MS = 1_000

        /** ELM327 factory rate on USB cables (other rates exist; the caller decides). */
        const val DEFAULT_BAUD = 38_400

        /** Runs [setUp] on a new link; closes it when that fails. */
        internal fun <T : UsbSerialLink> prepared(link: T, setUp: T.() -> Unit): T {
            try {
                link.setUp()
                return link
            } catch (e: Exception) {
                link.close()
                throw e
            }
        }
    }
}

/**
 * USB CDC-ACM (USB-IF PSTN subclass): standard line coding and control line requests on the
 * communication interface, plain bytes on the bulk endpoints.
 */
class CdcAcmLink private constructor(port: UsbSerialPort) : UsbSerialLink("usb-cdc", port) {
    companion object {
        private const val CLASS_INTERFACE_OUT = 0x21
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val DTR_RTS = 0x03

        /** 8N1 at [baud] with DTR and RTS on. Closes [port] on failure. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(port: UsbSerialPort, commInterface: Int, baud: Int = DEFAULT_BAUD): CdcAcmLink = prepared(CdcAcmLink(port)) {
            control("SET_LINE_CODING", CLASS_INTERFACE_OUT, SET_LINE_CODING, 0, commInterface, lineCoding(baud))
            control("SET_CONTROL_LINE_STATE", CLASS_INTERFACE_OUT, SET_CONTROL_LINE_STATE, DTR_RTS, commInterface)
        }

        /** dwDTERate (little endian), 1 stop bit, no parity, 8 data bits. */
        internal fun lineCoding(baud: Int): ByteArray {
            require(baud > 0) { "baud" }
            return byteArrayOf(baud.toByte(), (baud shr 8).toByte(), (baud shr 16).toByte(), (baud shr 24).toByte(), 0, 0, 8)
        }
    }
}

/**
 * Single-port FTDI chips with the 3 MHz baud clock (FT232R, FT-X). Every IN packet starts
 * with two status bytes; one that carries data and reports overrun, parity or framing errors
 * breaks the link, since bytes were lost or are wrong.
 *
 * The OpenPort 2.0 has FTDI's vendor id but its own protocol. [supports] excludes it.
 */
class FtdiLink private constructor(port: UsbSerialPort) : UsbSerialLink("usb-ftdi", port) {
    override fun payload(packet: ByteArray, length: Int): Int {
        var out = 0
        var at = 0
        while (at < length) {
            val end = minOf(at + port.inPacketSize, length)
            if (end - at > STATUS_BYTES) {
                val errors = packet[at + 1].toInt() and LINE_ERRORS
                if (errors != 0) throw IOException("line error 0x%02x (wrong baud rate or lost bytes)".format(errors))
                packet.copyInto(packet, out, at + STATUS_BYTES, end)
                out += end - at - STATUS_BYTES
            }
            at = end
        }
        return out
    }

    companion object {
        private const val VENDOR_OUT = 0x40
        private const val RESET = 0
        private const val MODEM_CTRL = 1
        private const val SET_FLOW_CTRL = 2
        private const val SET_BAUD_RATE = 3
        private const val SET_DATA = 4
        private const val DATA_8N1 = 0x0008
        private const val DTR_ON = 0x0101
        private const val RTS_ON = 0x0202

        private const val STATUS_BYTES = 2
        private const val LINE_ERRORS = 0x0E // overrun, parity, framing
        private const val BASE_CLOCK = 3_000_000

        /** Encoding of the fraction in eighths (AN232B-05). */
        private val FRACTION = intArrayOf(0, 3, 2, 4, 1, 5, 6, 7)

        const val VENDOR_ID = 0x0403
        private val PRODUCTS = setOf(0x6001, 0x6015)

        fun supports(vendorId: Int, productId: Int): Boolean = vendorId == VENDOR_ID && productId in PRODUCTS

        /** 8N1 at [baud], no flow control, DTR and RTS on. Closes [port] on failure. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(port: UsbSerialPort, baud: Int = DEFAULT_BAUD): FtdiLink = prepared(FtdiLink(port)) {
            val divisor = divisor(baud)
            control("reset", VENDOR_OUT, RESET, 0, 0)
            control("baud rate", VENDOR_OUT, SET_BAUD_RATE, divisor and 0xFFFF, divisor shr 16)
            control("data format", VENDOR_OUT, SET_DATA, DATA_8N1, 0)
            control("flow control", VENDOR_OUT, SET_FLOW_CTRL, 0, 0)
            control("DTR", VENDOR_OUT, MODEM_CTRL, DTR_ON, 0)
            control("RTS", VENDOR_OUT, MODEM_CTRL, RTS_ON, 0)
        }

        /** 17-bit divisor: integer part in bits 0..13, fraction code in bits 14..16. */
        internal fun divisor(baud: Int): Int {
            require(baud in 300..1_000_000) { "unsupported baud rate" }
            val eighths = (BASE_CLOCK.toLong() * 8 + baud / 2) / baud
            require(eighths / 8 in 2..0x3FFF) { "unsupported baud rate" }
            val actual = BASE_CLOCK * 8.0 / eighths
            require(abs(actual - baud) / baud < 0.03) { "unsupported baud rate" }
            return (eighths / 8).toInt() or (FRACTION[(eighths % 8).toInt()] shl 14)
        }
    }
}
