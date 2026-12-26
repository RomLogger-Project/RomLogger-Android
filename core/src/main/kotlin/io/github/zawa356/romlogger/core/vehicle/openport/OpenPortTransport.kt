package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.AdapterSetting
import io.github.zawa356.romlogger.core.vehicle.AdapterSettingResult
import io.github.zawa356.romlogger.core.vehicle.DroppedRecords
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFacts
import io.github.zawa356.romlogger.core.vehicle.LinkFault
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import java.io.IOException
import java.util.ArrayDeque

/**
 * The USB bulk pipe of the adapter's CDC data interface (Android: UsbDeviceConnection).
 * [bulkIn] returns the number of bytes read, 0 on timeout, -1 when the device is gone.
 * [bulkOut] returns the number of bytes written or -1 on failure.
 */
/**
 * Permission to keep a vehicle-connected K-line open (S6: generalized from the S4-B field
 * authorization). Implemented by [io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleAuthorization]
 * (fieldTest) and [io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization] (daily).
 * Once [isRevoked] is true (stop/detach/error/run end), [OpenPortSession.openSsmTransportForVehicle]
 * refuses and the open transport sends nothing more.
 */
interface VehicleOpenAuthorization {
    val isRevoked: Boolean

    /** The run is ending: nothing new may be opened or asked, only commands that close what is open (rc.7, CAN). */
    val isStopping: Boolean get() = false

    /** False when this run has used an adapter with another firmware before. */
    fun acceptsFirmware(firmware: String): Boolean = true
}

interface UsbBulkIo : AutoCloseable {
    fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int
    fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int
}

/** Adapter-level failure with the reply that caused it (no ECU data in the message). */
class OpenPortException(message: String, val j2534Error: Int? = null, val fault: LinkFault? = null) : IOException(message)

data class OpenPortTimeouts(
    val identifyMs: Long = 1_500,
    val commandMs: Long = 2_000,
    /** Extra wait for `aro` after the transmit budget. */
    val transmitGraceMs: Long = 500,
    val readSliceMs: Int = 50,
)

