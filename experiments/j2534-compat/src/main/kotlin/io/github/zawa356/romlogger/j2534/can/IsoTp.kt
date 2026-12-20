package io.github.zawa356.romlogger.j2534.can

/**
 * ISO 15765-2 (ISO-TP) transport for classic CAN, normal addressing, as an independent
 * single-threaded state machine. Written from the public description of the protocol
 * (frame layout and timer names as commonly documented, e.g. by python-can-isotp and the
 * Linux can-isotp module); no code was copied. Not certified against ISO 15765-2.
 *
 * The engine never sleeps and never reads a wall clock: every call receives "now" from the
 * injected [MonotonicClock], and the owner calls [IsoTpLink.tick] at or after
 * [IsoTpLink.nextDeadlineMicros]. Frames go out through [output] as CAN payload bytes
 * (the caller adds the CAN identifier).
 */
object IsoTpPci {
    const val SINGLE_FRAME = 0x0
    const val FIRST_FRAME = 0x1
    const val CONSECUTIVE_FRAME = 0x2
    const val FLOW_CONTROL = 0x3

    const val FS_CTS = 0x0
    const val FS_WAIT = 0x1
    const val FS_OVFLW = 0x2

    /** Largest payload with a 12-bit FF_DL (and the J2534-1 04.04 ISO15765 limit). */
    const val MAX_CLASSIC_LENGTH = 4095

    /** Single frame capacity on classic CAN (DLC 8, 1 PCI byte). */
    const val SF_MAX = 7

    /**
     * STmin byte → microseconds. 0x00–0x7F: milliseconds; 0xF1–0xF9: 100–900 µs;
     * reserved values are treated as 0x7F (127 ms), the conservative choice ISO 15765-2
     * prescribes for a sender that receives a reserved value.
     */
    fun stMinMicros(raw: Int): Long = when (raw and 0xFF) {
        in 0x00..0x7F -> (raw and 0xFF) * 1_000L
        in 0xF1..0xF9 -> ((raw and 0xFF) - 0xF0) * 100L
        else -> 127_000L
    }
}

enum class IsoTpError {
    /** N_Bs expired: no flow control after FF or after a block. */
    TIMEOUT_BS,

    /** N_Cr expired: next consecutive frame did not arrive. */
    TIMEOUT_CR,

    /** Consecutive frame with an unexpected sequence number. */
    WRONG_SN,

    /** Flow control with a reserved flow status. */
    INVALID_FS,

    /** A new SF/FF interrupted a reception in progress, or a malformed CF. */
    UNEXPECTED_PDU,

    /** More WAIT flow controls than ISO15765_WFT_MAX allows. */
    WFT_OVRN,

    /** The peer answered our FF with FC OVFLW. */
    PEER_OVERFLOW,

    /** A received FF announced more than we can buffer; we answered FC OVFLW. */
    RX_OVERFLOW,
}

interface IsoTpListener {
    fun onTxComplete(payload: ByteArray) {}
    fun onTxError(error: IsoTpError, detail: String) {}

    /** A first frame was accepted; [totalLength] bytes are announced. */
    fun onRxFirstFrame(totalLength: Int) {}

    /** A complete message; [paddingError] when padding was required but a frame was short. */
    fun onRxComplete(payload: ByteArray, paddingError: Boolean) {}
    fun onRxError(error: IsoTpError, detail: String) {}
}

/**
 * Link parameters. Immutable; replace [IsoTpLink.config] to change (applies to the next
 * flow control / message).
 */
data class IsoTpConfig(
    /** BS we advertise in our flow controls (J2534 ISO15765_BS). 0 = no further FC. */
    val blockSize: Int = 0,
    /** STmin byte we advertise (J2534 ISO15765_STMIN). */
    val stMinRaw: Int = 0,
    /** J2534 BS_TX: overrides the peer's BS when sending; null = use the peer's value. */
    val txBlockSizeOverride: Int? = null,
    /** J2534 STMIN_TX: overrides the peer's STmin when sending; null = use the peer's value. */
    val txStMinOverrideRaw: Int? = null,
    /** J2534 ISO15765_WFT_MAX: WAIT flow controls tolerated per transmission (0 = none). */
    val wftMax: Int = 0,
    val nBsMicros: Long = 1_000_000L,
    val nCrMicros: Long = 1_000_000L,
    val maxRxLength: Int = IsoTpPci.MAX_CLASSIC_LENGTH,
    val maxTxLength: Int = IsoTpPci.MAX_CLASSIC_LENGTH,
    /** Pad our flow-control frames to 8 bytes. */
    val fcPadding: Boolean = false,
    val padByte: Int = 0x00,
    /** Flag received messages whose frames were shorter than 8 bytes (padding error). */
    val rxRequirePadding: Boolean = false,
    /** Simulation only: send this many FC.WAIT before the first FC.CTS of a reception. */
    val rxWaitFramesBeforeCts: Int = 0,
    val rxWaitIntervalMicros: Long = 10_000L,
) {
    init {
        require(blockSize in 0..0xFF) { "BS must fit a byte" }
        require(stMinRaw in 0..0xFF) { "STmin must fit a byte" }
        require(txBlockSizeOverride == null || txBlockSizeOverride in 0..0xFF)
        require(txStMinOverrideRaw == null || txStMinOverrideRaw in 0..0xFF)
        require(wftMax >= 0)
        require(maxTxLength in 1..IsoTpPci.MAX_CLASSIC_LENGTH)
        require(maxRxLength >= 1)
        require(padByte in 0..0xFF)
    }
}

