package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.J2534Exception

/**
 * Host ↔ adapter boundary for CAN / ISO15765 on an OpenPort-2.0-class pass-thru adapter
 * (Issue #50, sprint 2, task J2-B). Research only.
 *
 * The interface is deliberately *semantic*: it names what the host asks of the adapter and
 * what the adapter reports, not the bytes on USB. The byte form lives in [OpenPortUsbCanWire].
 *
 * Modelled split of responsibilities (public sources agree on these; none of it has been
 * observed on our own adapter — everything here is UNCONFIRMED for real hardware):
 * - One channel per protocol; the channel is addressed by its J2534 protocol id.
 * - The adapter forwards nothing it received until a filter exists on the channel.
 * - Protocol CAN: one [OpenPortCanRecord.Kind.RAW_FRAME] record per CAN frame.
 * - Protocol ISO15765: **the adapter segments and reassembles** (ISO-TP in firmware, flow
 *   control included). The host hands over whole messages and gets back a transmit
 *   indication, a start indication for segmented messages and the data in one or more
 *   parts that the host concatenates.
 *
 * Implementations: [FakeOpenPortCanAdapter] (synthetic) and [OpenPortUsbCanWire] (USB byte form,
 * by default adapter only: it refuses to open a channel while a vehicle seems connected).
 *
 * Every method throws [J2534Exception] carrying the J2534 status the adapter (or the
 * transport) reported, e.g. ERR_DEVICE_NOT_CONNECTED once the adapter is gone.
 */
interface OpenPortCanWire : AutoCloseable {

    /**
     * True when the wire joins segmented messages itself and never reports a
     * [OpenPortCanRecord.Kind.MESSAGE_PART]; the caller then must not second-guess it.
     */
    val deliversWholeMessages: Boolean get() = false

    /** Opens the adapter and returns its identification text. */
    @Throws(J2534Exception::class)
    fun open(): String

    /** Opens the channel of [protocolId] (CAN or ISO15765) with J2534 connect [flags]. */
    @Throws(J2534Exception::class)
    fun openChannel(protocolId: Int, flags: Int, baudRate: Int)

    /** Closes the channel; its filters go with it. Closing a channel that is not open is not an error. */
    @Throws(J2534Exception::class)
    fun closeChannel(protocolId: Int)

    /**
     * Installs a filter in the adapter and returns the adapter's filter id.
     *
     * @param type J2534 filter type (PASS / BLOCK / FLOW_CONTROL).
     * @param flowControl required for FLOW_CONTROL (ISO15765 only), null otherwise.
     */
    @Throws(J2534Exception::class)
    fun startFilter(protocolId: Int, type: Int, txFlags: Int, mask: ByteArray, pattern: ByteArray, flowControl: ByteArray?): Int

    @Throws(J2534Exception::class)
    fun stopFilter(protocolId: Int, adapterFilterId: Int)

    /**
     * Hands one message to the adapter: [data] = 4-byte CAN id + payload (≤ 8 bytes for CAN,
     * a whole ISO-TP payload for ISO15765). Returns when the adapter accepted it.
     *
     * @param budgetMs how long the adapter may try to get the message onto the bus (> 0).
     */
    @Throws(J2534Exception::class)
    fun transmit(protocolId: Int, txFlags: Int, data: ByteArray, budgetMs: Int)

    /** Next record of the channel, waiting up to [timeoutMs]; null when none arrived. */
    @Throws(J2534Exception::class)
    fun poll(protocolId: Int, timeoutMs: Int): OpenPortCanRecord?

    /** Writes one J2534 configuration parameter of the channel into the adapter. */
    @Throws(J2534Exception::class)
    fun setConfig(protocolId: Int, parameter: Int, value: Int)

    /** Pin 16 voltage in mV, or null when the adapter cannot tell. */
    @Throws(J2534Exception::class)
    fun readBatteryMillivolts(): Int?

    /** Closes every channel and releases the adapter. Idempotent, never throws. */
    override fun close()
}

/**
 * One record the adapter reported for a channel.
 *
 * @property data always starts with the 4-byte big-endian CAN id. [Kind.TX_DONE] and
 *   [Kind.MESSAGE_START] carry the id only; [Kind.MESSAGE_PART] / [Kind.MESSAGE_END] carry
 *   the id followed by the next piece of the ISO-TP payload (each part repeats the id).
 * @property timestampUs adapter time in µs (unsigned 32 bit, wraps).
 */
class OpenPortCanRecord(
    val protocolId: Int,
    val kind: Kind,
    val extendedId: Boolean,
    val timestampUs: Long,
    data: ByteArray,
) {
    val data: ByteArray = data.copyOf()

    enum class Kind {
        /** Protocol CAN: one whole frame (id + ≤ 8 bytes). */
        RAW_FRAME,

        /** ISO15765: a message handed to [OpenPortCanWire.transmit] went out completely. */
        TX_DONE,

        /** ISO15765: a segmented message started arriving (first frame accepted). */
        MESSAGE_START,

        /** ISO15765: a piece of a message; more follows. */
        MESSAGE_PART,

        /** ISO15765: the last (or only) piece of a message. */
        MESSAGE_END,
    }

    override fun toString(): String = "OpenPortCanRecord($kind, proto=$protocolId, ext=$extendedId, len=${data.size})"
}
