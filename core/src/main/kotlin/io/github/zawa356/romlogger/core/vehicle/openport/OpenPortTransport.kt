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

/**
 * Session over one adapter: identify, close stale channels, optionally open the SSM
 * K-line channel with a pass-all filter, and release everything on [close].
 */
class OpenPortSession(
    private val io: UsbBulkIo,
    private val clock: Clock,
    timeouts: OpenPortTimeouts = OpenPortTimeouts(),
) : AutoCloseable {
    private val link = OpenPortLink(io, clock, timeouts)
    private val settings = mutableListOf<AdapterSetting>()
    private var requestsSent = 0
    private var maxSendMs = 0L

    /** The adapter refused a setting the ECU cannot be read without: trying again gives the same answer. */
    var requiredSettingRefused = false
        private set
    private var channelOpen = false
    @Volatile
    private var closed = false

    var identity: OpenPortIdentity? = null
        private set

    /** Filled step by step during [identify], also when a later step fails. */
    var partialFirmware: String? = null
        private set
    var partialBatteryMillivolts: Int? = null
        private set

    /** Filled by [close]: how `atc3`/`ata` ended (null before close). */
    var closeReport: OpenPortCloseReport? = null
        private set
    private var channelAck: OpenPortCloseAck? = null

    /** Pin 16 read right before the last vehicle open attempt (null = none yet or unreadable). */
    var lastVehicleMillivolts: Int? = null
        private set

    /** Name of the step that failed last (e.g. "identify:ata"), or null. */
    var failedStep: String? = null
        private set

    /** Unmatched replies and noise counters for bench diagnostics (no ECU data). */
    fun diagnostics(): OpenPortDiagnostics =
        OpenPortDiagnostics(
            failedStep, link.recentUnmatched(), link.strayReplies, link.droppedRecords, link.discardedBytes,
            link.adapterNumbersReplies, link.staleRepliesDropped, link.outOfSync,
        )

    private inline fun <T> step(name: String, block: () -> T): T =
        try { block() } catch (e: OpenPortException) { failedStep = name; throw e }

    /** `\r\n\r\n`, `ati`, `atr 16`, `ata`. Sends nothing towards the vehicle. */
    fun identify(): OpenPortIdentity {
        if (closed) throw OpenPortException("session closed")
        step("identify:resync") { link.resync() }
        val ari = step("identify:ati") { link.execute(OpenPortCommand.Identify) }
        partialFirmware = ari.rest.trim()
        val mv = step("identify:atr16") { readBatteryMillivolts() }
        partialBatteryMillivolts = mv
        step("identify:ata") { link.execute(OpenPortCommand.CloseAll) }
        return OpenPortIdentity(ari.rest.trim(), mv).also { identity = it }
    }

    /**
     * Opens ISO 9141 K-line at 4800 bps with a pass-all filter and returns the transport.
     *
     * Sprint 3 permits only an adapter that is NOT connected to a vehicle: pin 16 is read
     * again right before opening, and the channel is refused when the reading is missing,
     * malformed or above [VEHICLE_ABSENT_MAX_MV]. A vehicle mode needs the S4 permission
     * and does not exist yet.
     */
    fun openSsmTransport(): VehicleTransport {
        if (closed) throw OpenPortException("session closed")
        if (identity == null) identify()
        val mv = step("open:atr16") { readBatteryMillivolts() }
        if (mv == null) {
            failedStep = "open:vbatt_unreadable"
            throw OpenPortException("pin 16 voltage unreadable; refusing to open K-line (adapter-only)")
        }
        if (mv > VEHICLE_ABSENT_MAX_MV) {
            failedStep = "open:vbatt_too_high"
            throw OpenPortException("pin 16 reads $mv mV: a vehicle may be connected; refusing (adapter-only)")
        }
        openChannel()
        return Transport()
    }

    /**
     * S4-B field vehicle test only (docs/vehicle/s4b-field-test-design.md): opens the same
     * ISO 9141 K-line channel as [openSsmTransport], but for an adapter that IS connected to
     * a vehicle. Separate from the S3 adapter-only path, whose pin 16 rule is unchanged.
     *
     * Requires a live, unrevoked [authorization] (claimed by the caller's factory) and pin 16
     * read right before opening inside [FieldVehicleLimits.MIN_VEHICLE_MV]..[FieldVehicleLimits
     * .MAX_VEHICLE_MV]. Unreadable or out-of-window voltage fails closed (`open:vbatt_*`).
     * The returned transport keeps the read-only SSM allowlist.
     */
    fun openSsmTransportForVehicle(
        authorization: VehicleOpenAuthorization,
    ): VehicleTransport {
        if (closed) throw OpenPortException("session closed")
        if (authorization.isRevoked) {
            failedStep = "open:field_authorization"
            throw OpenPortException("field authorization revoked")
        }
        if (identity == null) identify()
        val mv = step("open:atr16") { readBatteryMillivolts() }
        lastVehicleMillivolts = mv
        if (mv == null) {
            failedStep = "open:vbatt_unreadable"
            throw OpenPortException("pin 16 voltage unreadable; refusing to open K-line (vehicle mode fails closed)")
        }
        if (!FieldVehicleLimits.isVehicleVoltage(mv)) {
            failedStep = "open:vbatt_out_of_vehicle_range"
            throw OpenPortException("pin 16 reads $mv mV: outside the vehicle window; refusing")
        }
        openChannel()
        return Transport(authorization)
    }

    /** `ato3`, the K-line settings, then the pass-all filter; any failure releases the channel. */
    private fun openChannel() {
        step("open:ato3") { link.execute(OpenPortCommand.OpenSsmKLine) }
        channelOpen = true
        try {
            step(SETTINGS_STEP) { applySettings() }
            step("open:atf3") { link.execute(OpenPortCommand.PassAllFilter) }
        } catch (e: OpenPortException) {
            releaseChannel()
            throw e
        }
        link.discardKLineData()
    }

    /** A refused optional setting is noted; a refused [KLineSetting.P4_MIN] or no reply ends the session. */
    private fun applySettings() {
        settings.clear()
        for (s in KLineSetting.entries) {
            fun note(r: AdapterSettingResult, code: Int? = null) { settings += AdapterSetting(s.factName, r, code) }
            try {
                link.execute(OpenPortCommand.SetKLineSetting(s))
                note(AdapterSettingResult.ACCEPTED)
            } catch (e: OpenPortException) {
                if (link.gone) throw e
                if (link.outOfSync) {
                    note(AdapterSettingResult.NO_REPLY)
                    throw OpenPortException("$s: ${e.message}" + (link.lastStrayShape?.let { "; other reply: $it" } ?: ""))
                }
                note(AdapterSettingResult.REFUSED, e.j2534Error)
                if (s == KLineSetting.P4_MIN) { requiredSettingRefused = true; throw OpenPortException("$s: ${e.message}", e.j2534Error) }
            }
        }
    }

    /**
     * Pin 16 voltage from `arr 16 <mV> [<seq>]`, or null if the reply has any other shape or
     * an implausible value (the caller then refuses to open the channel). The link has
     * already checked the token count and the number, if any.
     */
    private fun readBatteryMillivolts(): Int? {
        val arr = try {
            link.execute(OpenPortCommand.ReadBatteryVoltage)
        } catch (e: OpenPortException) {
            // Unplug or timeout: the link cannot be used further. Only `are` means "unreadable".
            if (link.gone || link.outOfSync) throw e
            return null
        }
        val t = arr.tokens
        if (t.size !in 2..3 || t[0] != OpenPortCommand.PIN_VBATT.toString()) return null
        return t[1].toIntOrNull()?.takeIf { it in 0..MAX_PLAUSIBLE_MV }
    }

    /**
     * `atc3` (if open) and `ata`, best effort (also after a timeout); then closes USB.
     * The outcome is in [closeReport]. Idempotent; owner thread only.
     */
    override fun close() {
        if (closed) return
        closed = true
        releaseChannel()
        val all = cleanup(OpenPortCommand.CloseAll)
        closeReport = OpenPortCloseReport(channelAck, all)
        link.close()
    }

    private fun releaseChannel() {
        if (!channelOpen) return
        channelOpen = false
        channelAck = cleanup(OpenPortCommand.CloseSsmKLine)
    }

    private fun cleanup(command: OpenPortCommand): OpenPortCloseAck {
        if (link.gone) return OpenPortCloseAck.NOT_SENT
        val trusted = !link.outOfSync
        return try {
            link.execute(command, cleanup = true)
            if (trusted && !link.outOfSync) OpenPortCloseAck.ACKED else OpenPortCloseAck.UNCONFIRMED
        } catch (e: OpenPortException) {
            if (e.j2534Error != null && trusted) OpenPortCloseAck.REFUSED else OpenPortCloseAck.FAILED
        }
    }

    /**
     * [VehicleTransport] over the open channel. write() accepts only read-only SSM requests
     * (checked again here) and returns after the adapter's `aro`; read() returns received
     * K-line bytes only (no loopback, no indications), 0 on timeout, -1 once disconnected.
     */
    private inner class Transport(
        /**
         * Field vehicle sessions only: once revoked (stop/detach/error) nothing more is sent, except the
         * short reads that make an ECU answering continuously go quiet.
         */
        private val authorization: VehicleOpenAuthorization? = null,
    ) : VehicleTransport {
        /** Stop reads still allowed after a revocation; 0 = no continuous read was sent. */
        private var stopReadsLeft = 0

        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            if (closed) throw IOException("session closed")
            SsmRequestAllowlist.check(bytes)?.let { throw IOException("refused: $it") }
            if (authorization?.isRevoked == true) {
                if (stopReadsLeft == 0 || !SsmRequestAllowlist.isStopRead(bytes)) throw IOException("field authorization revoked; not sent")
                stopReadsLeft--
            } else {
                stopReadsLeft = if (SsmRequestAllowlist.isContinuous(bytes)) MAX_STOP_READS else stopReadsLeft
            }
            val t0 = clock.nowMs()
            link.execute(OpenPortCommand.TransmitSsm(bytes))
            requestsSent++
            maxSendMs = maxOf(maxSendMs, clock.nowMs() - t0)
            return bytes.size
        }

        /** Only on a link to a vehicle whose authorization is still valid. */
        override fun clearFaultMemory(permit: FaultClearPermit) {
            if (closed || authorization == null || authorization.isRevoked || authorization.isStopping) {
                throw VehicleSafetyRefusedException("no valid vehicle authorization; not sent")
            }
            permit.use()
            link.execute(OpenPortCommand.ClearFaultMemory)
            requestsSent++
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            // Out of sync after an unanswered transmit: report "gone" so the owner reconnects.
            if (closed || link.outOfSync) return -1
            return try {
                link.readKLine(buffer, timeoutMs)
            } catch (e: OpenPortException) {
                -1
            }
        }

        override fun linkFacts() = EcuLinkFacts(settings.toList(), requestsSent, maxSendMs, link.receivedDataBytes, link.droppedByStatus())

        override fun close() = this@OpenPortSession.close()
    }

    companion object {
        /** Above this, pin 16 looks powered by a vehicle (USB alone reads ~0.1 V publicly). */
        const val VEHICLE_ABSENT_MAX_MV = 3_000

        /** [failedStep] when the K-line settings could not be applied. */
        const val SETTINGS_STEP = "open:ats3"
        private const val MAX_PLAUSIBLE_MV = 60_000
        private const val MAX_STOP_READS = 3
    }
}