class IsoTpBusyException(message: String) : IllegalStateException(message)

/** One ISO-TP link (one tx identifier / one rx identifier pair), full duplex. */
class IsoTpLink(
    @Volatile var config: IsoTpConfig,
    private val clock: MonotonicClock,
    private val output: (ByteArray) -> Unit,
    private val listener: IsoTpListener,
) {
    private enum class TxState { IDLE, WAIT_FC, SENDING_CF }
    private enum class RxState { IDLE, RECEIVING }

    // --- transmit side
    private var txState = TxState.IDLE
    private var txPayload = ByteArray(0)
    private var txOffset = 0
    private var txSn = 0
    private var txPad = false
    private var txDeadline = 0L
    private var txNextCf = 0L
    private var txBlockSize = 0
    private var txBlockLeft = 0
    private var txStMinUs = 0L
    private var txWaitCount = 0

    // --- receive side
    private var rxState = RxState.IDLE
    private var rxBuffer = ByteArray(0)
    private var rxLength = 0
    private var rxReceived = 0
    private var rxExpectedSn = 0
    private var rxBlockCount = 0
    private var rxPaddingError = false
    private var rxDeadline = 0L
    private var rxWaitsLeft = 0
    private var rxFcPendingAt = -1L

    val isTransmitting: Boolean get() = txState != TxState.IDLE
    val isReceiving: Boolean get() = rxState != RxState.IDLE

    /** Starts sending [payload]. SFs go out immediately. Throws [IsoTpBusyException] while a send is running. */
    fun send(payload: ByteArray, pad: Boolean) {
        if (txState != TxState.IDLE) throw IsoTpBusyException("a transmission is already in progress")
        require(payload.isNotEmpty()) { "ISO-TP payload must not be empty" }
        require(payload.size <= config.maxTxLength) { "payload ${payload.size} > ${config.maxTxLength} bytes" }
        txPad = pad
        if (payload.size <= IsoTpPci.SF_MAX) {
            val frame = ByteArray(1 + payload.size)
            frame[0] = payload.size.toByte()
            payload.copyInto(frame, 1)
            emit(frame, pad)
            listener.onTxComplete(payload.copyOf())
            return
        }
        txPayload = payload.copyOf()
        val ff = ByteArray(8)
        ff[0] = (0x10 or (payload.size ushr 8)).toByte()
        ff[1] = payload.size.toByte()
        payload.copyInto(ff, 2, 0, 6)
        txOffset = 6
        txSn = 1
        txWaitCount = 0
        txState = TxState.WAIT_FC
        txDeadline = clock.nowMicros() + config.nBsMicros
        emit(ff, false)
    }

    /** Abandons the transmission in progress, if any, without callbacks. */
    fun abortTx() {
        txState = TxState.IDLE
        txPayload = ByteArray(0)
    }

    /** Aborts both directions silently (no callbacks). */
    fun reset() {
        txState = TxState.IDLE
        rxState = RxState.IDLE
        rxFcPendingAt = -1L
        txPayload = ByteArray(0)
        rxBuffer = ByteArray(0)
    }

    /** Feeds one received CAN payload addressed to this link. */
    fun onFrame(data: ByteArray) {
        if (data.isEmpty()) return
        when ((data[0].toInt() and 0xF0) ushr 4) {
            IsoTpPci.SINGLE_FRAME -> onSingleFrame(data)
            IsoTpPci.FIRST_FRAME -> onFirstFrame(data)
            IsoTpPci.CONSECUTIVE_FRAME -> onConsecutiveFrame(data)
            IsoTpPci.FLOW_CONTROL -> onFlowControl(data)
            else -> Unit // reserved PCI types are ignored
        }
    }

    /** Runs due timers and sends due consecutive / flow-control frames. */
    fun tick() {
        val now = clock.nowMicros()
        if (rxState == RxState.RECEIVING) {
            if (rxFcPendingAt >= 0 && now >= rxFcPendingAt) {
                sendNextReceiverFc(now)
            } else if (rxFcPendingAt < 0 && now >= rxDeadline) {
                rxState = RxState.IDLE
                listener.onRxError(IsoTpError.TIMEOUT_CR, "no CF within N_Cr (${rxReceived}/${rxLength} bytes)")
            }
        }
        when (txState) {
            TxState.WAIT_FC -> if (now >= txDeadline) {
                txState = TxState.IDLE
                listener.onTxError(IsoTpError.TIMEOUT_BS, "no flow control within N_Bs (${txOffset}/${txPayload.size} bytes sent)")
            }
            TxState.SENDING_CF -> sendDueConsecutiveFrames(now)
            TxState.IDLE -> Unit
        }
    }

    /** Earliest time [tick] has work to do, or null when idle. */
    fun nextDeadlineMicros(): Long? {
        var d: Long? = null
        fun consider(t: Long) {
            if (d == null || t < d!!) d = t
        }
        if (rxState == RxState.RECEIVING) consider(if (rxFcPendingAt >= 0) rxFcPendingAt else rxDeadline)
        when (txState) {
            TxState.WAIT_FC -> consider(txDeadline)
            TxState.SENDING_CF -> consider(txNextCf)
            TxState.IDLE -> Unit
        }
        return d
    }

    // ---------------------------------------------------------------- receive side

    private fun onSingleFrame(data: ByteArray) {
        val len = data[0].toInt() and 0x0F
        // len 0 is the CAN FD escape form; invalid on classic CAN. len must fit the DLC.
        if (len == 0 || len > IsoTpPci.SF_MAX || len > data.size - 1) return
        abortReceptionForNewMessage()
        val padErr = config.rxRequirePadding && data.size < 8
        listener.onRxComplete(data.copyOfRange(1, 1 + len), padErr)
    }

    private fun onFirstFrame(data: ByteArray) {
        if (data.size < 8) return // classic CAN FF always uses DLC 8
        var len = ((data[0].toInt() and 0x0F) shl 8) or (data[1].toInt() and 0xFF)
        var start = 2
        if (len == 0) {
            // Escape sequence: 32-bit FF_DL (ISO 15765-2:2016). Only meaningful above 4095.
            val l32 = ((data[2].toLong() and 0xFF) shl 24) or ((data[3].toLong() and 0xFF) shl 16) or
                ((data[4].toLong() and 0xFF) shl 8) or (data[5].toLong() and 0xFF)
            if (l32 <= IsoTpPci.MAX_CLASSIC_LENGTH) return
            if (l32 > config.maxRxLength) {
                abortReceptionForNewMessage()
                rejectOverflow(l32)
                return
            }
            len = l32.toInt()
            start = 6
        } else if (len <= IsoTpPci.SF_MAX) {
            return // FF_DL must exceed what a SF can carry
        }
        abortReceptionForNewMessage()
        if (len > config.maxRxLength) {
            rejectOverflow(len.toLong())
            return
        }
        rxBuffer = ByteArray(len)
        val first = minOf(len, data.size - start)
        data.copyInto(rxBuffer, 0, start, start + first)
        rxLength = len
        rxReceived = first
        rxExpectedSn = 1
        rxBlockCount = 0
        rxPaddingError = false
        rxState = RxState.RECEIVING
        rxWaitsLeft = config.rxWaitFramesBeforeCts
        listener.onRxFirstFrame(len)
        sendNextReceiverFc(clock.nowMicros())
    }

    private fun onConsecutiveFrame(data: ByteArray) {
        if (rxState != RxState.RECEIVING || rxFcPendingAt >= 0) return // not expecting a CF: ignore
        val sn = data[0].toInt() and 0x0F
        if (sn != rxExpectedSn) {
            rxState = RxState.IDLE
            listener.onRxError(IsoTpError.WRONG_SN, "expected SN $rxExpectedSn, got $sn")
            return
        }
        val remaining = rxLength - rxReceived
        val avail = data.size - 1
        val last = remaining <= avail
        if (!last && data.size < 8) {
            rxState = RxState.IDLE
            listener.onRxError(IsoTpError.UNEXPECTED_PDU, "short CF (DLC ${data.size}) before the end of the message")
            return
        }
        val n = minOf(remaining, avail)
        data.copyInto(rxBuffer, rxReceived, 1, 1 + n)
        rxReceived += n
        if (last) {
            if (config.rxRequirePadding && data.size < 8) rxPaddingError = true
            rxState = RxState.IDLE
            val payload = rxBuffer
            rxBuffer = ByteArray(0)
            listener.onRxComplete(payload, rxPaddingError)
            return
        }
        rxExpectedSn = (rxExpectedSn + 1) and 0x0F
        val now = clock.nowMicros()
        rxDeadline = now + config.nCrMicros
        val bs = config.blockSize
        if (bs > 0) {
            rxBlockCount++
            if (rxBlockCount >= bs) {
                rxBlockCount = 0
                sendFc(IsoTpPci.FS_CTS)
                rxDeadline = now + config.nCrMicros
            }
        }
    }

    private fun sendNextReceiverFc(now: Long) {
        if (rxWaitsLeft > 0) {
            rxWaitsLeft--
            sendFc(IsoTpPci.FS_WAIT)
            rxFcPendingAt = now + config.rxWaitIntervalMicros
            return
        }
        rxFcPendingAt = -1L
        sendFc(IsoTpPci.FS_CTS)
        rxDeadline = now + config.nCrMicros
    }

    private fun rejectOverflow(len: Long) {
        sendFc(IsoTpPci.FS_OVFLW)
        listener.onRxError(IsoTpError.RX_OVERFLOW, "FF announced $len bytes > ${config.maxRxLength}")
    }

    private fun abortReceptionForNewMessage() {
        if (rxState == RxState.RECEIVING) {
            rxState = RxState.IDLE
            rxFcPendingAt = -1L
            listener.onRxError(IsoTpError.UNEXPECTED_PDU, "new SF/FF during reception (${rxReceived}/${rxLength} bytes)")
        }
    }

    private fun sendFc(status: Int) {
        val c = config
        val fc = bytesOf(0x30 or status, c.blockSize, c.stMinRaw)
        emit(fc, c.fcPadding)
    }

    // ---------------------------------------------------------------- transmit side

    private fun onFlowControl(data: ByteArray) {
        if (txState != TxState.WAIT_FC) return // unexpected FC: ignore
        if (data.size < 3) return
        when (data[0].toInt() and 0x0F) {
            IsoTpPci.FS_CTS -> {
                val c = config
                txBlockSize = c.txBlockSizeOverride ?: (data[1].toInt() and 0xFF)
                txBlockLeft = txBlockSize
                txStMinUs = IsoTpPci.stMinMicros(c.txStMinOverrideRaw ?: (data[2].toInt() and 0xFF))
                txState = TxState.SENDING_CF
                txNextCf = clock.nowMicros()
                sendDueConsecutiveFrames(txNextCf)
            }
            IsoTpPci.FS_WAIT -> {
                txWaitCount++
                if (txWaitCount > config.wftMax) {
                    txState = TxState.IDLE
                    listener.onTxError(IsoTpError.WFT_OVRN, "$txWaitCount WAIT frames > WFT_MAX ${config.wftMax}")
                } else {
                    txDeadline = clock.nowMicros() + config.nBsMicros
                }
            }
            IsoTpPci.FS_OVFLW -> {
                txState = TxState.IDLE
                listener.onTxError(IsoTpError.PEER_OVERFLOW, "peer reported overflow for ${txPayload.size} bytes")
            }
            else -> {
                txState = TxState.IDLE
                listener.onTxError(IsoTpError.INVALID_FS, "reserved flow status ${data[0].toInt() and 0x0F}")
            }
        }
    }

    private fun sendDueConsecutiveFrames(now: Long) {
        while (txState == TxState.SENDING_CF && now >= txNextCf) {
            val n = minOf(7, txPayload.size - txOffset)
            val cf = ByteArray(1 + n)
            cf[0] = (0x20 or txSn).toByte()
            txPayload.copyInto(cf, 1, txOffset, txOffset + n)
            emit(cf, txPad)
            txOffset += n
            txSn = (txSn + 1) and 0x0F
            if (txOffset >= txPayload.size) {
                txState = TxState.IDLE
                val done = txPayload
                txPayload = ByteArray(0)
                listener.onTxComplete(done)
                return
            }
            if (txBlockSize > 0) {
                txBlockLeft--
                if (txBlockLeft == 0) {
                    txState = TxState.WAIT_FC
                    txWaitCount = 0
                    txDeadline = now + config.nBsMicros
                    return
                }
            }
            txNextCf = now + txStMinUs
        }
    }

    private fun emit(frame: ByteArray, pad: Boolean) {
        if (pad && frame.size < 8) {
            val padded = ByteArray(8) { config.padByte.toByte() }
            frame.copyInto(padded)
            output(padded)
        } else {
            output(frame)
        }
    }
}
