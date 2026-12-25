package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.measure.MissingReason

/** How the hex lines of a reply are laid out (headers on). */
enum class Elm327Framing { CAN_11BIT, CAN_29BIT, ISO9141, KWP, J1850_PWM, J1850_VPW, J1939 }

/**
 * Bus protocols this layer can use, with the adapter's own protocol number (`AT TP` /
 * `AT DPN`). [J1939] is for listening only ([Elm327Config.listenOnly]) and never the result of a search.
 */
enum class Elm327Protocol(val number: Char, val framing: Elm327Framing) {
    J1850_PWM('1', Elm327Framing.J1850_PWM),
    J1850_VPW('2', Elm327Framing.J1850_VPW),
    ISO9141_2('3', Elm327Framing.ISO9141),
    ISO14230_SLOW('4', Elm327Framing.KWP),
    ISO14230_FAST('5', Elm327Framing.KWP),
    CAN_11BIT_500K('6', Elm327Framing.CAN_11BIT),
    CAN_29BIT_500K('7', Elm327Framing.CAN_29BIT),
    CAN_11BIT_250K('8', Elm327Framing.CAN_11BIT),
    CAN_29BIT_250K('9', Elm327Framing.CAN_29BIT),
    J1939('A', Elm327Framing.J1939);

    /** A bus for requests with ISO-TP answers. */
    val isCan: Boolean get() = framing == Elm327Framing.CAN_11BIT || framing == Elm327Framing.CAN_29BIT

    /** The adapter may keep such a bus awake with messages of its own. */
    val isKLine: Boolean get() = framing == Elm327Framing.ISO9141 || framing == Elm327Framing.KWP

    companion object {
        fun ofNumber(c: Char): Elm327Protocol? = values().firstOrNull { it.number == c }
    }
}

/**
 * Everything that can stand in place of data. [missing] is the reason a measurement gets;
 * none of them is a statement that the ECU lacks a parameter. [status] is the closest J2534
 * code for [Elm327Obd2Transport] (coarser: J2534 has no code for "corrupted reply").
 * [resync]: the text stream or the adapter state is in doubt, so the session proves
 * synchronisation again before the next request.
 */
enum class Elm327Error(val missing: MissingReason, val status: Int, val resync: Boolean = false) {
    /** `NO DATA`: the adapter's own timer ran out. Silence, not "unsupported". */
    NO_DATA(MissingReason.TIMEOUT, J2534Status.ERR_TIMEOUT),

    /** No `>` in time; the request may still be running in the adapter. */
    NO_PROMPT(MissingReason.TIMEOUT, J2534Status.ERR_TIMEOUT, true),
    UNABLE_TO_CONNECT(MissingReason.LINK_DOWN, J2534Status.ERR_DEVICE_NOT_CONNECTED),
    BUS_INIT_ERROR(MissingReason.LINK_DOWN, J2534Status.ERR_DEVICE_NOT_CONNECTED),
    CAN_ERROR(MissingReason.LINK_DOWN, J2534Status.ERR_FAILED),

    /** `BUS BUSY`, `BUS ERROR`, `FB ERROR`: electrical/bus access trouble. */
    BUS_ERROR(MissingReason.LINK_DOWN, J2534Status.ERR_FAILED),

    /** `ERRxx`: the adapter's internal error. */
    ADAPTER_ERROR(MissingReason.LINK_DOWN, J2534Status.ERR_FAILED),

    /** The adapter restarted (`LV RESET`, start-up banner): all settings are gone. */
    ADAPTER_RESET(MissingReason.LINK_DOWN, J2534Status.ERR_DEVICE_NOT_CONNECTED),

    /** `STOPPED`: something interrupted the request; what was printed is not a full answer. */
    STOPPED(MissingReason.AMBIGUOUS_RESPONSE, J2534Status.ERR_BUFFER_OVERFLOW, true),

    /** `BUFFER FULL` / `OUT OF MEMORY`: lines were lost. */
    BUFFER_FULL(MissingReason.AMBIGUOUS_RESPONSE, J2534Status.ERR_BUFFER_OVERFLOW, true),

    /** More than one answer where one is possible, or one that may belong to an earlier request. */
    AMBIGUOUS(MissingReason.AMBIGUOUS_RESPONSE, J2534Status.ERR_BUFFER_OVERFLOW, true),

    /** `<RX ERROR`: damaged CAN reception. */
    RX_ERROR(MissingReason.MALFORMED_FRAME, J2534Status.ERR_FAILED),

    /** `DATA ERROR` / `<DATA ERROR`: checksum or format error seen by the adapter. */
    DATA_ERROR(MissingReason.MALFORMED_FRAME, J2534Status.ERR_FAILED),

    /** Text that is neither strict hex of the expected layout nor a known message. */
    UNPARSEABLE(MissingReason.MALFORMED_FRAME, J2534Status.ERR_FAILED, true),

    /** Lines are fine but a multi-frame answer has gaps or is unfinished. */
    INCOMPLETE(MissingReason.MALFORMED_FRAME, J2534Status.ERR_FAILED, true),

    /** `?`: the adapter did not accept the line; nothing went to the ECU. Not "unsupported by the ECU". */
    NOT_UNDERSTOOD(MissingReason.NOT_ATTEMPTED, J2534Status.ERR_NOT_SUPPORTED, true),

    /** The adapter did not hold the line we meant; it was never executed (see [EchoInterlock]). */
    ECHO_MISMATCH(MissingReason.NOT_ATTEMPTED, J2534Status.ERR_NOT_SUPPORTED, true),

    /** The allowlist or the request policy refused; zero bytes were written. */
    REFUSED(MissingReason.REFUSED_BY_POLICY, J2534Status.ERR_INVALID_MSG),

    /** The byte stream broke. */
    LINK_LOST(MissingReason.LINK_DOWN, J2534Status.ERR_DEVICE_NOT_CONNECTED),

    /** The session gave up earlier (or was not started / is closed). */
    SESSION_DOWN(MissingReason.LINK_DOWN, J2534Status.ERR_DEVICE_NOT_CONNECTED),
}

/**
 * One complete answer payload (service id first). [ecu] is the CAN id or the K-Line source
 * address it came from, or null when the adapter does not show headers.
 */
class Elm327Message(val ecu: Int?, val payload: ByteArray) {
    override fun toString() = "Elm327Message(ecu=${ecu?.let { "%X".format(it) }}, ${payload.size} bytes)"
}

/** Outcome of one request: complete messages, or one error. Never both. */
sealed class Elm327Reply {
    /** At least one message, in order of completion. */
    class Messages(val messages: List<Elm327Message>) : Elm327Reply()

    /** [detail] is a short fixed text without payload bytes. */
    data class Failed(val error: Elm327Error, val detail: String) : Elm327Reply()
}

/** Raised by [Elm327Session.start] only; later failures are [Elm327Reply.Failed]. */
class Elm327Exception(val error: Elm327Error, message: String) : Exception(message)
