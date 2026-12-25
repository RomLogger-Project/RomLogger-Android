package io.github.zawa356.romlogger.j2534.can

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.device.NativeLoopback
import io.github.zawa356.romlogger.j2534.device.TransmitPolicies
import io.github.zawa356.romlogger.j2534.device.TransmitPolicyProvider
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Synthetic J2534 backend on a [VirtualCanBus]: protocol CAN (raw frames) and ISO15765
 * (ISO-TP segmentation done "in the adapter", as J2534 adapters do in firmware).
 *
 * Research only (Issue #50). Nothing here talks to a real adapter or vehicle; OpenPort
 * CAN on Android is not wired. As a [TransmitPolicyProvider] it states the read-only
 * [Obd2ReadOnlyPolicy] for both protocols, which [io.github.zawa356.romlogger.j2534.device.PassThruDevice]
 * enforces before anything reaches the bus; [Options.permissiveTransmitTestOnly] lifts it
 * for synthetic tests that need arbitrary frames. Channels echo LOOPBACK themselves
 * ([NativeLoopback]); the device layer does not add a second echo.
 */
class VirtualCanBackend @JvmOverloads constructor(
    private val bus: VirtualCanBus,
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    val options: Options = Options(),
) : J2534Backend, TransmitPolicyProvider {

    data class Options(
        val supportedBitRates: Set<Int> = setOf(125_000, 250_000, 500_000),
        /** Messages buffered per channel inside the backend before the oldest is dropped. */
        val rxQueueCapacity: Int = 1024,
        val nBsMicros: Long = 1_000_000L,
        val nCrMicros: Long = 1_000_000L,
        /** Byte used for ISO15765_FRAME_PAD. J2534-1 does not mandate a value; 0x00 is common. */
        val padByte: Int = 0x00,
        /** Mark received ISO15765 messages with ISO15765_PADDING_ERROR when a frame was short. */
        val rxRequirePadding: Boolean = false,
        val vbattMillivolts: Int? = null,
        /**
         * Upper bound for an ISO15765 transmit when the caller passes timeout 0. J2534 means
         * "queue and return" by 0; this backend has no TX queue, so it waits at most this long
         * (about one N_Bs budget). Kept short because PassThruDevice holds its lock meanwhile.
         */
        val maxBlockingTransmitMs: Long = 1_000L,
        /** Synthetic tests only: state a permissive transmit policy instead of [Obd2ReadOnlyPolicy]. */
        val permissiveTransmitTestOnly: Boolean = false,
    )

    override val name: String = "virtual-can"

    private val policy: TransmitPolicy =
        if (options.permissiveTransmitTestOnly) TransmitPolicies.PERMISSIVE_VIRTUAL_ONLY else Obd2ReadOnlyPolicy()

    override fun transmitPolicy(protocolId: Int): TransmitPolicy = policy

    private val channels = CopyOnWriteArrayList<BackendChannel>()

    @Volatile
    private var opened = false

    @Volatile
    private var closed = false

    override fun open() {
        if (closed) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "backend closed")
        opened = true
    }

    override fun firmwareVersion(): String = "virtual-can 0.1 (synthetic, no hardware)"

    override fun readVbattMillivolts(): Int? = options.vbattMillivolts

    override fun supportsProtocol(protocolId: Int): Boolean =
        protocolId == J2534Protocol.CAN || protocolId == J2534Protocol.ISO15765

    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        if (!opened || closed) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "backend not open")
        if (!supportsProtocol(protocolId)) {
            throw J2534Exception(J2534Status.ERR_NOT_SUPPORTED, "virtual-can does not implement ${J2534Protocol.name(protocolId)}")
        }
        val known = J2534ConnectFlags.CAN_29BIT_ID or J2534ConnectFlags.CAN_ID_BOTH
        if (flags and known.inv() != 0) {
            throw J2534Exception(J2534Status.ERR_INVALID_FLAGS, "unsupported connect flags 0x%X".format(flags))
        }
        if (baudRate !in options.supportedBitRates) {
            throw J2534Exception(J2534Status.ERR_INVALID_BAUDRATE, "baud $baudRate not in ${options.supportedBitRates}")
        }
        val ids = CanIdMode.fromFlags(flags)
        val ch: BackendChannel = if (protocolId == J2534Protocol.CAN) {
            RawCanChannel(bus.attach("raw-can#${channels.size}", baudRate), baudRate, ids, clock, options)
        } else {
            Iso15765Channel(bus.attach("iso15765#${channels.size}", baudRate), baudRate, ids, clock, options)
        }
        channels += ch
        return ch
    }

    override fun close() {
        closed = true
        opened = false
        for (c in channels) runCatching { c.close() }
        channels.clear()
    }
}

/** Which identifier lengths a channel accepts (PassThruConnect flags). */
enum class CanIdMode {
    STANDARD_ONLY, EXTENDED_ONLY, BOTH;

    fun allows(extended: Boolean): Boolean = when (this) {
        STANDARD_ONLY -> !extended
        EXTENDED_ONLY -> extended
        BOTH -> true
    }

    companion object {
        fun fromFlags(flags: Int): CanIdMode = when {
            flags and J2534ConnectFlags.CAN_ID_BOTH != 0 -> BOTH
            flags and J2534ConnectFlags.CAN_29BIT_ID != 0 -> EXTENDED_ONLY
            else -> STANDARD_ONLY
        }
    }
}

