package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearAnswer
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.ObdClearRequest
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Whether a line is verified through the adapter's echo before the CR that executes it.
 *
 * Why: a request is plain text without checksum. If one character is lost on its way into the
 * adapter, another valid request can remain: `0142` (module voltage) without its `1` is
 * `042`, which an adapter that accepts a response count reads as service 04, *clear DTCs*.
 * No check on our side of the wire can see that, only the echo can. Cost: one extra round trip.
 */
enum class EchoInterlock {
    /** Default. [Elm327Session.start] fails when the adapter does not echo character by character. */
    REQUIRED,

    /** Use it when it works, otherwise go on without. */
    IF_AVAILABLE,

    /** Echo off, faster. Only for links and adapters known not to lose input characters. */
    OFF,
}

/** Host-side settings. Times are waiting limits, not delays, unless stated. */
class Elm327Config @JvmOverloads constructor(
    /** Null = the adapter searches (`AT SP 0`); otherwise only this protocol is tried. */
    val protocol: Elm327Protocol? = null,
    val echoInterlock: EchoInterlock = EchoInterlock.REQUIRED,
    /** `AT ST` in units of 4 ms (1..255): how long the adapter waits for the ECU. */
    val adapterTimeoutUnits: Int = 0x32,
    /** `AT AT`: 0 fixed, 1 adaptive (adapter default), 2 aggressive. */
    val adaptiveTiming: Int = 1,
    val commandTimeoutMs: Int = 1_000,
    val resetTimeoutMs: Int = 4_000,
    /** Until `>` for a request; doubled after each miss up to [maxRequestTimeoutMs], restored by answers. */
    val requestTimeoutMs: Int = 1_500,
    val maxRequestTimeoutMs: Int = 6_000,
    /** Replaces [requestTimeoutMs] while the adapter searches or initialises a K-Line. */
    val searchTimeoutMs: Int = 20_000,
    /** A single write that takes longer closes the link: SPP and TCP writes have no limit of their own. */
    val writeTimeoutMs: Int = 5_000,
    /** The line must be silent this long to count as quiet. */
    val quietMs: Int = 60,
    val resyncAttempts: Int = 3,
    /**
     * K-Line only: go on although the adapter refuses `AT SW 00` and thus sends its own
     * keep-alive messages, which no policy of ours sees.
     */
    val allowAdapterKeepAlive: Boolean = false,
    /** When nothing answers `01 00`: ask the same over UDS (J1979-2), on 500 kbit/s CAN. The policy must allow it. */
    val tryObdOnUds: Boolean = false,
    /** J1939: no request is ever sent, not even an opening one; [Elm327Session.listen] is all the session can do. */
    val listenOnly: Boolean = false,
) {
    init {
        require(!listenOnly || protocol == null && !tryObdOnUds) { "a listening session has its own protocol" }
        require(protocol != Elm327Protocol.J1939) { "J1939 needs listenOnly" }
        require(adapterTimeoutUnits in 1..255) { "adapterTimeoutUnits must be 1..255" }
        require(adaptiveTiming in 0..2) { "adaptiveTiming must be 0..2" }
        require(commandTimeoutMs > 0 && resetTimeoutMs > 0 && requestTimeoutMs > 0 && maxRequestTimeoutMs >= requestTimeoutMs && searchTimeoutMs > 0 && quietMs > 0 && writeTimeoutMs > 0 && resyncAttempts > 0) { "invalid timing" }
    }

    /** The same times and checks for another use of the adapter. */
    internal fun derived(listen: Boolean) = Elm327Config(
        if (listen) null else protocol, echoInterlock, adapterTimeoutUnits, adaptiveTiming, commandTimeoutMs, resetTimeoutMs, requestTimeoutMs, maxRequestTimeoutMs,
        searchTimeoutMs, writeTimeoutMs, quietMs, resyncAttempts, allowAdapterKeepAlive, tryObdOnUds = false, listenOnly = listen,
    )
}

/** What the adapter was observed to do. The version string is never used to decide anything. */
data class Elm327Info(
    /** Answer to `AT I`, for display only; clones print arbitrary versions. */
    val identity: String,
    val protocol: Elm327Protocol,
    /** ECUs that answered the opening request (CAN ids or K-Line addresses); empty without headers. */
    val ecus: List<Int>,
    val headersShown: Boolean,
    /** How many units answered the opening request; known without headers too. */
    val responders: Int,
    /** False: a restart shows by its text only, so any doubt about synchronisation ends the session. */
    val restartProof: Boolean,
    val echoInterlock: Boolean,
    /** Optional commands answered with `?`. */
    val refusedCommands: Set<String>,
    /** The car answers mode 01 values as UDS identifiers only ([io.github.zawa356.romlogger.j2534.obd.ObdOnUds]). */
    val obdOnUds: Boolean = false,
)

/** Result of a setting command. */
enum class Elm327SettingResult { OK, NOT_SUPPORTED, REFUSED, FAILED }

