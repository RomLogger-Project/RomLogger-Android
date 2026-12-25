package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearAnswer
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.ObdClearRequest
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseAck
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * [OpenPortCanWire] in the adapter's own byte form over a USB bulk pipe.
 *
 * **UNCONFIRMED on hardware**: written from public descriptions; the first adapter-only check is
 * `docs/research/j2534-compat/openport-can.md` §8 (a). Choices between contradicting sources are
 * in [OpenPortCanDialect].
 *
 * Safety:
 * - Every write goes through [OpenPortCanCommandGuard]; a refused one is ERR_INVALID_MSG with
 *   zero bytes written.
 * - [Mode.NO_TRANSMIT] (the default) has no way to send a message. A CAN controller on a live
 *   bus still acknowledges frames, so this is not a listen-only mode.
 * - Adapter only, in these two modes: pin 16 is read right before **every** channel open and **every**
 *   transmit (no interval: a reading is one short command). Above
 *   [OpenPortSession.VEHICLE_ABSENT_MAX_MV], or unreadable, nothing is sent and all channels are
 *   closed; so is any other reading above the limit.
 * - [Mode.VEHICLE_READ_ONLY] is for a connected vehicle and needs a [VehicleOpenAuthorization].
 *   The adapter firmware must be an accepted one, and pin 16 must read inside the window of
 *   [FieldVehicleLimits] at the same moments; otherwise nothing is sent, the channels are closed
 *   and [vehicleRefusal] says why. Only ISO15765 at 500 kbit/s with 11-bit ids can be opened: the
 *   adapter does not check the bit rate, and a wrong one can hang it (D7), so none is tried.
 *   Once the authorization is revoked not a single byte is written, the cleanup of [close]
 *   included: close first and revoke afterwards to leave the adapter off the bus.
 * - Not covered: a vehicle plugged in while the host only listens is noticed at the next reading.
 *   Until then the adapter acknowledges frames, and with a flow control filter it answers a first
 *   frame from that ECU id by itself. Such a frame normally follows only our own request.
 *
 * Link rules, as in the product's K-line link: one outstanding command; a numbered reply must
 * carry its number; an unnumbered one is accepted until the adapter has shown that it numbers;
 * replies already waiting are dropped before a command is sent. After an unanswered command
 * nothing but the cleanup of [close] is sent ([usable] = false), after a failed or partial USB
 * write nothing at all. [open] after [close] starts a new session on a new pipe.
 *
 * Calls may come from any thread; they are serialised in order of arrival. A waiting [poll] lets
 * others in between its read slices ([OpenPortTimeouts.readSliceMs]); a command waiting for its
 * reply does not, so [close] can wait for that command's time limit.
 */