/**
 * Command/reply engine over [UsbBulkIo]: numbers commands, matches replies by number,
 * keeps K-line data records that arrive in between.
 *
 * Reply numbering: firmware 1.17 (public notes) echoes the command number at the end of a
 * numbered reply; an adapter on firmware 1.15.4340 (Lab, 2026-12-20) does not
 * (`arr 16 283`, `aro`). The token count tells the two apart ([OpenPortCommand.replyArgs]).
 * A numbered reply must carry the number just sent. An unnumbered reply is accepted for
 * the single outstanding command only while the adapter has never numbered a reply on
 * this link; after one matching numbered reply, unnumbered replies are stray.
 * Before each command the link drops replies already received (late answers of an
 * earlier, timed-out command), so an unnumbered late reply is not taken as the new one.
 *
 * A command that gets no reply in time leaves the link [outOfSync]: its answer may still
 * arrive after the next command is sent and, without a number, cannot be told apart. From
 * then on only best-effort cleanup (`atc3`/`ata` from close) may be sent and its reply
 * counts as unconfirmed; everything else is refused until a new session (reconnect).
 *
 * Not thread-safe: every call, including [OpenPortSession.close], must come from the one
 * owner thread (the polling loop). A USB-detach handler on another thread must not call
 * close(); the owner notices the detach through failed transfers.
 *
 * After any failed or partial USB write the link is marked [gone] and never writes again:
 * a half-sent command would make the adapter read the next line as its payload.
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

    /** Unmatched replies, for diagnostics only. */
    var strayReplies = 0
        private set

    /** Binary records that carried no ECU data (non-0x00 status), for diagnostics only. */
    var droppedRecords = 0
        private set

    /** Form of the last reply that matched nothing (verb and number of tokens, no text), e.g. `ars/3`. */
    var lastStrayShape: String? = null
        private set

    private val droppedByStatus = LinkedHashMap<Int, DroppedRecords>()

    /** [droppedRecords] by status byte with body lengths (no content), most frequent first. */
    fun droppedByStatus(): List<DroppedRecords> = droppedByStatus.values.sortedByDescending { it.count }

    /** ECU data bytes received on this link. */
    var receivedDataBytes = 0L
        private set

    private val unmatched = ArrayDeque<String>()

    /** A command went unanswered; only cleanup may be sent (see class doc). */
    var outOfSync = false
        private set

    /** True once the adapter answered with a matching command number on this link. */
    var adapterNumbersReplies = false
        private set

    /** Replies dropped before sending a command because nothing was waiting for them. */
    var staleRepliesDropped = 0
        private set

    /**
     * The most recent [MAX_UNMATCHED] replies that matched no pending command, as
     * "verb tokens" (printable ASCII only, each at most [MAX_UNMATCHED_CHARS] chars).
     * Binary records are summarised as channel/status/length only (no payload).
     */
    fun recentUnmatched(): List<String> = unmatched.toList()

    /** Bytes the decoder skipped as noise. */
    val discardedBytes: Long get() = decoder.discardedBytes

    private fun noteUnmatched(ev: OpenPortEvent) {
        if (ev is OpenPortEvent.Reply) lastStrayShape = "ar${ev.verb}/${ev.tokens.size}"
        val text = when (ev) {
            is OpenPortEvent.Reply -> "ar${ev.verb}${ev.rest}"
            is OpenPortEvent.Frame -> "record ch=${ev.channel} status=0x%02X len=${ev.body.size}".format(ev.status)
        }
        val clean = text.filter { it.code in 0x20..0x7E }.take(MAX_UNMATCHED_CHARS)
        if (unmatched.size >= MAX_UNMATCHED) unmatched.poll()
        unmatched.add(clean)
    }

    /**
     * Sends [command] and waits for its reply. Returns the reply; throws on `are`/timeout.
     * After a timeout the link is [outOfSync] and refuses every command except [cleanup]
     * ones, whose reply the caller must treat as unconfirmed.
     */
    fun execute(
        command: OpenPortCommand,
        waitMs: Long = defaultWait(command),
        cleanup: Boolean = false,
    ): OpenPortEvent.Reply {
        if (outOfSync && !cleanup) throw OpenPortException(OUT_OF_SYNC, fault = LinkFault.NO_ADAPTER_REPLY)
        val n = if (command.numbered) nextSeq() else 0
        dropStaleReplies()
        send(command.toBytes(n))
        val deadline = clock.nowMs() + waitMs
        while (true) {
            val ev = pollEvent(deadline) ?: run {
                outOfSync = true
                throw OpenPortException("no reply to ${describe(command)} within ${waitMs}ms; link out of sync", fault = LinkFault.NO_ADAPTER_REPLY)
            }
            if (ev !is OpenPortEvent.Reply) {
                if (ev is OpenPortEvent.Frame && OpenPortKLineRecords.dataOf(ev) == null) noteUnmatched(ev)
                continue
            }
            if (command.numbered && !isReplyTo(command, n, ev)) { strayReplies++; noteUnmatched(ev); continue }
            // A late numbered reply of an earlier, timed-out command is not ours.
            if (!command.numbered && (ev.verb == 'e' && ev.tokens.size >= 2 || ev.verb == 'o' && ev.tokens.isNotEmpty())) { strayReplies++; noteUnmatched(ev); continue }
            if (ev.verb == 'e') {
                val code = ev.tokens.firstOrNull()?.toIntOrNull()
                throw OpenPortException("${describe(command)} refused by adapter (J2534 error $code)", code, LinkFault.ADAPTER_REFUSED)
            }
            if (ev.verb != command.replyVerb) { strayReplies++; noteUnmatched(ev); continue }
            return ev
        }
    }

    /**
     * Whether [ev] answers numbered [command] sent as [n]: the expected verb (or `are`) with
     * either exactly its arguments plus `n`, or exactly its arguments and no number while
     * the adapter has not shown that it numbers replies.
     */
    private fun isReplyTo(command: OpenPortCommand, n: Int, ev: OpenPortEvent.Reply): Boolean {
        val args = when (ev.verb) {
            'e' -> 1
            command.replyVerb -> command.replyArgs
            else -> return false
        }
        return when (ev.tokens.size) {
            args + 1 -> (ev.tokens.last().toIntOrNull() == n).also { if (it) adapterNumbersReplies = true }
            args -> !adapterNumbersReplies
            else -> false
        }
    }

    /**
     * Reads whatever already arrived (bounded) and drops its replies; K-line data records
     * are kept as usual. Called right before each command is sent.
     */
    private fun dropStaleReplies() {
        var reads = 0
        while (true) {
            while (true) {
                val ev = takeDecoded() ?: break
                when (ev) {
                    is OpenPortEvent.Reply -> { staleRepliesDropped++; strayReplies++; noteUnmatched(ev) }
                    is OpenPortEvent.Frame -> if (OpenPortKLineRecords.dataOf(ev) == null) noteUnmatched(ev)
                }
            }
            if (gone) throw OpenPortException("adapter disconnected", fault = LinkFault.DISCONNECTED)
            if (reads++ >= MAX_DRAIN_READS) return
            val got = io.bulkIn(inBuf, DRAIN_READ_MS)
            when {
                got < 0 -> { gone = true; throw OpenPortException("adapter disconnected", fault = LinkFault.DISCONNECTED) }
                got == 0 -> return
                else -> decoder.feed(inBuf, 0, got)
            }
        }
    }

    /** Writes newlines so a half-parsed previous line ends (adapter parser resync). */
    fun resync() {
        if (outOfSync) throw OpenPortException(OUT_OF_SYNC, fault = LinkFault.NO_ADAPTER_REPLY)
        send("\r\n\r\n".toByteArray(Charsets.US_ASCII))
    }

    /** Moves up to [buffer].size received K-line bytes; waits up to [timeoutMs] for some. */
    fun readKLine(buffer: ByteArray, timeoutMs: Int): Int {
        if (kLineData.isEmpty()) {
            val deadline = clock.nowMs() + timeoutMs
            var first = true
            while (kLineData.isEmpty()) {
                if (gone) return -1
                pollEvent(deadline, atLeastOnce = first) ?: break
                first = false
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
    private fun pollEvent(deadline: Long, atLeastOnce: Boolean = false): OpenPortEvent? {
        var polled = false
        while (true) {
            takeDecoded()?.let { return it }
            if (gone) throw OpenPortException("adapter disconnected", fault = LinkFault.DISCONNECTED)
            val remaining = deadline - clock.nowMs()
            if (remaining <= 0 && (polled || !atLeastOnce)) return null
            polled = true
            val n = io.bulkIn(inBuf, minOf(remaining, timeouts.readSliceMs.toLong()).toInt().coerceAtLeast(1))
            when {
                n < 0 -> { gone = true; throw OpenPortException("adapter disconnected", fault = LinkFault.DISCONNECTED) }
                n > 0 -> decoder.feed(inBuf, 0, n)
            }
        }
    }

    /** Next decoded event; K-line data records are buffered, others counted. */
    private fun takeDecoded(): OpenPortEvent? {
        val ev = decoder.next() ?: return null
        if (ev is OpenPortEvent.Frame) {
            val data = OpenPortKLineRecords.dataOf(ev)
            if (data == null) noteDropped(ev) else { receivedDataBytes += data.size; data.forEach { kLineData.add(it) } }
        }
        return ev
    }

    private fun noteDropped(ev: OpenPortEvent.Frame) {
        droppedRecords++
        val n = ev.body.size
        val old = droppedByStatus[ev.status] ?: DroppedRecords(ev.status, 0, n, n)
        droppedByStatus[ev.status] = DroppedRecords(ev.status, old.count + 1, minOf(old.minLength, n), maxOf(old.maxLength, n))
    }

    private fun send(bytes: ByteArray) {
        if (gone) throw OpenPortException("adapter disconnected", fault = LinkFault.DISCONNECTED)
        // One write per command: a payload sent separately from its line is misparsed.
        val n = io.bulkOut(bytes, timeouts.commandMs.toInt())
        if (n != bytes.size) {
            gone = true
            throw OpenPortException("USB write failed ($n of ${bytes.size} bytes); link closed", fault = LinkFault.USB_WRITE)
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
        is OpenPortCommand.ClearFaultMemory -> OpenPortCommand.DEFAULT_TX_BUDGET_US / 1000L + timeouts.transmitGraceMs
        else -> timeouts.commandMs
    }

    private fun describe(c: OpenPortCommand) = c.javaClass.simpleName

    companion object {
        /** Numbers start above 255 so a stray K-line byte never looks like one. */
        const val FIRST_SEQ = 256
        const val MAX_UNMATCHED = 16
        const val MAX_UNMATCHED_CHARS = 64
        const val OUT_OF_SYNC = "link out of sync after an unanswered command; reconnect required"
        /** Bulk reads per pre-command drain (64 B each) and their timeout. */
        private const val MAX_DRAIN_READS = 16
        private const val DRAIN_READ_MS = 1
        private const val IN_BUFFER = 4096
    }
}

/** Bench diagnostics; contains reply text and counters only, never ECU payloads. */
data class OpenPortDiagnostics(
    val failedStep: String?,
    val recentUnmatched: List<String>,
    val strayReplies: Int,
    val droppedRecords: Int,
    val discardedBytes: Long,
    /** The adapter echoed a command number at least once (false: none seen yet, e.g. fw 1.15). */
    val adapterNumbersReplies: Boolean = false,
    /** Replies that were already waiting before a command and were dropped. */
    val staleRepliesDropped: Int = 0,
    /** A command went unanswered; the session refuses further commands. */
    val outOfSync: Boolean = false,
)

/** How one cleanup command at close ended. */
enum class OpenPortCloseAck {
    /** The adapter answered before any timeout on this link. */
    ACKED,
    /** The adapter answered `are`. */
    REFUSED,
    /** No reply in time, or the USB write failed. */
    FAILED,
    /** A reply came, but after an earlier timeout it may belong to another command. */
    UNCONFIRMED,
    /** Not sent: the adapter was already gone. */
    NOT_SENT,
}

/** Result of [OpenPortSession.close]; [channel] is null when no channel was open. */
data class OpenPortCloseReport(val channel: OpenPortCloseAck?, val all: OpenPortCloseAck) {
    /** Every cleanup command was acknowledged. */
    val confirmed: Boolean get() = (channel == null || channel == OpenPortCloseAck.ACKED) && all == OpenPortCloseAck.ACKED

    /** e.g. "atc3=ACKED ata=ACKED" (atc3 only when a channel was open). */
    fun summary(): String = listOfNotNull(channel?.let { "atc3=$it" }, "ata=$all").joinToString(" ")
}

/** What the adapter reported before any channel was opened. */
data class OpenPortIdentity(
    /** Text after `ari`, e.g. "main code version : 1.17.4877". No serial number. */
    val firmware: String,
    /** OBD pin 16 voltage in mV; about 0.1 V on USB power alone per public notes. */
    val batteryMillivolts: Int?,
)
