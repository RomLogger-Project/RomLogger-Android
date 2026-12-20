package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import java.io.IOException
import java.util.ArrayDeque

/**
 * The USB bulk pipe of the adapter's CDC data interface (Android: UsbDeviceConnection).
 * [bulkIn] returns the number of bytes read, 0 on timeout, -1 when the device is gone.
 * [bulkOut] returns the number of bytes written or -1 on failure.
 */
interface UsbBulkIo : AutoCloseable {
    fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int
    fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int
}

/** Adapter-level failure with the reply that caused it (no ECU data in the message). */
class OpenPortException(message: String, val j2534Error: Int? = null) : IOException(message)

data class OpenPortTimeouts(
    val identifyMs: Long = 1_500,
    val commandMs: Long = 2_000,
    /** Extra wait for `aro` after the transmit budget. */
    val transmitGraceMs: Long = 500,
    val readSliceMs: Int = 50,
)

/**
 * Command/reply engine over [UsbBulkIo]: numbers commands, matches replies by number,
 * keeps K-line data records that arrive in between. Not thread-safe; one owner thread.
 */
class OpenPortLink(
    private val io: UsbBulkIo,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
) : AutoCloseable {
    private val decoder = OpenPortStreamDecoder()
    private val inBuf = ByteArray(IN_BUFFER)
    private val kLineData = ArrayDeque<Byte>()
    private var seq = FIRST_SEQ

    @Volatile
    var gone = false
        private set

    /** Discarded/unmatched bytes and replies, for diagnostics only. */
    var strayReplies = 0
        private set

    /** Sends [command] and waits for its reply. Returns the reply; throws on `are`/timeout. */
    fun execute(command: OpenPortCommand, waitMs: Long = defaultWait(command)): OpenPortEvent.Reply {
        val n = if (command.numbered) nextSeq() else 0
        send(command.toBytes(n))
        val deadline = clock.nowMs() + waitMs
        while (true) {
            val ev = pollEvent(deadline) ?: throw OpenPortException("no reply to ${describe(command)} within ${waitMs}ms")
            if (ev !is OpenPortEvent.Reply) continue
            if (command.numbered && ev.trailingNumber != n) { strayReplies++; continue }
            if (ev.verb == 'e') {
                val code = ev.tokens.firstOrNull()?.toIntOrNull()
                throw OpenPortException("${describe(command)} refused by adapter (J2534 error $code)", code)
            }
            if (ev.verb != command.replyVerb) { strayReplies++; continue }
            return ev
        }
    }

    /** Writes newlines so a half-parsed previous line ends (adapter parser resync). */
    fun resync() {
        send("\r\n\r\n".toByteArray(Charsets.US_ASCII))
    }

    /** Moves up to [buffer].size received K-line bytes; waits up to [timeoutMs] for some. */
    fun readKLine(buffer: ByteArray, timeoutMs: Int): Int {
        if (kLineData.isEmpty()) {
            val deadline = clock.nowMs() + timeoutMs
            while (kLineData.isEmpty()) {
                if (gone) return -1
                pollEvent(deadline) ?: break
            }
        }
        if (kLineData.isEmpty()) return if (gone) -1 else 0
        var i = 0
        while (i < buffer.size && kLineData.isNotEmpty()) buffer[i++] = kLineData.poll()
        return i
    }

    fun discardKLineData() { kLineData.clear() }

    override fun close() {
        try { io.close() } catch (_: Exception) {}
    }

    /** One decoded event before [deadline], buffering K-line data records. */
    private fun pollEvent(deadline: Long): OpenPortEvent? {
        while (true) {
            decoder.next()?.let { ev ->
                if (ev is OpenPortEvent.Frame) OpenPortKLineRecords.dataOf(ev)?.forEach { kLineData.add(it) }
                return ev
            }
            if (gone) throw OpenPortException("adapter disconnected")
            val remaining = deadline - clock.nowMs()
            if (remaining <= 0) return null
            val n = io.bulkIn(inBuf, minOf(remaining, timeouts.readSliceMs.toLong()).toInt().coerceAtLeast(1))
            when {
                n < 0 -> { gone = true; throw OpenPortException("adapter disconnected") }
                n > 0 -> decoder.feed(inBuf, 0, n)
            }
        }
    }

    private fun send(bytes: ByteArray) {
        if (gone) throw OpenPortException("adapter disconnected")
        // One write per command: a payload sent separately from its line is misparsed.
        val n = io.bulkOut(bytes, timeouts.commandMs.toInt())
        if (n != bytes.size) {
            if (n < 0) gone = true
            throw OpenPortException("USB write failed ($n of ${bytes.size} bytes)")
        }
    }

    private fun nextSeq(): Int {
        val s = seq
        seq = if (seq >= 0xFFFF) FIRST_SEQ else seq + 1
        return s
    }

    private fun defaultWait(c: OpenPortCommand): Long = when (c) {
        is OpenPortCommand.Identify -> timeouts.identifyMs
        is OpenPortCommand.TransmitSsm -> c.budgetUs / 1000L + timeouts.transmitGraceMs
        else -> timeouts.commandMs
    }

    private fun describe(c: OpenPortCommand) = c.javaClass.simpleName

    companion object {
        /** Numbers start above 255 so a stray K-line byte never looks like one. */
        const val FIRST_SEQ = 256
        private const val IN_BUFFER = 4096
    }
}