class OpenPortUsbCanWire @JvmOverloads constructor(
    private val ioFactory: UsbBulkIoFactory,
    private val clock: Clock,
    val mode: Mode = Mode.NO_TRANSMIT,
    policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
    val dialect: OpenPortCanDialect = OpenPortCanDialect.NUMBERED,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
    private val authorization: VehicleOpenAuthorization? = null,
    /** (request id, response id) pairs of the chosen manufacturer definition, see [OpenPortCanCommandGuard]. */
    makerPairs: Set<Pair<Int, Int>> = emptySet(),
) : OpenPortCanWire {
    private val vehicle = mode == Mode.VEHICLE_READ_ONLY

    init {
        require(vehicle == (authorization != null)) { "the vehicle mode, and only it, takes an authorization" }
    }

    enum class Mode {
        /** No message can be sent: `att` is refused at byte level. For the adapter-only check. */
        NO_TRANSMIT,

        /** Messages that pass the policy and the guard's fixed floor may be sent. */
        READ_ONLY_REQUESTS,

        /** As [READ_ONLY_REQUESTS], with a vehicle connected; see the class description. */
        VEHICLE_READ_ONLY,
    }

    /** Why the vehicle mode stopped. Only [VOLTAGE_LOW] (cranking) is worth another try. */
    enum class VehicleRefusal(val text: String) {
        VOLTAGE_LOW("pin 16 below the vehicle window"),
        VOLTAGE_HIGH("pin 16 above the vehicle window"),
        VOLTAGE_UNREADABLE("pin 16 voltage unreadable"),
        FIRMWARE("adapter firmware not accepted"),
    }

    /** Counters of the current or last session; no message content. */
    data class Diagnostics(
        /** The adapter returned a command number at least once (D1). */
        val adapterNumbersReplies: Boolean,
        val strayReplies: Int,
        val staleRepliesDropped: Int,
        val noiseBytes: Long,
        /** Records dropped, by "channel/status". */
        val droppedRecords: Map<String, Int>,
        val foreignRecords: Int,
        val incompleteMessages: Int,
        /** Records dropped because nobody polled the channel. */
        val queueOverflows: Int,
    )

    /**
     * One adapter command. [prefix] are the reply tokens that must repeat the request,
     * [values] the number of result tokens after them (null: free text, `ati`).
     */
    private class Command(
        val line: String,
        val verb: Char,
        val prefix: List<String> = emptyList(),
        val values: Int? = 0,
        val numbered: Boolean = true,
        val payload: ByteArray = ByteArray(0),
        val waitMs: Long? = null,
    )

    private class Channel(protocolId: Int) {
        val assembler = OpenPortCanAssembler(protocolId)
        val queue = ArrayDeque<OpenPortCanRecord>()
    }

    private val guard = OpenPortCanCommandGuard(dialect, mode != Mode.NO_TRANSMIT, policy, vehicle, makerPairs)

    /** Fair: a poll that takes it again for its next slice queues behind whoever is waiting. */
    private val lock = ReentrantLock(true)
    private val inBuf = ByteArray(4096)

    private var io: OpenPortCanGuardIo? = null
    private var decoder = OpenPortCanStreamDecoder()
    private val channels = LinkedHashMap<Int, Channel>()
    private var seq = OpenPortCanCommandGuard.FIRST_SEQ
    private var gone = false
    private var outOfSync = false
    private var numbersReplies = false
    private var strayReplies = 0
    private var staleReplies = 0
    private var foreignRecords = 0
    private var queueOverflows = 0
    private var incompleteMessages = 0
    private val droppedRecords = LinkedHashMap<String, Int>()
    private val safetyCloses = LinkedHashMap<String, OpenPortCloseAck>()

    override val deliversWholeMessages: Boolean get() = true

    /** Open, not disconnected and every command so far answered. */
    val usable: Boolean get() = lock.withLock { io != null && !gone && !outOfSync }

    /** A pin 16 reading of this session was above the adapter-only limit. */
    @Volatile
    var vehicleSuspected = false
        private set

    /** Vehicle mode: why this session stopped, or null. */
    @Volatile
    var vehicleRefusal: VehicleRefusal? = null
        private set

    /**
     * Result of each cleanup command of the last session, in order (e.g. `atc5` → ACKED),
     * including channels closed earlier because of the pin 16 rule.
     */
    @Volatile
    var closeReport: Map<String, OpenPortCloseAck> = emptyMap()
        private set

    /** Writes of the current or last session by verb (a snapshot survives [close]). */
    var sentCounts: Map<String, Int> = emptyMap()
        get() = lock.withLock { io?.sentCounts ?: field }
        private set

    fun diagnostics(): Diagnostics = lock.withLock {
        val dropped = LinkedHashMap(droppedRecords)
        for ((id, ch) in channels) addDropped(dropped, id, ch)
        Diagnostics(
            numbersReplies, strayReplies, staleReplies, decoder.noiseBytes, dropped, foreignRecords,
            incompleteMessages + channels.values.sumOf { it.assembler.incompleteMessages }, queueOverflows,
        )
    }

    // ---- session ---------------------------------------------------------------------------

    /** `\r\n\r\n`, `ati`, `atr 16`, `ata`. Opens no channel. */
    override fun open(): String = lock.withLock {
        if (io != null) throw J2534Exception(S.ERR_DEVICE_IN_USE, "wire already open")
        val pipe = try {
            ioFactory.open()
        } catch (e: Exception) {
            throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "USB open failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        resetSession()
        // Below the guard: the authorization is the last thing looked at before the pipe.
        io = OpenPortCanGuardIo(if (authorization == null) pipe else RevocableBulkIo(pipe, authorization), guard)
        try {
            requireNotStopping()
            write(RESYNC)
            val firmware = execute(Command("ati", 'i', values = null, numbered = false, waitMs = timeouts.identifyMs)).joinToString(" ")
            if (vehicle && !FieldVehicleLimits.isAcceptedFirmware(firmware)) throw refuse(VehicleRefusal.FIRMWARE)
            readPin16()
            execute(CLOSE_ALL)
            firmware
        } catch (e: J2534Exception) {
            close()
            throw e
        }
    }

    private fun resetSession() {
        decoder = OpenPortCanStreamDecoder()
        channels.clear()
        droppedRecords.clear()
        safetyCloses.clear()
        gone = false
        outOfSync = false
        numbersReplies = false
        vehicleSuspected = false
        vehicleRefusal = null
        strayReplies = 0
        staleReplies = 0
        foreignRecords = 0
        queueOverflows = 0
        incompleteMessages = 0
    }

    /** `atc` for each open channel and `ata`, best effort ([closeReport]), then the USB pipe. */
    override fun close() = lock.withLock {
        val pipe = io ?: return
        val report = LinkedHashMap(safetyCloses)
        for (id in channels.keys.toList()) {
            report["atc$id"] = cleanup(closeCommand(id))
            forgetChannel(id)
        }
        report["ata"] = cleanup(CLOSE_ALL)
        closeReport = report
        sentCounts = pipe.sentCounts
        io = null
        try { pipe.close() } catch (_: Exception) { /* released as far as possible */ }
    }

    private fun cleanup(command: Command): OpenPortCloseAck {
        if (gone) return OpenPortCloseAck.NOT_SENT
        val trusted = !outOfSync
        return try {
            val refused = request(command, cleanup = true).refusal != null
            if (!trusted) OpenPortCloseAck.UNCONFIRMED else if (refused) OpenPortCloseAck.REFUSED else OpenPortCloseAck.ACKED
        } catch (_: J2534Exception) {
            OpenPortCloseAck.FAILED
        }
    }

    // ---- OpenPortCanWire -------------------------------------------------------------------

    /**
     * An already open protocol is asked for again on purpose: refusing it (error 20) is the
     * adapter's answer, not an assumption of this class.
     */
    override fun openChannel(protocolId: Int, flags: Int, baudRate: Int): Unit = lock.withLock {
        requireOpen()
        if (protocolId != J2534Protocol.CAN && protocolId != J2534Protocol.ISO15765) {
            throw J2534Exception(S.ERR_INVALID_PROTOCOL_ID, "${J2534Protocol.name(protocolId)}: CAN and ISO15765 only")
        }
        if (baudRate !in BIT_RATES) throw J2534Exception(S.ERR_INVALID_BAUDRATE, "$baudRate not in $BIT_RATES")
        if (vehicle && (protocolId != J2534Protocol.ISO15765 || flags != 0 || baudRate != VEHICLE_BIT_RATE)) {
            throw J2534Exception(S.ERR_NOT_SUPPORTED, "vehicle mode: ISO15765 at $VEHICLE_BIT_RATE bit/s with 11-bit ids only")
        }
        requireVoltage()
        execute(Command("ato$protocolId $flags $baudRate 0", 'o'))
        channels.getOrPut(protocolId) { Channel(protocolId) }
        Unit
    }

    override fun closeChannel(protocolId: Int): Unit = lock.withLock {
        requireOpen()
        if (!channels.containsKey(protocolId)) return
        execute(closeCommand(protocolId))
        forgetChannel(protocolId)
    }

    override fun startFilter(protocolId: Int, type: Int, txFlags: Int, mask: ByteArray, pattern: ByteArray, flowControl: ByteArray?): Int =
        lock.withLock {
            channel(protocolId)
            val payload = mask + pattern + (flowControl ?: ByteArray(0))
            // The adapter reads <len> bytes per message whatever follows; a mismatch derails its parser.
            if (mask.size != ID_BYTES || pattern.size != ID_BYTES || (flowControl != null && flowControl.size != ID_BYTES)) {
                throw J2534Exception(S.ERR_INVALID_MSG, "filter messages must be the 4-byte CAN id")
            }
            val r = execute(Command("atf$protocolId $type $txFlags $ID_BYTES", 'f', listOf("$protocolId"), 1, payload = payload))
            number(r[0])
        }

    override fun stopFilter(protocolId: Int, adapterFilterId: Int): Unit = lock.withLock {
        channel(protocolId)
        execute(Command("atk$protocolId $adapterFilterId", 'o'))
        Unit
    }

    override fun transmit(protocolId: Int, txFlags: Int, data: ByteArray, budgetMs: Int): Unit = lock.withLock {
        val ch = channel(protocolId)
        if (budgetMs <= 0) throw J2534Exception(S.ERR_TIMEOUT, "transmit budget must be positive")
        val budget = minOf(budgetMs, OpenPortCanCommandGuard.MAX_BUDGET_US / 1000)
        val line = "att$protocolId ${data.size} $txFlags" + if (dialect.transmitBudget) " ${budget * 1000}" else ""
        // Without a budget field the adapter's own limit (about 1 s in the sources) applies.
        val wait = (if (dialect.transmitBudget) budget else maxOf(budget, ADAPTER_BUDGET_MS)) + timeouts.transmitGraceMs
        val command = Command(line, 'o', payload = data.copyOf(), waitMs = wait)
        requirePermitted(encode(command, OpenPortCanCommandGuard.FIRST_SEQ)) // a forbidden message costs no command at all
        requireVoltage()
        execute(command, beforeWrite = { ch.assembler.abandonPartials() })
        Unit
    }

    /**
     * Sends service 0x04, the only request here that changes something, once to each of [requestIds] until one
     * does not accept; [answer] waits for the answer of the unit just asked. The vehicle's voltage is checked
     * before each, as for every request.
     */
    internal fun clearFaults(permit: FaultClearPermit, requestIds: List<Int>, answer: (Int) -> FaultClearAnswer): List<FaultClearAnswer> {
        val answers = ArrayList<FaultClearAnswer>()
        guard.allowClear(permit, requestIds)
        try {
            for (id in requestIds) {
                val before = sentCounts[CLEAR_VERB]
                answers += try {
                    transmit(J2534Protocol.ISO15765, J2534TxFlags.ISO15765_FRAME_PAD, J2534CanData.build(id, ObdClearRequest.bytes()), CLEAR_BUDGET_MS)
                    answer(id)
                } catch (_: J2534Exception) {
                    if (sentCounts[CLEAR_VERB] == before) FaultClearAnswer.NOT_SENT else FaultClearAnswer.UNKNOWN
                }
                if (answers.last() != FaultClearAnswer.ACCEPTED) break
            }
        } finally {
            guard.endClear()
        }
        return answers
    }

    override fun poll(protocolId: Int, timeoutMs: Int): OpenPortCanRecord? {
        val deadline = clock.nowMs() + timeoutMs.coerceAtLeast(0)
        while (true) {
            lock.withLock {
                val ch = channel(protocolId)
                ch.queue.removeFirstOrNull()?.let { return it }
                if (gone) throw disconnected()
                val left = deadline - clock.nowMs()
                receive(left.coerceIn(1L, timeouts.readSliceMs.toLong()).toInt())
                drainDecoder { strayReplies++ }
                ch.queue.removeFirstOrNull()?.let { return it }
                if (deadline - clock.nowMs() <= 0) return null
            }
        }
    }

    override fun setConfig(protocolId: Int, parameter: Int, value: Int): Unit = lock.withLock {
        channel(protocolId)
        requireSetting(protocolId, parameter)
        if (!OpenPortCanCommandGuard.isSettingValue(parameter, value)) throw J2534Exception(S.ERR_INVALID_IOCTL_VALUE, "0x%X = $value".format(parameter))
        execute(Command("ats$protocolId $parameter $value", 'o', numbered = false))
        Unit
    }

    /** Reads one of [OpenPortCanCommandGuard.SETTINGS] back from the adapter (`atg`). */
    fun readConfig(protocolId: Int, parameter: Int): Int = lock.withLock {
        channel(protocolId)
        requireSetting(protocolId, parameter)
        number(execute(Command("atg$protocolId $parameter", 'g', listOf("$protocolId", "$parameter"), 1))[0])
    }

    override fun readBatteryMillivolts(): Int? = lock.withLock {
        requireOpen()
        readPin16()
    }

    // ---- commands --------------------------------------------------------------------------

    private fun closeCommand(protocolId: Int) = Command("atc$protocolId", 'o')

    /**
     * Null only when the adapter refuses or answers nonsense; a dead link throws. A reading above
     * the limit closes every open channel, whoever asked for it.
     */
    private fun readPin16(): Int? {
        val mv = request(Command("atr 16", 'r', listOf("16"), 1)).values?.first()?.toIntOrNull()?.takeIf { it in 0..MAX_PLAUSIBLE_MV }
        if (mv != null && if (vehicle) !FieldVehicleLimits.isVehicleVoltage(mv) else mv > OpenPortSession.VEHICLE_ABSENT_MAX_MV) {
            if (!vehicle) vehicleSuspected = true
            closeChannelsForSafety()
        }
        return mv
    }

    /** Records why the vehicle mode stops; the exception is for the operation at hand. */
    private fun refuse(why: VehicleRefusal): J2534Exception {
        vehicleRefusal = why
        return J2534Exception(S.ERR_FAILED, "${why.text}; not sent")
    }

    /**
     * Passes only when pin 16 reads right now what [mode] demands: low without a vehicle, inside
     * the vehicle window with one. Otherwise all channels are closed and it throws.
     */
    private fun requireVoltage() {
        requireLink() // already stopped: only [close] may still send
        val mv = try {
            readPin16()
        } catch (e: J2534Exception) {
            closeChannelsForSafety()
            throw e
        }
        if (mv == null) {
            closeChannelsForSafety()
            if (vehicle) throw refuse(VehicleRefusal.VOLTAGE_UNREADABLE)
            throw J2534Exception(S.ERR_FAILED, "pin 16 voltage unreadable; not sent, channels closed (adapter only)")
        }
        if (vehicle) {
            if (mv < FieldVehicleLimits.MIN_VEHICLE_MV) throw refuse(VehicleRefusal.VOLTAGE_LOW)
            if (!FieldVehicleLimits.isVehicleVoltage(mv)) throw refuse(VehicleRefusal.VOLTAGE_HIGH)
            return
        }
        if (mv > OpenPortSession.VEHICLE_ABSENT_MAX_MV) {
            throw J2534Exception(S.ERR_FAILED, "pin 16 reads $mv mV: a vehicle may be connected; not sent, channels closed (adapter only)")
        }
    }

    /** Best effort. A channel whose close was not confirmed stays listed, so [close] tries again. */
    private fun closeChannelsForSafety() {
        for (id in channels.keys.toList()) {
            val ack = cleanup(closeCommand(id))
            if (ack != OpenPortCloseAck.ACKED) continue
            safetyCloses["atc$id"] = ack
            forgetChannel(id)
        }
    }

    private fun requireSetting(protocolId: Int, parameter: Int) {
        if (protocolId != J2534Protocol.ISO15765 || parameter !in OpenPortCanCommandGuard.SETTINGS) {
            throw J2534Exception(S.ERR_NOT_SUPPORTED, "parameter 0x%X on ${J2534Protocol.name(protocolId)}".format(parameter))
        }
    }

    private fun number(token: String): Int =
        token.toIntOrNull()?.takeIf { it >= 0 } ?: throw J2534Exception(S.ERR_FAILED, "adapter answered with an unusable number")

    /** Result tokens of a success reply, or the code of an `are <code>` (then [values] is null). */
    private class Answer(val values: List<String>?, val refusal: Int?)

    /** [request] for commands whose refusal is an error of the caller's operation. */
    private fun execute(c: Command, beforeWrite: () -> Unit = {}): List<String> {
        val a = request(c, beforeWrite = beforeWrite)
        return a.values ?: throw J2534Exception(
            a.refusal?.takeIf { it in S.ERR_NOT_SUPPORTED..S.ERR_INVALID_DEVICE_ID } ?: S.ERR_FAILED,
            "${name(c)} refused by the adapter (error ${a.refusal})",
        )
    }

    /** Sends [c] and waits for its reply; throws when nothing was sent or nothing came back. */
    private fun request(c: Command, cleanup: Boolean = false, beforeWrite: () -> Unit = {}): Answer {
        requireLink(cleanup)
        val number = if (c.numbered && dialect.numbersCommands) nextSeq() else null
        val bytes = encode(c, number)
        requirePermitted(bytes) // before the link is touched at all
        dropStaleReplies()
        // Last look before the write. The link stays good, so that it can still be closed.
        if (c.line != "ata" && !c.line.startsWith("atc")) requireNotStopping()
        beforeWrite()
        write(bytes)
        val waitMs = c.waitMs ?: timeouts.commandMs
        val deadline = clock.nowMs() + waitMs
        while (true) {
            var answer: Answer? = null
            drainDecoder { r ->
                val values = if (answer == null) match(c, number, r) else null
                when {
                    values == null -> strayReplies++
                    r.verb == 'e' -> answer = Answer(null, values[0].toIntOrNull() ?: S.ERR_FAILED)
                    else -> answer = Answer(values, null)
                }
            }
            answer?.let { return it }
            val left = deadline - clock.nowMs()
            if (left <= 0) {
                outOfSync = true
                throw J2534Exception(S.ERR_TIMEOUT, "no reply to ${name(c)} within $waitMs ms")
            }
            receive(minOf(left, timeouts.readSliceMs.toLong()).toInt())
        }
    }

    /**
     * Result tokens when [r] answers [c] (sent as [number]), else null. A reply is recognised by
     * its verb, the repeated arguments and the token count: with one token more than expected the
     * last must be the command number. `arf` / `arg` end in 0 when no number was understood.
     */
    private fun match(c: Command, number: Int?, r: OpenPortCanEvent.Reply): List<String>? {
        val error = r.verb == 'e'
        if (!error && r.verb != c.verb) return null
        val values = if (error) 1 else c.values ?: return r.tokens.takeIf { it.isNotEmpty() }
        val prefix = if (error) emptyList() else c.prefix
        if (r.tokens.size < prefix.size || r.tokens.subList(0, prefix.size) != prefix) return null
        val rest = r.tokens.drop(prefix.size)
        if (number != null && rest.size == values + 1 && rest.last() == number.toString()) {
            numbersReplies = true
            return rest.dropLast(1)
        }
        if (number != null && numbersReplies) return null
        val zeroTail = !error && prefix.isNotEmpty() && c.verb != 'r'
        return when {
            rest.size == values -> rest
            zeroTail && rest.size == values + 1 && rest.last() == "0" -> rest.dropLast(1)
            else -> null
        }
    }

    private fun encode(c: Command, number: Int?): ByteArray {
        val seqText = if (number != null && c.numbered && dialect.numbersCommands) " $number" else ""
        return "${c.line}$seqText\r\n".toByteArray(Charsets.US_ASCII) + c.payload
    }

    private fun requirePermitted(bytes: ByteArray) {
        (guard.check(bytes) as? OpenPortCanCommandGuard.Verdict.Refused)?.let { throw J2534Exception(S.ERR_INVALID_MSG, "not sent: ${it.reason}") }
    }

    private fun name(c: Command) = c.line.substringBefore(' ')

    private fun nextSeq(): Int {
        val s = seq
        seq = if (seq >= OpenPortCanCommandGuard.LAST_SEQ) OpenPortCanCommandGuard.FIRST_SEQ else seq + 1
        return s
    }

    // ---- USB -------------------------------------------------------------------------------

    /** Line and payload in one write: a payload sent separately is misparsed. */
    private fun write(bytes: ByteArray) {
        val n = io!!.bulkOut(bytes, timeouts.commandMs.toInt())
        if (n != bytes.size) {
            gone = true
            throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "USB write failed ($n of ${bytes.size} bytes)")
        }
    }

    /** One bulk read; true when bytes arrived. */
    private fun receive(timeoutMs: Int): Boolean {
        val n = io!!.bulkIn(inBuf, timeoutMs)
        if (n < 0) {
            gone = true
            throw disconnected()
        }
        if (n > 0) decoder.feed(inBuf, n)
        return n > 0
    }

    /** Drops replies nobody waits for any more (bounded); records are kept. */
    private fun dropStaleReplies() {
        var reads = 0
        do {
            drainDecoder { staleReplies++ }
        } while (reads++ < MAX_STALE_READS && receive(1))
        drainDecoder { staleReplies++ }
    }

    /** Files every decoded record under its channel and hands replies to [onReply]. */
    private fun drainDecoder(onReply: (OpenPortCanEvent.Reply) -> Unit) {
        while (true) {
            when (val ev = decoder.next() ?: return) {
                is OpenPortCanEvent.Reply -> onReply(ev)
                is OpenPortCanEvent.Foreign -> foreignRecords++
                is OpenPortCanEvent.Record -> {
                    val ch = channels[ev.channel]
                    val rec = if (ch == null) { foreignRecords++; null } else ch.assembler.accept(ev)
                    if (rec != null) {
                        if (ch!!.queue.size >= MAX_QUEUE) { ch.queue.removeFirst(); queueOverflows++ }
                        ch.queue.addLast(rec)
                    }
                }
            }
        }
    }

    // ---- state -----------------------------------------------------------------------------

    private fun requireLink(cleanup: Boolean = false) {
        requireOpen()
        if (gone) throw disconnected()
        if (outOfSync && !cleanup) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "link out of sync after an unanswered command; reopen")
    }

    private fun requireNotStopping() {
        if (authorization?.isStopping == true) throw J2534Exception(S.ERR_FAILED, "stopping; not sent")
    }

    private fun requireOpen() {
        if (io == null) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "wire not open")
    }

    private fun channel(protocolId: Int): Channel {
        requireOpen()
        return channels[protocolId] ?: throw J2534Exception(S.ERR_INVALID_CHANNEL_ID, "${J2534Protocol.name(protocolId)} channel not open")
    }

    private fun forgetChannel(id: Int) {
        val ch = channels.remove(id) ?: return
        addDropped(droppedRecords, id, ch)
        incompleteMessages += ch.assembler.incompleteMessages
    }

    private fun addDropped(into: MutableMap<String, Int>, id: Int, ch: Channel) {
        for ((status, n) in ch.assembler.droppedByStatus) into.merge("$id/%02X".format(status), n, Int::plus)
    }

    private fun disconnected() = J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter disconnected")

    companion object {
        /** The adapter does not check the bit rate; a wrong one disturbs the bus (D7). */
        @JvmField
        val BIT_RATES: Set<Int> = setOf(500_000, 250_000)

        /** The only one the vehicle mode opens. */
        const val VEHICLE_BIT_RATE = 500_000
        private const val ID_BYTES = 4
        private const val CLEAR_VERB = "att6"
        private const val CLEAR_BUDGET_MS = 300
        private const val ADAPTER_BUDGET_MS = 1_000
        private const val MAX_PLAUSIBLE_MV = 60_000
        private const val MAX_STALE_READS = 16
        private const val MAX_QUEUE = 4_096
        private val RESYNC = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        private val CLOSE_ALL = Command("ata", 'o')
    }
}

/** Behaves like an unplugged adapter from the moment [authorization] is revoked: no byte out, none in. */
private class RevocableBulkIo(private val inner: UsbBulkIo, private val authorization: VehicleOpenAuthorization) : UsbBulkIo {
    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int = if (authorization.isRevoked) -1 else inner.bulkOut(bytes, timeoutMs)
    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = if (authorization.isRevoked) -1 else inner.bulkIn(buffer, timeoutMs)
    override fun close() = inner.close()
}
