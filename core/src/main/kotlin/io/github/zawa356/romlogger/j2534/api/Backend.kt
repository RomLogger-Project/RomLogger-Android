package io.github.zawa356.romlogger.j2534.api

/**
 * Low-level adapter behind the J2534 device layer (SPI). The device layer
 * (`io.github.zawa356.romlogger.j2534.device`) owns IDs, state, pass/block filters,
 * the receive buffer, timeouts and last-error; a backend only moves messages.
 *
 * Backends signal failure by throwing [J2534Exception] with the status to return.
 */
interface J2534Backend : AutoCloseable {
    /** Short name, e.g. "virtual-kline" or "openport2". */
    val name: String

    /** Opens the adapter (identify etc.). Called once by PassThruOpen. */
    fun open()

    fun firmwareVersion(): String

    /** Pin 16 voltage in mV, or null when the adapter cannot measure it. */
    fun readVbattMillivolts(): Int?

    fun supportsProtocol(protocolId: Int): Boolean

    /** Opens one protocol channel; throws ERR_NOT_SUPPORTED / ERR_INVALID_BAUDRATE / ... */
    fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel

    /** Releases the adapter. Must be idempotent and must not throw. */
    override fun close()
}

/** One connected protocol channel of a [J2534Backend]. */
interface BackendChannel : AutoCloseable {
    val protocolId: Int

    /**
     * Sends one message (already checked by the channel's [TransmitPolicy]); returns when
     * the adapter reports it sent. Throws ERR_TIMEOUT / ERR_DEVICE_NOT_CONNECTED / ...
     */
    fun transmit(msg: PassThruMsg, timeoutMs: Int)

    /**
     * Next received message (already framed for the protocol), waiting up to [timeoutMs];
     * null on timeout. Throws ERR_DEVICE_NOT_CONNECTED when the link is gone.
     * Pass/block filtering is done by the device layer, not here.
     */
    fun receive(timeoutMs: Int): PassThruMsg?

    /**
     * SET_CONFIG for one parameter the backend cares about (timing, loopback, data rate…).
     * Returns STATUS_NOERROR, or ERR_NOT_SUPPORTED / ERR_INVALID_IOCTL_VALUE.
     * The device layer keeps the value table; backends only react.
     */
    fun applyConfig(parameter: Int, value: Int): Int = J2534Status.STATUS_NOERROR

    /**
     * The client starts a pass filter. The device layer does the filtering; an adapter that delivers
     * nothing without a filter of its own gets its pass-all filter here.
     */
    fun startPassFilter() {}

    /**
     * ISO15765 flow-control filter hook (segmentation lives in the backend, as in adapter
     * firmware). Default: not supported.
     */
    fun startFlowControlFilter(filterId: Int, mask: PassThruMsg, pattern: PassThruMsg, flowControl: PassThruMsg): Int =
        J2534Status.ERR_NOT_SUPPORTED

    fun stopFlowControlFilter(filterId: Int) {}

    /** Drops anything buffered inside the backend (CLEAR_RX_BUFFER). */
    fun clearRx() {}

    /** Must be idempotent and must not throw. */
    override fun close()
}

/**
 * Decides which transmit payloads a channel may send. Real adapters only get read-only
 * policies (SSM 0xBF/0xA8 via the product allowlist, OBD-II read services); a permissive
 * policy exists only for virtual/mock backends in tests.
 */
fun interface TransmitPolicy {
    /** Null when [msg] may be sent, otherwise the reason it is refused (ERR_INVALID_MSG). */
    fun check(msg: PassThruMsg): String?
}