/** What the adapter reported before any channel was opened. */
data class OpenPortIdentity(
    /** Text after `ari`, e.g. "main code version : 1.17.4877". No serial number. */
    val firmware: String,
    /** OBD pin 16 voltage in mV; about 0.1 V on USB power alone per public notes. */
    val batteryMillivolts: Int?,
)

/**
 * Opening policy. S3 only allows an adapter that is not connected to a vehicle, so the
 * default refuses to open the K-line channel when pin 16 shows vehicle battery voltage or
 * cannot be read.
 */
enum class OpenPortChannelPolicy {
    /** Open only if VBATT was read and is below [OpenPortSession.VEHICLE_ABSENT_MAX_MV]. */
    ADAPTER_ONLY,

    /** Vehicle connected. Not used in Sprint 3 (separate S4 permission). */
    VEHICLE,
}

/**
 * Session over one adapter: identify, close stale channels, optionally open the SSM
 * K-line channel with a pass-all filter, and release everything on [close].
 */
class OpenPortSession(
    private val io: UsbBulkIo,
    clock: Clock,
    timeouts: OpenPortTimeouts = OpenPortTimeouts(),
) : AutoCloseable {
    private val link = OpenPortLink(io, clock, timeouts)
    private var channelOpen = false
    private var closed = false

    var identity: OpenPortIdentity? = null
        private set

    /** `\r\n\r\n`, `ati`, `atr 16`, `ata`. Sends nothing towards the vehicle. */
    fun identify(): OpenPortIdentity {
        link.resync()
        val ari = link.execute(OpenPortCommand.Identify)
        val mv = try {
            val arr = link.execute(OpenPortCommand.ReadBatteryVoltage)
            // "arr 16 <mV> <seq>"
            arr.tokens.getOrNull(1)?.toIntOrNull()
        } catch (e: OpenPortException) {
            if (link.gone) throw e
            null
        }
        link.execute(OpenPortCommand.CloseAll)
        return OpenPortIdentity(ari.rest.trim(), mv).also { identity = it }
    }

    /**
     * Opens ISO 9141 K-line at 4800 bps with a pass-all filter and returns the transport.
     * Under [OpenPortChannelPolicy.ADAPTER_ONLY] it refuses when a vehicle may be attached.
     */
    fun openSsmTransport(policy: OpenPortChannelPolicy = OpenPortChannelPolicy.ADAPTER_ONLY): VehicleTransport {
        check(!closed) { "session closed" }
        val id = identity ?: identify()
        if (policy == OpenPortChannelPolicy.ADAPTER_ONLY) {
            val mv = id.batteryMillivolts
                ?: throw OpenPortException("battery voltage unreadable; refusing to open K-line (adapter-only policy)")
            if (mv > VEHICLE_ABSENT_MAX_MV) {
                throw OpenPortException("pin 16 reads $mv mV: a vehicle may be connected; refusing (adapter-only policy)")
            }
        }
        link.execute(OpenPortCommand.OpenSsmKLine)
        channelOpen = true
        try {
            link.execute(OpenPortCommand.PassAllFilter)
        } catch (e: OpenPortException) {
            releaseChannel()
            throw e
        }
        link.discardKLineData()
        return Transport()
    }

    /** `atc3` (if open) and `ata`, best effort; then closes USB. Idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        releaseChannel()
        if (!link.gone) try { link.execute(OpenPortCommand.CloseAll) } catch (_: OpenPortException) {}
        link.close()
    }

    private fun releaseChannel() {
        if (!channelOpen) return
        channelOpen = false
        if (!link.gone) try { link.execute(OpenPortCommand.CloseSsmKLine) } catch (_: OpenPortException) {}
    }

    /**
     * [VehicleTransport] over the open channel. write() accepts only read-only SSM requests
     * (checked again here) and returns after the adapter's `aro`; read() returns received
     * K-line bytes only (no loopback, no indications), 0 on timeout, -1 once disconnected.
     */
    private inner class Transport : VehicleTransport {
        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            check(!closed) { "session closed" }
            SsmRequestAllowlist.check(bytes)?.let { throw IOException("refused: $it") }
            link.execute(OpenPortCommand.TransmitSsm(bytes))
            return bytes.size
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            return try {
                link.readKLine(buffer, timeoutMs)
            } catch (e: OpenPortException) {
                -1
            }
        }

        override fun close() = this@OpenPortSession.close()
    }

    companion object {
        /** Above this, pin 16 looks powered by a vehicle (USB alone reads ~0.1 V publicly). */
        const val VEHICLE_ABSENT_MAX_MV = 3_000
    }
}