/** Bounded receive queue that drops the oldest message when full. */
internal class RxQueue(private val capacity: Int) {
    private val q = LinkedBlockingDeque<PassThruMsg>()
    val overflowCount = AtomicLong()

    fun put(msg: PassThruMsg) {
        synchronized(q) {
            while (q.size >= capacity) {
                q.pollFirst()
                overflowCount.incrementAndGet()
            }
            q.offerLast(msg)
        }
    }

    fun poll(timeoutMicros: Long): PassThruMsg? =
        if (timeoutMicros <= 0) q.pollFirst() else q.pollFirst(timeoutMicros, TimeUnit.MICROSECONDS)

    fun clear() = q.clear()
    val size: Int get() = q.size
}

/**
 * Receive timestamp in µs, unsigned 32-bit like PASSTHRU_MSG.Timestamp, never 0
 * (RomRaider's J2534Impl.isResponse ignores messages whose timestamp is 0).
 */
internal fun j2534Timestamp(clock: MonotonicClock): Long = (clock.nowMicros() and 0xFFFFFFFFL).let { if (it == 0L) 1L else it }

internal fun checkMsgCommon(msg: PassThruMsg, protocolId: Int, ids: CanIdMode, maxPayload: Int): Pair<Int, Boolean> {
    if (msg.protocolId != protocolId) {
        throw J2534Exception(J2534Status.ERR_MSG_PROTOCOL_ID, "message protocol ${J2534Protocol.name(msg.protocolId)} on a ${J2534Protocol.name(protocolId)} channel")
    }
    if (msg.data.size < J2534CanData.ID_BYTES + 1 && protocolId == J2534Protocol.ISO15765) {
        throw J2534Exception(J2534Status.ERR_INVALID_MSG, "ISO15765 message needs a 4-byte CAN id and at least one data byte")
    }
    if (msg.data.size < J2534CanData.ID_BYTES) {
        throw J2534Exception(J2534Status.ERR_INVALID_MSG, "CAN message needs a 4-byte CAN id")
    }
    if (msg.data.size - J2534CanData.ID_BYTES > maxPayload) {
        throw J2534Exception(J2534Status.ERR_INVALID_MSG, "payload ${msg.data.size - J2534CanData.ID_BYTES} > $maxPayload bytes")
    }
    val ext = msg.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
    if (!ids.allows(ext)) {
        throw J2534Exception(J2534Status.ERR_INVALID_MSG, "${if (ext) "29" else "11"}-bit message on a channel connected for $ids")
    }
    val id = J2534CanData.readId(msg.data)
    J2534CanData.checkId(id, ext)
    return id to ext
}

/** Protocol CAN: one PASSTHRU_MSG = one frame (4-byte id + ≤ 8 bytes). */
internal class RawCanChannel(
    private val port: CanBusPort,
    private val baudRate: Int,
    private val ids: CanIdMode,
    private val clock: MonotonicClock,
    options: VirtualCanBackend.Options,
) : BackendChannel, NativeLoopback {
    override val protocolId: Int = J2534Protocol.CAN
    private val echoes = RxQueue(options.rxQueueCapacity)

    @Volatile
    private var loopback = false

    @Volatile
    private var closed = false

    override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
        if (closed) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
        val (id, ext) = checkMsgCommon(msg, protocolId, ids, CanFrame.MAX_DLC)
        try {
            port.send(CanFrame(id, ext, J2534CanData.payload(msg.data)))
        } catch (e: CanBusDisconnectedException) {
            throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, e.message ?: "bus disconnected")
        }
        if (loopback) {
            echoes.put(
                PassThruMsg(
                    protocolId, J2534RxStatus.TX_MSG_TYPE or (if (ext) J2534RxStatus.CAN_29BIT_ID else 0),
                    msg.txFlags, j2534Timestamp(clock), msg.data.copyOf(),
                ),
            )
        }
    }

    override fun receive(timeoutMs: Int): PassThruMsg? {
        if (closed) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0) * 1_000_000L
        while (true) {
            echoes.poll(0)?.let { return it }
            val left = (deadline - System.nanoTime()) / 1_000L
            val frame = try {
                port.poll(minOf(left, 2_000L))
            } catch (e: CanBusDisconnectedException) {
                throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, e.message ?: "bus disconnected")
            }
            if (frame != null && ids.allows(frame.extended)) {
                return PassThruMsg(
                    protocolId, if (frame.extended) J2534RxStatus.CAN_29BIT_ID else 0, 0,
                    j2534Timestamp(clock), J2534CanData.build(frame.id, frame.data),
                )
            }
            if (left <= 0) return null
        }
    }

    override fun applyConfig(parameter: Int, value: Int): Int = when (parameter) {
        J2534Config.LOOPBACK -> if (value == 0 || value == 1) {
            loopback = value == 1
            J2534Status.STATUS_NOERROR
        } else {
            J2534Status.ERR_INVALID_IOCTL_VALUE
        }
        J2534Config.DATA_RATE -> if (value == baudRate) J2534Status.STATUS_NOERROR else J2534Status.ERR_NOT_SUPPORTED
        J2534Config.BIT_SAMPLE_POINT, J2534Config.SYNC_JUMP_WIDTH -> J2534Status.STATUS_NOERROR // no electrical model
        else -> J2534Status.ERR_NOT_SUPPORTED
    }

    override fun clearRx() {
        port.clear()
        echoes.clear()
    }

    override fun close() {
        closed = true
        port.close()
    }
}
