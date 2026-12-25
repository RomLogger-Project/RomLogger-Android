package io.github.zawa356.romlogger.j2534.can

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.device.NativeLoopback
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * J2534 protocol ISO15765 on the virtual bus.
 *
 * Semantics implemented (interpretation of J2534-1 04.04 as commonly implemented by
 * pass-thru drivers; not verified against the standard text or a real driver):
 * - Message data = 4-byte CAN id + ISO-TP payload (1..4095 bytes).
 * - Each FLOW_CONTROL filter defines one ISO-TP link: incoming frames whose id matches
 *   mask/pattern are reassembled; our flow controls and our segmented transmissions use the
 *   id of the filter's flowControl message.
 * - Write: the message id must equal a filter's flowControl id, else ERR_NO_FLOW_CONTROL.
 *   Exception (functional addressing, e.g. OBD 0x7DF): a single-frame payload (≤ 7 bytes)
 *   may go to an id without its own filter as long as at least one FC filter exists.
 * - Rx statuses: START_OF_MESSAGE indication (data = 4-byte id) when a FF is accepted;
 *   TX_MSG_TYPE|TX_INDICATION (0x09, data = 4-byte id) when a transmission completed (the
 *   value RomRaider's J2534Impl names TX_DONE_LOOPBACK); TX_MSG_TYPE echo of the
 *   full message when LOOPBACK = 1 (after the TX indication; the device layer adds no
 *   echo of its own, see [NativeLoopback]); ISO15765_PADDING_ERROR when padding is required and a
 *   frame was short; CAN_29BIT_ID for 29-bit ids.
 * - Write timeout 0: waits at most [VirtualCanBackend.Options.maxBlockingTransmitMs]
 *   (default 1 s, about one N_Bs) instead of queueing; then ERR_TIMEOUT.
 * - Normal addressing only: ISO15765_ADDR_TYPE (extended addressing) → ERR_NOT_SUPPORTED.
 *
 * Threading: a daemon worker thread plays the adapter firmware role (receives frames, sends
 * flow controls and timed consecutive frames). All link state is guarded by [lock].
 */
internal class Iso15765Channel(
    private val port: CanBusPort,
    private val baudRate: Int,
    private val ids: CanIdMode,
    private val clock: MonotonicClock,
    private val options: VirtualCanBackend.Options,
) : BackendChannel, NativeLoopback {
    override val protocolId: Int = J2534Protocol.ISO15765

    private val lock = Any()
    private val txMutex = ReentrantLock()
    private val rx = RxQueue(options.rxQueueCapacity)
    private val filters = LinkedHashMap<Int, FcFilter>()

    @Volatile
    private var linkConfig = IsoTpConfig(
        nBsMicros = options.nBsMicros,
        nCrMicros = options.nCrMicros,
        padByte = options.padByte,
        rxRequirePadding = options.rxRequirePadding,
    )

    @Volatile
    private var loopback = false

    @Volatile
    private var running = true

    @Volatile
    private var down: String? = null

    /** Reception errors seen by any link (no J2534 delivery path exists for them). */
    val rxErrors: MutableList<IsoTpError> = java.util.Collections.synchronizedList(mutableListOf())

    val rxOverflowCount: Long get() = rx.overflowCount.get()

    private val worker = Thread({ runWorker() }, "virtual-iso15765-${SEQ.incrementAndGet()}").apply {
        isDaemon = true
        start()
    }

    private inner class FcFilter(
        val mask: Int,
        val pattern: Int,
        val fcId: Int,
        val extended: Boolean,
        fcPad: Boolean,
    ) : IsoTpListener {
        var lastRxId = pattern
        var pendingTx: CompletableFuture<Unit>? = null
        var pendingMsg: PassThruMsg? = null
        val link = IsoTpLink(
            linkConfig.copy(fcPadding = fcPad),
            clock,
            { bytes -> port.send(CanFrame(fcId, extended, bytes)) },
            this,
        )

        fun matches(f: CanFrame) = f.extended == extended && (f.id and mask) == (pattern and mask)

        private val extFlag get() = if (extended) J2534RxStatus.CAN_29BIT_ID else 0

        override fun onRxFirstFrame(totalLength: Int) {
            rx.put(PassThruMsg(protocolId, J2534RxStatus.START_OF_MESSAGE or extFlag, 0, j2534Timestamp(clock), J2534CanData.build(lastRxId)))
        }

        override fun onRxComplete(payload: ByteArray, paddingError: Boolean) {
            val st = extFlag or (if (paddingError) J2534RxStatus.ISO15765_PADDING_ERROR else 0)
            rx.put(PassThruMsg(protocolId, st, 0, j2534Timestamp(clock), J2534CanData.build(lastRxId, payload)))
        }

        override fun onRxError(error: IsoTpError, detail: String) {
            rxErrors += error
        }

        override fun onTxComplete(payload: ByteArray) {
            val msg = pendingMsg
            pendingMsg = null
            if (msg != null) txDone(msg, fcId, extended)
            pendingTx?.complete(Unit)
            pendingTx = null
        }

        override fun onTxError(error: IsoTpError, detail: String) {
            pendingMsg = null
            pendingTx?.completeExceptionally(J2534Exception(txErrorStatus(error), "ISO-TP $error: $detail"))
            pendingTx = null
        }
    }

    private fun txDone(msg: PassThruMsg, id: Int, extended: Boolean) {
        val extFlag = if (extended) J2534RxStatus.CAN_29BIT_ID else 0
        val now = j2534Timestamp(clock)
        rx.put(PassThruMsg(protocolId, J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION or extFlag, msg.txFlags, now, J2534CanData.build(id)))
        if (loopback) rx.put(PassThruMsg(protocolId, J2534RxStatus.TX_MSG_TYPE or extFlag, msg.txFlags, now, msg.data.copyOf()))
    }

    // ------------------------------------------------------------------ BackendChannel

    override fun startFlowControlFilter(filterId: Int, mask: PassThruMsg, pattern: PassThruMsg, flowControl: PassThruMsg): Int {
        if (!running) return J2534Status.ERR_INVALID_CHANNEL_ID
        for (m in listOf(mask, pattern, flowControl)) {
            if (m.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) return J2534Status.ERR_NOT_SUPPORTED
            if (m.data.size != J2534CanData.ID_BYTES) return J2534Status.ERR_INVALID_MSG
        }
        val ext = flowControl.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
        if (!ids.allows(ext)) return J2534Status.ERR_INVALID_MSG
        val maskId = J2534CanData.readId(mask.data)
        val patternId = J2534CanData.readId(pattern.data)
        val fcId = J2534CanData.readId(flowControl.data)
        val limit = if (ext) CanFrame.MAX_EXT_ID else CanFrame.MAX_STD_ID
        if (patternId and maskId !in 0..limit || fcId !in 0..limit) return J2534Status.ERR_INVALID_MSG
        synchronized(lock) {
            if (filters.containsKey(filterId)) return J2534Status.ERR_NOT_UNIQUE
            if (filters.size >= MAX_FC_FILTERS) return J2534Status.ERR_EXCEEDED_LIMIT
            for (f in filters.values) {
                if (f.extended == ext && (f.fcId == fcId || (f.pattern and f.mask) == (patternId and maskId))) {
                    return J2534Status.ERR_NOT_UNIQUE
                }
            }
            val pad = flowControl.txFlags and J2534TxFlags.ISO15765_FRAME_PAD != 0
            filters[filterId] = FcFilter(maskId, patternId, fcId, ext, pad)
        }
        return J2534Status.STATUS_NOERROR
    }

    override fun stopFlowControlFilter(filterId: Int) {
        synchronized(lock) {
            val f = filters.remove(filterId) ?: return
            f.link.reset()
            f.pendingTx?.completeExceptionally(J2534Exception(J2534Status.ERR_FAILED, "flow control filter $filterId stopped during transmission"))
            f.pendingTx = null
        }
    }

    override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
        if (!running) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
        down?.let { throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, it) }
        if (msg.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) {
            throw J2534Exception(J2534Status.ERR_NOT_SUPPORTED, "ISO15765 extended addressing is not implemented")
        }
        val (id, ext) = checkMsgCommon(msg, protocolId, ids, IsoTpPci.MAX_CLASSIC_LENGTH)
        val payload = J2534CanData.payload(msg.data)
        val pad = msg.txFlags and J2534TxFlags.ISO15765_FRAME_PAD != 0
        val capMs = if (timeoutMs > 0) timeoutMs.toLong() else options.maxBlockingTransmitMs
        val deadline = System.nanoTime() + capMs * 1_000_000L

        if (!txMutex.tryLock(capMs, TimeUnit.MILLISECONDS)) {
            throw J2534Exception(J2534Status.ERR_TIMEOUT, "previous transmission still in progress")
        }
        try {
            val future = CompletableFuture<Unit>()
            var filter: FcFilter? = null
            synchronized(lock) {
                filter = filters.values.firstOrNull { it.fcId == id && it.extended == ext }
                val f = filter
                if (f == null) {
                    if (filters.isEmpty() || payload.size > IsoTpPci.SF_MAX) {
                        throw J2534Exception(J2534Status.ERR_NO_FLOW_CONTROL, "no flow control filter for id 0x%X".format(id))
                    }
                    // Functional single frame: no flow control involved.
                    sendRaw(id, ext, singleFrame(payload), pad)
                    txDone(msg, id, ext)
                    return
                }
                f.pendingTx = future
                f.pendingMsg = msg
                try {
                    f.link.send(payload, pad)
                } catch (e: CanBusDisconnectedException) {
                    f.link.abortTx()
                    f.pendingTx = null
                    f.pendingMsg = null
                    throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, e.message ?: "bus disconnected")
                }
            }
            val waitNs = deadline - System.nanoTime()
            try {
                future.get(maxOf(waitNs, 0L), TimeUnit.NANOSECONDS)
            } catch (e: TimeoutException) {
                synchronized(lock) {
                    filter?.let {
                        if (it.pendingTx === future) {
                            it.link.abortTx()
                            it.pendingTx = null
                            it.pendingMsg = null
                        }
                    }
                }
                throw J2534Exception(J2534Status.ERR_TIMEOUT, "transmission not finished within $capMs ms")
            } catch (e: ExecutionException) {
                throw (e.cause as? J2534Exception) ?: J2534Exception(J2534Status.ERR_FAILED, e.cause?.message ?: "transmit failed")
            }
        } finally {
            txMutex.unlock()
        }
    }

    override fun receive(timeoutMs: Int): PassThruMsg? {
        if (!running) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0) * 1_000_000L
        while (true) {
            rx.poll(0)?.let { return it }
            down?.let { throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, it) }
            val left = (deadline - System.nanoTime()) / 1_000L
            if (left <= 0) return null
            rx.poll(minOf(left, 5_000L))?.let { return it }
        }
    }

    override fun applyConfig(parameter: Int, value: Int): Int {
        val c = linkConfig
        val next: IsoTpConfig = when (parameter) {
            J2534Config.ISO15765_BS -> if (value in 0..0xFF) c.copy(blockSize = value) else return J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.ISO15765_STMIN -> if (validStMin(value)) c.copy(stMinRaw = value) else return J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.BS_TX -> when (value) {
                0xFFFF -> c.copy(txBlockSizeOverride = null)
                in 0..0xFF -> c.copy(txBlockSizeOverride = value)
                else -> return J2534Status.ERR_INVALID_IOCTL_VALUE
            }
            J2534Config.STMIN_TX -> when {
                value == 0xFFFF -> c.copy(txStMinOverrideRaw = null)
                validStMin(value) -> c.copy(txStMinOverrideRaw = value)
                else -> return J2534Status.ERR_INVALID_IOCTL_VALUE
            }
            J2534Config.ISO15765_WFT_MAX -> if (value in 0..0xFF) c.copy(wftMax = value) else return J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.LOOPBACK -> return if (value == 0 || value == 1) {
                loopback = value == 1
                J2534Status.STATUS_NOERROR
            } else {
                J2534Status.ERR_INVALID_IOCTL_VALUE
            }
            J2534Config.DATA_RATE -> return if (value == baudRate) J2534Status.STATUS_NOERROR else J2534Status.ERR_NOT_SUPPORTED
            J2534Config.BIT_SAMPLE_POINT, J2534Config.SYNC_JUMP_WIDTH -> return J2534Status.STATUS_NOERROR
            else -> return J2534Status.ERR_NOT_SUPPORTED
        }
        synchronized(lock) {
            linkConfig = next
            for (f in filters.values) f.link.config = next.copy(fcPadding = f.link.config.fcPadding)
        }
        return J2534Status.STATUS_NOERROR
    }

    override fun clearRx() {
        rx.clear()
    }

    override fun close() {
        if (!running) return
        running = false
        port.close()
        worker.interrupt()
        runCatching { worker.join(500) }
        synchronized(lock) {
            for (f in filters.values) {
                f.pendingTx?.completeExceptionally(J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed"))
                f.link.reset()
            }
            filters.clear()
        }
        rx.clear()
    }

    /** Current link parameters (for tests and GET_CONFIG cross-checks). */
    val currentConfig: IsoTpConfig get() = linkConfig

    // ------------------------------------------------------------------ worker

    private fun runWorker() {
        try {
            while (running) {
                val waitUs = synchronized(lock) {
                    val now = clock.nowMicros()
                    val next = filters.values.mapNotNull { it.link.nextDeadlineMicros() }.minOrNull()
                    if (next == null) 2_000L else (next - now).coerceIn(0L, 2_000L)
                }
                val frame = if (waitUs > 0) port.poll(waitUs) else port.poll(0)
                synchronized(lock) {
                    if (frame != null && ids.allows(frame.extended)) {
                        val f = filters.values.firstOrNull { it.matches(frame) }
                        if (f != null) {
                            f.lastRxId = frame.id
                            f.link.onFrame(frame.data)
                        }
                    }
                    for (f in filters.values.toList()) f.link.tick()
                }
            }
        } catch (e: CanBusDisconnectedException) {
            markDown(e.message ?: "bus disconnected")
        } catch (e: InterruptedException) {
            // closing
        }
    }

    private fun markDown(reason: String) {
        down = reason
        synchronized(lock) {
            for (f in filters.values) {
                f.pendingTx?.completeExceptionally(J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, reason))
                f.pendingTx = null
                f.link.reset()
            }
        }
    }

    private fun sendRaw(id: Int, ext: Boolean, frame: ByteArray, pad: Boolean) {
        val bytes = if (pad && frame.size < 8) ByteArray(8) { options.padByte.toByte() }.also { frame.copyInto(it) } else frame
        try {
            port.send(CanFrame(id, ext, bytes))
        } catch (e: CanBusDisconnectedException) {
            throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, e.message ?: "bus disconnected")
        }
    }

    private fun singleFrame(payload: ByteArray): ByteArray {
        val f = ByteArray(1 + payload.size)
        f[0] = payload.size.toByte()
        payload.copyInto(f, 1)
        return f
    }

    companion object {
        /** Flow-control filters per channel (same budget as pass/block filters in 04.04). */
        const val MAX_FC_FILTERS = 10
        private val SEQ = AtomicInteger()

        fun validStMin(v: Int) = v in 0x00..0x7F || v in 0xF1..0xF9

        /** ISO-TP transmit error → J2534 status returned by PassThruWriteMsgs. */
        fun txErrorStatus(e: IsoTpError): Int = when (e) {
            IsoTpError.TIMEOUT_BS -> J2534Status.ERR_TIMEOUT
            else -> J2534Status.ERR_FAILED
        }
    }
}