/**
 * Speaks the ELM327 text protocol over a [ByteStreamLink], read-only except for [clearFaults].
 *
 * Synchronisation: the adapter answers one line at a time and ends every answer with `>`.
 * A request is written only in a proven idle state. Whenever that is in doubt (no prompt,
 * unparseable text, bytes nobody asked for) the session [resynchronises][resync]: it sends one
 * space, which interrupts a running request but executes nothing when idle (a CR would repeat
 * the last command), then `AT I`, and discards everything up to the known identity text. The
 * adapter works strictly in order, so an answer to an earlier request cannot come after it. If
 * that fails, the session closes the link and stays [failed]; the caller opens a new one.
 *
 * Restarts: a restarted adapter has lost every setting (headers, addressing, K-Line keep-alive
 * off) and its start-up text is the same as its answer to `AT I`. The session therefore sets
 * linefeeds (`AT L`) to the opposite of what the adapter does after a reset: from then on every
 * answer shows by its line ends whether the settings still hold. Answers in the reset form end
 * the session. An adapter that does not follow `AT L` offers no such proof; there every doubt
 * that would need a resynchronisation ends the session instead.
 *
 * Not thread-safe, except [close]. The session owns [link].
 */
class Elm327Session @JvmOverloads constructor(
    private val link: ByteStreamLink,
    private val config: Elm327Config = Elm327Config(),
    private val policy: Elm327RequestPolicy = Elm327RequestPolicy.STANDARD_OBD,
) : AutoCloseable {

    private enum class State { NEW, STARTING, READY, FAILED, CLOSED }

    /** Internal: the link broke or synchronisation could not be restored. */
    private class Down(val error: Elm327Error, message: String) : Exception(message)

    @Volatile
    private var state = State.NEW
    private val inbox = StringBuilder()
    private val buffer = ByteArray(512)
    private var identity: String? = null
    private var interlock = false
    private var requestTimeout = config.requestTimeoutMs
    private var answersInTime = 0
    private val refused = sortedSetOf<String>()

    /** Line ends with linefeed = settings in effect; null = the adapter offers no such proof. */
    private var linefeeds: Boolean? = null

    /** From the first volatile setting on, synchronisation without proof of the settings is worthless. */
    private var configured = false

    /** Facts found by [start]; null before. */
    var info: Elm327Info? = null
        private set

    /** The pair in effect; null = the adapter's defaults, i.e. the functional OBD id. */
    var address: Elm327Address? = null
        private set

    /**
     * False while the adapter's addressing is not exactly [address]: a change was refused half
     * way or its outcome is unknown. No request is sent until [select] succeeds.
     */
    private var addressed = true

    // What the adapter is known to be set to; null = default (0 for the mode) or unknown, i.e. send it again.
    private var headerSet: String? = null
    private var filterSet: String? = null
    private var flowIdSet: String? = null
    private var flowDataSet: String? = null
    private var extensionSet: String? = "ATCEA"
    private var flowModeSet: String? = "ATFCSM0"

    /** `AT SH`, `AT CRA`, `AT FC`: groups the adapter answered with `?`; not tried again. */
    private val refusedGroups = HashSet<String>()

    private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "elm327-write-limit").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
        // Whoever closes only the link must not leave a thread behind.
        setKeepAliveTime(1, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    val ready: Boolean get() = state == State.READY
    val failed: Boolean get() = state == State.FAILED

    /** What ended the session (the first cause), or null while it lives or was closed by the caller. */
    @Volatile
    var endError: Elm327Error? = null
        private set

    /** Successful resynchronisations so far, for diagnostics. */
    var resyncs = 0
        private set

    // ---- start -----------------------------------------------------------------------------

    /**
     * Restarts the adapter chip, applies the settings, connects to the bus with the request
     * `01 00` and finds out what the adapter really does. On failure the link is closed.
     */
    @Throws(Elm327Exception::class)
    fun start(): Elm327Info {
        check(state == State.NEW) { "start() can be called once" }
        state = State.STARTING
        try {
            return doStart().also {
                info = it
                state = State.READY
            }
        } catch (e: Down) {
            fail(e.error)
            throw Elm327Exception(e.error, e.message ?: "start failed")
        } catch (e: IOException) {
            fail(Elm327Error.LINK_LOST)
            throw Elm327Exception(Elm327Error.LINK_LOST, "link lost while starting")
        }
    }

    /**
     * Instead of [start]: restarts the adapter chip and returns its version text. Writes `ATZ` and
     * `ATI` only, besides the characters that interrupt or cancel what an earlier user left in the
     * adapter's input; nothing reaches the vehicle. The link is closed in any case.
     */
    @Throws(Elm327Exception::class)
    fun identify(): String {
        check(state == State.NEW) { "the session is in use" }
        state = State.STARTING
        try {
            interrupt()
            if (!(1..2).any { restart() }) throw Down(Elm327Error.NO_PROMPT, "no prompt after reset; not an ELM327-like adapter?")
            drain(config.quietMs)
            return (1..2).firstNotNullOfOrNull {
                plain("ATI", config.commandTimeoutMs)?.let { t -> Elm327ReplyParser.lines(t, "ATI").lastOrNull() }?.takeIf { l -> l != "?" }
            } ?: throw Down(Elm327Error.NO_PROMPT, "the adapter does not identify itself")
        } catch (e: Down) {
            fail(e.error)
            throw Elm327Exception(e.error, e.message ?: "identification failed")
        } catch (e: IOException) {
            fail(Elm327Error.LINK_LOST)
            throw Elm327Exception(Elm327Error.LINK_LOST, "link lost while identifying")
        } finally {
            close()
        }
    }

    private fun doStart(): Elm327Info {
        interrupt()
        // The first line may be spoiled by what an earlier user left in the adapter's input.
        if (!(1..2).any { restart() }) throw Down(Elm327Error.NO_PROMPT, "no prompt after reset; not an ELM327-like adapter?")
        drain(config.quietMs)
        // After a reset the echo is on. `ATE1` is sent only if needed: damaged to `E1` it would be a request.
        if (config.echoInterlock == EchoInterlock.OFF) plain("ATE0", config.commandTimeoutMs)
        var afterReset: Boolean? = null
        val id = (1..2).firstNotNullOfOrNull {
            plain("ATI", config.commandTimeoutMs)?.also { t -> afterReset = lineEnd(t) }?.let { t -> Elm327ReplyParser.lines(t, "ATI").lastOrNull() }?.takeIf { l -> l != "?" }
        } ?: throw Down(Elm327Error.NO_PROMPT, "the adapter does not identify itself")
        // The marker must be impossible to confuse with an answer.
        if (id.length < 4 || id.all { it in "0123456789ABCDEF:" } || id == "OK") throw Down(Elm327Error.UNPARSEABLE, "the adapter's identity text cannot serve as a marker")
        identity = id
        if (config.echoInterlock != EchoInterlock.OFF) {
            interlock = echoes(id)
            if (!interlock) {
                plain("ATE1", config.commandTimeoutMs)
                interlock = echoes(id)
            }
            if (!interlock) {
                if (config.echoInterlock == EchoInterlock.REQUIRED) throw Down(Elm327Error.ECHO_MISMATCH, "the adapter does not echo input before CR; requests cannot be verified")
                resyncOrThrow()
            }
        }

        // First of all settings: whatever restarts the adapter later also undoes this one.
        val inEffect = afterReset?.not() ?: false
        val accepted = setting(if (inEffect) "ATL1" else "ATL0")
        if (accepted && afterReset != null) {
            val t = exchange("ATI", config.commandTimeoutMs)
            if (t != null && Elm327ReplyParser.lines(t, "ATI").lastOrNull() == id && lineEnd(t) == inEffect) linefeeds = inEffect
        }
        configured = true
        listOf("ATH1", "ATS0", "ATM0", "ATAL", "ATCAF1", "ATAT${config.adaptiveTiming}", "ATST%02X".format(config.adapterTimeoutUnits)).forEach { setting(it) }
        val keepAliveOff = setting("ATSW00")
        if (config.listenOnly) return listening(id)
        val fixed = config.protocol
        if (!setting(if (fixed == null) "ATSP0" else "ATTP${fixed.number}")) throw Down(Elm327Error.NOT_UNDERSTOOD, "the adapter refuses the protocol setting")

        val opening = byteArrayOf(0x01, 0x00)
        // The first request decides the protocol, so the policy sees "unknown" in automatic mode.
        Elm327Allowlist.checkRequest(opening, Elm327Destination(fixed, true, null), policy)
            ?.let { throw Down(Elm327Error.REFUSED, "the policy refuses the opening request: $it") }
        val text = exchange("0100", config.searchTimeoutMs) ?: throw Down(Elm327Error.NO_PROMPT, "no end of the protocol search")
        val lines = Elm327ReplyParser.lines(text, "0100")
        Elm327ReplyParser.errorIn(lines, identity)?.let {
            if (config.tryObdOnUds && fixed == null && (it.error == Elm327Error.UNABLE_TO_CONNECT || it.error == Elm327Error.NO_DATA)) openObdOnUds(id)?.let { i -> return i }
            throw Down(it.error, "opening request: ${it.detail}")
        }
        val protocol = describeProtocol(fixed)
        if (protocol.isKLine && !keepAliveOff && !config.allowAdapterKeepAlive) {
            throw Down(Elm327Error.REFUSED, "the adapter cannot switch off its own K-Line keep-alive messages")
        }

        // Behaviour, not the `OK`, decides whether headers are really shown.
        fun answers(r: Elm327Reply) = (r as? Elm327Reply.Messages)?.messages?.takeIf { m -> m.all { it.payload.size == 6 && it.payload[0] == 0x41.toByte() && it.payload[1] == 0.toByte() } }
        val withHeaders = answers(Elm327ReplyParser.parse(lines, protocol.framing, headers = true, identity))
        val headers = withHeaders != null
        val senders = withHeaders.orEmpty().mapNotNull { it.ecu }.distinct()
        if (!headers) {
            // Several ECUs may have answered the functional request; each line must be a whole answer.
            val whole = Regex("(SEARCHING\\.*|BUSINIT:\\.*(OK)?)?(4100[0-9A-F]{8})?")
            if (lines.none { "4100" in it } || !lines.all { whole.matches(it) }) throw Down(Elm327Error.UNPARSEABLE, "the answer to the opening request is not understood")
        }
        return Elm327Info(id, protocol, senders, headers, if (headers) senders.size else lines.count { "4100" in it }, linefeeds != null, interlock, refused.toSet())
    }

    /** The adapter is told to be silent on the bus before it is told which bus it is. */
    private fun listening(id: String): Elm327Info {
        // Listening for something nobody sends is normal here and ends with a resynchronisation, which needs this proof.
        if (linefeeds == null) throw Down(Elm327Error.REFUSED, "the adapter does not support AT L, which listening needs")
        for (line in listOf("ATCSM1", "ATTPA", "ATJHF0")) if (!setting(line)) throw Down(Elm327Error.REFUSED, "the adapter cannot listen to J1939 without taking part")
        return Elm327Info(id, Elm327Protocol.J1939, emptyList(), true, 0, linefeeds != null, interlock, refused.toSet())
    }

    /** The first bus on which `22 F4 00` is answered, or null. */
    private fun openObdOnUds(id: String): Elm327Info? {
        val opening = byteArrayOf(0x22, 0xF4.toByte(), 0x00)
        for (p in listOf(Elm327Protocol.CAN_11BIT_500K, Elm327Protocol.CAN_29BIT_500K)) {
            if (Elm327Allowlist.checkRequest(opening, Elm327Destination(p, true, null), policy) != null) return null
            if (!setting("ATTP${p.number}")) return null
            val text = exchange("22F400", config.requestTimeoutMs) ?: continue
            val reply = Elm327ReplyParser.parse(Elm327ReplyParser.lines(text, "22F400"), p.framing, headers = true, identity)
            if (reply is Elm327Reply.Failed && reply.error.resync) resyncOrThrow()
            val senders = (reply as? Elm327Reply.Messages)?.messages.orEmpty()
                .filter { m -> m.payload.size == 7 && m.payload[0] == 0x62.toByte() && m.payload[1] == 0xF4.toByte() && m.payload[2] == 0.toByte() }.mapNotNull { it.ecu }.distinct()
            if (senders.isNotEmpty()) return Elm327Info(id, p, senders, true, senders.size, linefeeds != null, interlock, refused.toSet(), obdOnUds = true)
        }
        return null
    }

    /**
     * `AT Z`, before anything is known about the adapter. Its input may still hold the start of
     * a line from an earlier connection, which a CR would execute if `ATZ` itself got lost. If
     * it echoes, the letters must be seen first; if it stays silent (echo off), that remains
     * unproven. Late prompts and messages of the adapter are ignored. True when it was reset;
     * false when another attempt makes sense.
     */
    private fun restart(): Boolean {
        write("ATZ")
        if (config.echoInterlock != EchoInterlock.OFF) {
            // What the adapter prints ends with a line end or prompt, an echo does not.
            fun echo() = inbox.substring(inbox.indexOfLast { it in "\r\n>" } + 1).uppercase()
            val deadline = System.nanoTime() + config.commandTimeoutMs * NS
            while ('Z' !in echo()) {
                val left = remaining(deadline)
                if (left <= 0) break
                fill(left)
            }
            val seen = Elm327ReplyParser.lines(inbox.toString().replace('>', '\r'), null)
            val intact = echo().any { it in "TZ" }
            inbox.setLength(0)
            if (!intact) {
                if (seen.any { Elm327ReplyParser.errorIn(listOf(it), null) == null }) {
                    // Remains of the line, or text of unknown origin: cancel it with proof, or give up.
                    abortLine()
                    readToPrompt(config.commandTimeoutMs)
                    return false
                }
                // It has just been switched on: its input is empty and `ATZ` was lost.
                if (seen.any { Elm327ReplyParser.isRestart(it, null) }) return false
            }
        }
        write("\r")
        val deadline = System.nanoTime() + config.resetTimeoutMs * NS
        while (true) {
            val left = remaining(deadline)
            if (left <= 0) return false
            val last = Elm327ReplyParser.lines(readToPrompt(left) ?: return false, "ATZ").lastOrNull() ?: continue
            // Not understood = not reset; the line ends of what follows would prove nothing.
            if (last == "?") return false
            val message = Elm327ReplyParser.errorIn(listOf(last), null)
            if (message == null || message.error == Elm327Error.ADAPTER_RESET) return true
        }
    }

    /** Whether the adapter echoes `ATI` before its CR. No part of this line is a request, so the CR may follow anyway. */
    private fun echoes(id: String): Boolean {
        drain(config.quietMs)
        write("ATI")
        val seen = echoed("ATI")
        write("\r")
        val t = readToPrompt(config.commandTimeoutMs)
        return seen && t != null && Elm327ReplyParser.lines(t, null).lastOrNull() == id
    }

    private fun describeProtocol(fixed: Elm327Protocol?): Elm327Protocol {
        val text = exchange("ATDPN", config.commandTimeoutMs) ?: throw Down(Elm327Error.NO_PROMPT, "no answer to the protocol question")
        val l = Elm327ReplyParser.lines(text, "ATDPN").singleOrNull()
        if (l == "?" && fixed != null) return fixed
        // "A6": found automatically. A lone "A" would be J1939.
        val number = l?.takeIf { Regex("A?[0-9A-C]").matches(it) }?.last()
            ?: throw Down(Elm327Error.UNPARSEABLE, "the adapter does not name the protocol; set a fixed one")
        val p = Elm327Protocol.ofNumber(number)?.takeIf { it != Elm327Protocol.J1939 } ?: throw Down(Elm327Error.UNABLE_TO_CONNECT, "protocol $number is not supported by this client")
        if (fixed != null && p != fixed) throw Down(Elm327Error.UNPARSEABLE, "the adapter uses another protocol than requested")
        return p
    }

    /** One `AT` setting during start; false when the adapter answers `?`. */
    private fun setting(line: String): Boolean = when (command(line)) {
        Elm327SettingResult.OK -> true
        Elm327SettingResult.NOT_SUPPORTED -> false
        // One lost byte must not end the start; a second failure does.
        else -> when (command(line)) {
            Elm327SettingResult.OK -> true
            Elm327SettingResult.NOT_SUPPORTED -> false
            else -> throw Down(Elm327Error.UNPARSEABLE, "no usable answer to an adapter setting")
        }
    }

    /** Without the echo check a `?` may stand for a character lost on the way, so it takes [again] to believe it. */
    private fun command(line: String, pair: Elm327Address? = null, again: Boolean = !interlock): Elm327SettingResult {
        if (Elm327Allowlist.checkAt(line, pair, config.listenOnly) != null) return Elm327SettingResult.REFUSED
        val text = exchange(line, config.commandTimeoutMs) ?: return Elm327SettingResult.FAILED
        val lines = Elm327ReplyParser.lines(text, line)
        return when (lines.singleOrNull()) {
            "OK" -> Elm327SettingResult.OK
            "?" -> if (again) command(line, pair, again = false) else Elm327SettingResult.NOT_SUPPORTED.also { refused += line }
            else -> {
                resyncOrThrow()
                Elm327SettingResult.FAILED
            }
        }
    }

    // ---- requests ----------------------------------------------------------------------------

    /**
     * Sends one request and returns the complete answer(s) of all ECUs the adapter let
     * through, or one error. Answers are not matched to the request here: the payload names
     * its service and identifier and the caller must compare them (as `Obd2Client` does).
     */
    fun request(payload: ByteArray): Elm327Reply {
        val i = info
        if (state != State.READY || i == null) return Elm327Reply.Failed(Elm327Error.SESSION_DOWN, "session is not usable")
        if (!addressed) return Elm327Reply.Failed(Elm327Error.NOT_UNDERSTOOD, "the adapter's addressing is uncertain; request not sent")
        refusal(payload, address)?.let { return Elm327Reply.Failed(Elm327Error.REFUSED, it) }
        val line = payload.joinToString("") { "%02X".format(it) }
        return guarded { requestLine(line, i) }
    }

    /** The adapter shows each line before it is executed, so that a damaged one never is. */
    val verifiesInput: Boolean get() = interlock

    /**
     * Sends service 0x04, the only request of this class that changes something, once to each of [targets], or
     * once to every unit when the adapter cannot address one (null); [present] must then confirm. It is not in
     * [Elm327Allowlist] and no other method can send it. Needs [verifiesInput]. Ends the session.
     */
    internal fun clearFaults(permit: FaultClearPermit, targets: List<Elm327Address>?, present: Set<Int>): FaultClearAnswer {
        val i = info
        if (state != State.READY || i == null || !interlock || targets?.isEmpty() == true) return FaultClearAnswer.NOT_SENT
        // Erasing may take the unit longer than reading.
        listOf("ATAT0", "ATSTFF").forEach { line -> settingInSession { command(line) } }
        permit.use()
        val answers = ArrayList<FaultClearAnswer>()
        for (target in targets ?: listOf(null)) {
            val ready = state == State.READY && if (target != null) select(target) == Elm327SettingResult.OK else addressed && address?.functional != false
            answers += if (!ready) FaultClearAnswer.NOT_SENT else clearOnce(i, target, present)
            if (answers.last() != FaultClearAnswer.ACCEPTED) break
        }
        close()
        return when {
            answers.all { it == FaultClearAnswer.ACCEPTED } -> FaultClearAnswer.ACCEPTED
            answers.size > 1 -> FaultClearAnswer.UNKNOWN // some units did, one did not
            else -> answers.single()
        }
    }

    private fun clearOnce(i: Elm327Info, target: Elm327Address?, present: Set<Int>): FaultClearAnswer {
        val line = ObdClearRequest.bytes().joinToString("") { "%02X".format(it) }
        var executed = false
        val reply = try {
            if (drain(1).isNotBlank()) return FaultClearAnswer.NOT_SENT.also { fail(Elm327Error.SESSION_DOWN) }
            write(line)
            if (!echoed(line)) {
                abortLine()
                return FaultClearAnswer.NOT_SENT.also { fail(Elm327Error.ECHO_MISMATCH) }
            }
            executed = true
            write("\r")
            val text = readToPrompt(CLEAR_ANSWER_MS) ?: return FaultClearAnswer.UNKNOWN.also { fail(Elm327Error.NO_PROMPT) }
            if (linefeeds != null && lineEnd(text) != linefeeds) throw restarted()
            // An empty line repeats the last one: leave a harmless one behind.
            write("ATI")
            if (echoed("ATI")) { write("\r"); readToPrompt(config.commandTimeoutMs) } else fail(Elm327Error.ECHO_MISMATCH)
            Elm327ReplyParser.parse(Elm327ReplyParser.lines(text, line), i.protocol.framing, i.headersShown, identity, target?.responseId)
        } catch (e: Down) {
            fail(e.error)
            return if (executed) FaultClearAnswer.UNKNOWN else FaultClearAnswer.NOT_SENT
        } catch (_: IOException) {
            fail(Elm327Error.LINK_LOST)
            return if (executed) FaultClearAnswer.UNKNOWN else FaultClearAnswer.NOT_SENT
        }
        if (reply !is Elm327Reply.Messages) {
            return if ((reply as Elm327Reply.Failed).error == Elm327Error.NOT_UNDERSTOOD) FaultClearAnswer.NOT_SENT else FaultClearAnswer.UNKNOWN
        }
        val done = reply.messages.filter { it.payload[0].toInt() and 0xFF == ObdClearRequest.RESPONSE }.map { it.ecu }
        val refusedBy = reply.messages.filter { it.payload.size == 3 && it.payload[0] == 0x7F.toByte() && it.payload[1].toInt() == ObdClearRequest.SERVICE && it.payload[2] != 0x78.toByte() }.map { it.ecu }
        fun all(units: List<Int?>) = units.isNotEmpty() && (null in units || units.containsAll(target?.let { setOf(it.responseId) } ?: present))
        return if (all(done) && refusedBy.isEmpty()) FaultClearAnswer.ACCEPTED else if (done.isEmpty() && all(refusedBy)) FaultClearAnswer.REFUSED else FaultClearAnswer.UNKNOWN
    }

    /** Why [payload] would be refused at [target] (null = adapter defaults); writes nothing. */
    fun refusal(payload: ByteArray, target: Elm327Address?): String? {
        val p = info?.protocol ?: return "session is not started"
        val destination = if (p.isCan) Elm327Destination(p, target?.functional ?: true, target?.requestId, target?.target) else Elm327Destination(p, true, null)
        return Elm327Allowlist.checkRequest(payload, destination, policy)
    }

    private fun requestLine(line: String, i: Elm327Info): Elm327Reply {
        var echoFailed = false
        val text = exchange(line, requestTimeout) { echoFailed = true }
        if (text == null) {
            if (echoFailed) return Elm327Reply.Failed(Elm327Error.ECHO_MISMATCH, "the adapter echoed something else; request not executed")
            requestTimeout = minOf(requestTimeout * 2, config.maxRequestTimeoutMs)
            answersInTime = 0
            return Elm327Reply.Failed(Elm327Error.NO_PROMPT, "the adapter did not finish in time")
        }
        if (++answersInTime >= 20) requestTimeout = config.requestTimeoutMs
        val reply = Elm327ReplyParser.parse(Elm327ReplyParser.lines(text, line), i.protocol.framing, i.headersShown, identity, address?.responseId, address?.target != null)
        if (reply is Elm327Reply.Failed) {
            if (reply.error == Elm327Error.ADAPTER_RESET) throw restarted()
            if (reply.error.resync) resyncOrThrow()
        }
        return reply
    }

    /**
     * Waits until some unit broadcasts parameter group [pgn] and returns its eight data bytes; the
     * reply's `ecu` is the sender's address. Only in a [Elm327Config.listenOnly] session; sends nothing.
     */
    fun listen(pgn: Int, timeoutMs: Int): Elm327Reply {
        if (state != State.READY) return Elm327Reply.Failed(Elm327Error.SESSION_DOWN, "session is not usable")
        val line = Elm327Allowlist.monitorCommand(pgn)
        if (!config.listenOnly || Elm327Allowlist.checkAt(line, listening = true) != null) return Elm327Reply.Failed(Elm327Error.REFUSED, "not a listening session or not a known parameter group")
        return guarded {
            // Without such a message the adapter would listen forever; losing patience interrupts it.
            val text = exchange(line, timeoutMs) ?: return@guarded Elm327Reply.Failed(Elm327Error.NO_DATA, "nobody sends this parameter group")
            val lines = Elm327ReplyParser.lines(text, line)
            val reply = Elm327ReplyParser.errorIn(lines, identity) ?: J1939Parameters.parse(lines, pgn)
            if (reply is Elm327Reply.Failed) {
                if (reply.error == Elm327Error.ADAPTER_RESET) throw restarted()
                if (reply.error.resync) resyncOrThrow()
            }
            reply
        }
    }

    /**
     * Addresses all following requests to [target]: request id, receive filter and flow control.
     * The filter is set again after every change of the request id, because the documents do not
     * say whether the adapter keeps it. Standard pairs work without `AT CRA` (the caller filters
     * too); others need it and `AT FC`: with its automatic flow control the adapter would answer a
     * first frame on an id nobody here has chosen.
     *
     * Unless the result is OK nothing can be sent, with one exception: when `AT SH` is not
     * supported at all, the adapter keeps [address] as before.
     */
    fun select(target: Elm327Address): Elm327SettingResult {
        val p = info?.protocol ?: return Elm327SettingResult.FAILED
        if (!p.isCan || target.extended != (p.framing == Elm327Framing.CAN_29BIT)) return Elm327SettingResult.REFUSED
        if (addressed && address == target) return Elm327SettingResult.OK
        return settingInSession { selectNow(target) }
    }

    private fun selectNow(target: Elm327Address): Elm327SettingResult {
        if (target.target != null && "ATCEA" in refusedGroups) return Elm327SettingResult.NOT_SUPPORTED
        val header = target.headerCommands.last()
        if (headerSet != header) {
            if ("ATSH" in refusedGroups) return Elm327SettingResult.NOT_SUPPORTED
            val before = headerSet
            val wasAddressed = addressed
            addressed = false
            headerSet = null
            for (line in target.headerCommands) {
                val r = command(line, target)
                if (r == Elm327SettingResult.OK) continue
                if (r == Elm327SettingResult.NOT_SUPPORTED) {
                    refusedGroups += "ATSH"
                    // Neither command changed anything: ATCP18 only repeats the default.
                    headerSet = before
                    addressed = wasAddressed
                }
                return r
            }
            headerSet = header
            filterSet = null
        }
        addressed = false
        if (extensionSet != target.extensionCommand) {
            val before = extensionSet
            extensionSet = null
            part("ATCEA", target.extensionCommand, target)?.let {
                if (it == Elm327SettingResult.NOT_SUPPORTED) extensionSet = before
                return it
            }
            extensionSet = target.extensionCommand
        }
        if (!target.standard) {
            if ("ATFC" in refusedGroups || "ATCRA" in refusedGroups) return Elm327SettingResult.NOT_SUPPORTED
            if (flowIdSet != target.flowControlId) {
                flowIdSet = null
                part("ATFC", target.flowControlId, target)?.let { return it }
                flowIdSet = target.flowControlId
            }
            if (flowDataSet != target.flowControlData) {
                flowDataSet = null
                part("ATFC", target.flowControlData, target)?.let { return it }
                flowDataSet = target.flowControlData
            }
        }
        val mode = if (target.standard) "ATFCSM0" else "ATFCSM1"
        if (flowModeSet != mode) {
            flowModeSet = null
            part("ATFC", mode, target)?.let { return it }
            flowModeSet = mode
        }
        if (filterSet != target.filterCommand && "ATCRA" !in refusedGroups) {
            filterSet = null
            val r = part("ATCRA", target.filterCommand, target)
            if (r == null) filterSet = target.filterCommand
            // A refused filter leaves the default one, which passes the standard response ids.
            else if (r != Elm327SettingResult.NOT_SUPPORTED || !target.standard) return r
        }
        address = target
        addressed = true
        return Elm327SettingResult.OK
    }

    /** Null when [line] was accepted, otherwise the result to return. */
    private fun part(group: String, line: String, target: Elm327Address): Elm327SettingResult? =
        command(line, target).also { if (it == Elm327SettingResult.NOT_SUPPORTED) refusedGroups += group }.takeIf { it != Elm327SettingResult.OK }

    private fun settingInSession(block: () -> Elm327SettingResult): Elm327SettingResult {
        if (state != State.READY) return Elm327SettingResult.FAILED
        return try {
            block()
        } catch (e: Down) {
            fail(e.error)
            Elm327SettingResult.FAILED
        } catch (e: IOException) {
            fail(Elm327Error.LINK_LOST)
            Elm327SettingResult.FAILED
        }
    }

    private inline fun guarded(block: () -> Elm327Reply): Elm327Reply = try {
        block()
    } catch (e: Down) {
        fail(e.error)
        Elm327Reply.Failed(e.error, e.message ?: "session failed")
    } catch (e: IOException) {
        fail(Elm327Error.LINK_LOST)
        Elm327Reply.Failed(Elm327Error.LINK_LOST, "the connection to the adapter broke")
    }

    private fun fail(cause: Elm327Error) {
        if (endError == null && state != State.CLOSED) endError = cause
        if (state != State.CLOSED) state = State.FAILED
        watchdog.shutdownNow()
        link.close()
    }

    /** Closes the link. The adapter is left as it is; nothing more is written. */
    override fun close() {
        state = State.CLOSED
        watchdog.shutdownNow()
        link.close()
    }

    // ---- text exchange -------------------------------------------------------------------------

    /**
     * Writes [line] from a proven idle state and returns the text up to `>`. Null means that
     * no usable text came; synchronisation has then already been restored (or [Down] thrown).
     * The echo is consumed when the interlock is on.
     */
    private fun exchange(line: String, timeoutMs: Int, onEchoMismatch: () -> Unit = {}): String? {
        val unasked = drain(1)
        // Nobody asked for an identity: a restart, whatever the settings look like.
        if (Elm327ReplyParser.lines(unasked, null).any { Elm327ReplyParser.isRestart(it, identity) }) throw restarted()
        if (unasked.isNotBlank()) resyncOrThrow()
        if (interlock) {
            write(line)
            if (!echoed(line)) {
                abortLine()
                readToPrompt(config.commandTimeoutMs)
                onEchoMismatch()
                resyncOrThrow()
                return null
            }
            write("\r")
        } else {
            write(line + "\r")
        }
        val text = readToPrompt(timeoutMs)
        // A line end of the reset form alone may be a clone's oddity; the marker decides.
        if (text == null || linefeeds != null && lineEnd(text) != linefeeds) resyncOrThrow()
        return text
    }

    /**
     * Makes the unknown line in the adapter's input a syntax error, which it answers without
     * executing anything. The CR follows only when a `Z` has demonstrably arrived; otherwise the
     * link is given up with the line unexecuted (synchronising would send a CR as well).
     */
    private fun abortLine() {
        write("ZZZZ")
        val deadline = System.nanoTime() + config.commandTimeoutMs * NS
        while (!inbox.trimEnd { it == '\u0000' }.endsWith('Z', ignoreCase = true)) {
            val left = remaining(deadline)
            if (left <= 0) throw Down(Elm327Error.ECHO_MISMATCH, "a damaged line could not be cancelled; it was not executed")
            fill(left)
        }
        write("\r")
    }

    /** Whether the last line of [text] ends with a linefeed; null when it has no line end at all. */
    private fun lineEnd(text: String): Boolean? =
        text.substring(text.indexOfLast { it > ' ' } + 1).let { if ('\n' in it) true else if ('\r' in it) false else null }

    private fun restarted() = Down(Elm327Error.ADAPTER_RESET, "the adapter restarted; its settings are gone")

    /** True when exactly [line] came back. */
    private fun echoed(line: String): Boolean {
        val deadline = System.nanoTime() + config.commandTimeoutMs * NS
        while (true) {
            val seen = inbox.filter { it != '\u0000' }.toString()
            if (seen.length >= line.length || !line.startsWith(seen)) {
                inbox.setLength(0)
                return seen == line
            }
            val left = remaining(deadline)
            if (left <= 0) return false.also { inbox.setLength(0) }
            fill(left)
        }
    }

    /** For the first lines, before the session knows an identity to synchronise on. */
    private fun plain(line: String, timeoutMs: Int): String? {
        check(Elm327Allowlist.checkAt(line) == null)
        write(line + "\r")
        return readToPrompt(timeoutMs)
    }

    private fun resyncOrThrow() {
        if (configured && linefeeds == null) throw Down(Elm327Error.SESSION_DOWN, "synchronisation is in doubt and this adapter cannot prove that its settings still hold")
        if (!resync()) throw Down(Elm327Error.SESSION_DOWN, "synchronisation with the adapter could not be restored")
        resyncs++
    }

    private fun resync(): Boolean {
        val marker = identity ?: return false
        repeat(config.resyncAttempts) { attempt ->
            interrupt()
            write("ATI\r")
            while (true) {
                val block = readToPrompt(config.commandTimeoutMs) ?: break
                if (Elm327ReplyParser.lines(block, "ATI").lastOrNull() != marker) continue
                // The start-up text reads the same; only the line ends tell it from the marker.
                if (linefeeds != null && lineEnd(block) != linefeeds) throw restarted()
                // Answers to the markers of earlier attempts may follow; let them pass.
                val rest = drain(if (attempt == 0) config.quietMs else config.quietMs + config.commandTimeoutMs)
                if (rest.isNotBlank() && linefeeds != null && lineEnd(rest) != linefeeds) throw restarted()
                if (attempt > 0 || rest.isBlank()) return true
                break
            }
        }
        return false
    }

    /** One space: stops a running request, is ignored otherwise. Then waits for silence. */
    private fun interrupt() {
        write(" ")
        readToPrompt(config.quietMs * 2)
        drain(config.quietMs)
    }

    /** Text before the next `>`, or null when none comes in time (the partial text is dropped). */
    private fun readToPrompt(timeoutMs: Int): String? {
        val start = System.nanoTime()
        var limitMs = timeoutMs
        while (true) {
            val at = inbox.indexOf(">")
            if (at >= 0) return inbox.substring(0, at).also { inbox.delete(0, at + 1) }
            if (inbox.length > MAX_REPLY) throw Down(Elm327Error.UNPARSEABLE, "endless text without a prompt")
            // K-Line initialisation and the protocol search take seconds and announce themselves.
            if (limitMs < config.searchTimeoutMs && timeoutMs >= config.requestTimeoutMs && SLOW.any { inbox.contains(it) }) limitMs = config.searchTimeoutMs
            val left = remaining(start + limitMs * NS)
            if (left <= 0) {
                inbox.setLength(0)
                return null
            }
            fill(left)
        }
    }

    /** Reads until nothing arrived for [quietMs]; returns and forgets everything (prompts removed). */
    private fun drain(quietMs: Int): String {
        val end = System.nanoTime() + (config.maxRequestTimeoutMs + quietMs) * NS
        val sb = StringBuilder()
        do {
            sb.append(inbox)
            inbox.setLength(0)
            if (System.nanoTime() > end) throw Down(Elm327Error.UNPARSEABLE, "the adapter does not stop sending")
        } while (fill(quietMs))
        return sb.filter { it != '>' && it != '\u0000' }.toString()
    }

    private fun fill(timeoutMs: Int): Boolean {
        val n = link.read(buffer, timeoutMs)
        for (k in 0 until n) inbox.append((buffer[k].toInt() and 0xFF).toChar())
        return n > 0
    }

    private fun write(s: String) {
        val limit = try {
            watchdog.schedule({ link.close() }, config.writeTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            throw IOException("session is closed")
        }
        try {
            link.write(s.toByteArray(Charsets.ISO_8859_1))
        } finally {
            limit.cancel(false)
        }
    }

    private fun remaining(deadline: Long): Int = ((deadline - System.nanoTime() + NS - 1) / NS).toInt()

    private companion object {
        const val NS = 1_000_000L
        const val CLEAR_ANSWER_MS = 6_000

        /** Far above any OBD answer (a 4095-byte ISO-TP message is about 13 KB of text). */
        const val MAX_REPLY = 32_768
        val SLOW = listOf("SEARCHING", "BUS INIT", "BUSINIT")
    }
}
