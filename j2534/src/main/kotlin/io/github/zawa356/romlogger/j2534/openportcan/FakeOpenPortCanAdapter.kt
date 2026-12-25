package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.MonotonicClock
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind

/**
 * Synthetic stand-in for an OpenPort-2.0-class adapter on the far side of [OpenPortCanWire]
 * (Issue #50, J2-B). It owns no USB and no hardware: its "vehicle connector" is a
 * [VirtualCanBus], so a `VirtualObd2Ecu` can sit behind it.
 *
 * What it models (see `docs/research/j2534-compat/openport-can.md`):
 * - a state machine CLOSED → OPEN → channel open, refusing calls made out of order;
 * - one channel per protocol (CAN, ISO15765), both may be open together;
 * - nothing is reported from the bus until a filter exists on the channel;
 * - ISO-TP done inside the adapter. The fake's "firmware" is the existing
 *   [VirtualCanBackend] (`IsoTpLink` / `Iso15765Channel`), so segmentation, flow control
 *   and the N_Cr / sequence checks are the already tested ones;
 * - long ISO15765 messages reported in several parts ([Options.partDataBytes]).
 *
 * It is NOT a model of the adapter's USB byte stream, timing or buffer sizes, and passing a
 * test against it says nothing about a real adapter.
 *
 * Faults: [unplug], [commandsSilent], [injectVehicleFrameFault] (+ [VehicleFrameFaults]).
 */
class FakeOpenPortCanAdapter @JvmOverloads constructor(
    private val bus: VirtualCanBus,
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val options: Options = Options(),
) : OpenPortCanWire {

    data class Options(
        /** Payload bytes per reported part of an ISO15765 message (illustrative, not a measured value of ours). */
        val partDataBytes: Int = 70,
        val maxFiltersPerChannel: Int = 10,
        /** ISO-TP timers of the fake firmware; short values keep fault tests fast. */
        val nBsMicros: Long = 1_000_000L,
        val nCrMicros: Long = 1_000_000L,
        val batteryMillivolts: Int? = null,
        val identification: String = "fake-openport-can 0.1 (synthetic, no hardware)",
    ) {
        init {
            require(partDataBytes > 0) { "partDataBytes must be positive" }
        }
    }

    enum class State { CLOSED, OPEN, UNPLUGGED }

    private class AdapterFilter(val id: Int, val type: Int, mask: ByteArray, pattern: ByteArray) {
        private val m = mask.copyOf()
        private val p = pattern.copyOf()

        fun matches(data: ByteArray): Boolean {
            if (data.size < m.size) return false
            for (i in m.indices) if ((data[i].toInt() and m[i].toInt()) != (p[i].toInt() and m[i].toInt())) return false
            return true
        }
    }

    private class Channel(val protocolId: Int, val firmware: BackendChannel) {
        val filters = LinkedHashMap<Int, AdapterFilter>()
        val pending = ArrayDeque<OpenPortCanRecord>()
    }

    private val lock = Any()
    private var firmware: VirtualCanBackend? = null
    private val channels = HashMap<Int, Channel>()
    private var nextFilterId = 0

    @Volatile
    var state: State = State.CLOSED
        private set

    /** Fault: the adapter stops answering — every command fails with ERR_TIMEOUT, nothing is reported. */
    @Volatile
    var commandsSilent: Boolean = false

    /** Messages accepted by [transmit] (i.e. that reached the adapter), for "nothing was sent" assertions. */
    @Volatile
    var transmitCount: Int = 0
        private set

    /** Every wire call that reached the adapter, in order. */
    val commandLog: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    val openChannelProtocols: Set<Int> get() = synchronized(lock) { channels.keys.toSet() }

    /** Fault: the USB link goes away. Every later call fails with ERR_DEVICE_NOT_CONNECTED. */
    fun unplug() {
        synchronized(lock) {
            state = State.UNPLUGGED
            releaseAll()
        }
    }

    /**
     * Fault on the vehicle side of the adapter: [fault] sees every frame that a node other
     * than this adapter puts on the bus and returns what actually arrives (empty = lost).
     * Null removes the fault.
     */
    fun injectVehicleFrameFault(fault: ((CanFrame) -> List<CanFrame>)?) {
        bus.faultInjector = if (fault == null) {
            null
        } else {
            { sender, frame -> if (isAdapterPort(sender)) listOf(frame) else fault(frame) }
        }
    }

    // ------------------------------------------------------------------ OpenPortCanWire

    override fun open(): String = synchronized(lock) {
        command("open")
        if (state == State.OPEN) throw J2534Exception(J2534Status.ERR_DEVICE_IN_USE, "adapter already open")
        firmware = VirtualCanBackend(
            bus, clock,
            VirtualCanBackend.Options(nBsMicros = options.nBsMicros, nCrMicros = options.nCrMicros),
        ).also { it.open() }
        state = State.OPEN
        options.identification
    }

    override fun openChannel(protocolId: Int, flags: Int, baudRate: Int): Unit = synchronized(lock) {
        command("openChannel($protocolId, 0x%X, $baudRate)".format(flags))
        val fw = requireOpen()
        if (protocolId != J2534Protocol.CAN && protocolId != J2534Protocol.ISO15765) {
            throw J2534Exception(J2534Status.ERR_INVALID_PROTOCOL_ID, "fake adapter models CAN and ISO15765 only")
        }
        if (channels.containsKey(protocolId)) {
            throw J2534Exception(J2534Status.ERR_CHANNEL_IN_USE, "${J2534Protocol.name(protocolId)} channel already open")
        }
        channels[protocolId] = Channel(protocolId, fw.connect(protocolId, flags, baudRate))
    }

    override fun closeChannel(protocolId: Int): Unit = synchronized(lock) {
        command("closeChannel($protocolId)")
        requireOpen()
        channels.remove(protocolId)?.let { runCatching { it.firmware.close() } }
    }

    override fun startFilter(protocolId: Int, type: Int, txFlags: Int, mask: ByteArray, pattern: ByteArray, flowControl: ByteArray?): Int =
        synchronized(lock) {
            command("startFilter($protocolId, type=$type)")
            val ch = channel(protocolId)
            if (type !in J2534Filter.PASS_FILTER..J2534Filter.FLOW_CONTROL_FILTER) {
                throw J2534Exception(J2534Status.ERR_INVALID_FILTER_ID, "no filter type $type")
            }
            val isFc = type == J2534Filter.FLOW_CONTROL_FILTER
            if (mask.isEmpty() || mask.size != pattern.size || (isFc && flowControl?.size != mask.size) || (!isFc && flowControl != null)) {
                throw J2534Exception(J2534Status.ERR_INVALID_MSG, "filter messages have inconsistent lengths")
            }
            if (isFc && protocolId != J2534Protocol.ISO15765) {
                throw J2534Exception(J2534Status.ERR_INVALID_MSG, "flow control filter on a non-ISO15765 channel")
            }
            if (ch.filters.size >= options.maxFiltersPerChannel) {
                throw J2534Exception(J2534Status.ERR_EXCEEDED_LIMIT, "${options.maxFiltersPerChannel} filters already on this channel")
            }
            val id = nextFilterId++
            if (isFc) {
                fun msg(d: ByteArray, flags: Int) = PassThruMsg(protocolId, 0, flags, 0, d.copyOf())
                val st = ch.firmware.startFlowControlFilter(id, msg(mask, txFlags), msg(pattern, txFlags), msg(flowControl!!, txFlags))
                if (st != J2534Status.STATUS_NOERROR) throw J2534Exception(st, "adapter refused the flow control filter")
            }
            ch.filters[id] = AdapterFilter(id, type, mask, pattern)
            id
        }

    override fun stopFilter(protocolId: Int, adapterFilterId: Int): Unit = synchronized(lock) {
        command("stopFilter($protocolId, $adapterFilterId)")
        val ch = channel(protocolId)
        val f = ch.filters.remove(adapterFilterId)
            ?: throw J2534Exception(J2534Status.ERR_INVALID_FILTER_ID, "no filter $adapterFilterId")
        if (f.type == J2534Filter.FLOW_CONTROL_FILTER) ch.firmware.stopFlowControlFilter(adapterFilterId)
    }

    override fun transmit(protocolId: Int, txFlags: Int, data: ByteArray, budgetMs: Int) {
        val ch = synchronized(lock) {
            command("transmit($protocolId, ${data.size} bytes)")
            channel(protocolId).also { transmitCount++ }
        }
        if (budgetMs <= 0) throw J2534Exception(J2534Status.ERR_TIMEOUT, "transmit budget must be positive")
        ch.firmware.transmit(PassThruMsg(protocolId, 0, txFlags, 0, data.copyOf()), budgetMs)
    }

    override fun poll(protocolId: Int, timeoutMs: Int): OpenPortCanRecord? {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0) * 1_000_000L
        while (true) {
            if (commandsSilent && state == State.OPEN) return null
            val ch = synchronized(lock) {
                val c = channel(protocolId, log = false)
                c.pending.removeFirstOrNull()?.let { return it }
                c
            }
            val leftMs = (deadline - System.nanoTime()) / 1_000_000L
            // Short slices so unplug() from another thread is noticed while waiting.
            val msg = try {
                ch.firmware.receive(leftMs.coerceIn(0L, POLL_SLICE_MS).toInt())
            } catch (e: J2534Exception) {
                synchronized(lock) { channel(protocolId, log = false) } // unplugged / closed meanwhile → that error wins
                throw e
            }
            if (msg != null) synchronized(lock) { ch.pending += toRecords(ch, msg) }
            if (msg == null && leftMs <= 0) return null
        }
    }

    override fun setConfig(protocolId: Int, parameter: Int, value: Int): Unit = synchronized(lock) {
        command("setConfig($protocolId, 0x%X, $value)".format(parameter))
        val st = channel(protocolId).firmware.applyConfig(parameter, value)
        if (st != J2534Status.STATUS_NOERROR) throw J2534Exception(st, "adapter refused parameter 0x%X".format(parameter))
    }

    override fun readBatteryMillivolts(): Int? = synchronized(lock) {
        command("readBattery")
        requireOpen()
        options.batteryMillivolts
    }

    override fun close() {
        synchronized(lock) {
            commandLog += "close"
            releaseAll()
            if (state == State.OPEN) state = State.CLOSED
        }
    }

    // ------------------------------------------------------------------ internals

    private fun command(text: String) {
        if (state == State.UNPLUGGED) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "adapter unplugged")
        if (commandsSilent) throw J2534Exception(J2534Status.ERR_TIMEOUT, "adapter did not answer")
        commandLog += text
    }

    private fun requireOpen(): VirtualCanBackend = when (state) {
        State.UNPLUGGED -> throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "adapter unplugged")
        State.CLOSED -> throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "adapter not open")
        State.OPEN -> firmware!!
    }

    private fun channel(protocolId: Int, log: Boolean = true): Channel {
        requireOpen()
        return channels[protocolId]
            ?: throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "${J2534Protocol.name(protocolId)} channel not open" + if (log) "" else " (poll)")
    }

    private fun releaseAll() {
        for (c in channels.values) runCatching { c.firmware.close() }
        channels.clear()
        firmware?.close()
        firmware = null
    }

    private fun isAdapterPort(sender: String) = sender.startsWith("raw-can#") || sender.startsWith("iso15765#")

    /** Firmware message → what the adapter reports to the host (empty when no filter lets it through). */
    private fun toRecords(ch: Channel, m: PassThruMsg): List<OpenPortCanRecord> {
        val ext = m.rxStatus and J2534RxStatus.CAN_29BIT_ID != 0
        fun rec(kind: Kind, data: ByteArray) = OpenPortCanRecord(ch.protocolId, kind, ext, m.timestampUs, data)
        if (m.rxStatus and J2534RxStatus.TX_MSG_TYPE != 0) {
            // Loopback echoes are not modelled (unconfirmed adapter behaviour); only the transmit indication is.
            return if (m.rxStatus and J2534RxStatus.TX_INDICATION != 0) listOf(rec(Kind.TX_DONE, m.data)) else emptyList()
        }
        if (!passes(ch, m.data)) return emptyList()
        if (ch.protocolId == J2534Protocol.CAN) return listOf(rec(Kind.RAW_FRAME, m.data))
        if (m.rxStatus and J2534RxStatus.START_OF_MESSAGE != 0) return listOf(rec(Kind.MESSAGE_START, m.data))
        val id = m.data.copyOfRange(0, J2534CanData.ID_BYTES)
        val payload = J2534CanData.payload(m.data)
        val out = ArrayList<OpenPortCanRecord>()
        var at = 0
        do {
            val end = minOf(at + options.partDataBytes, payload.size)
            out += rec(if (end == payload.size) Kind.MESSAGE_END else Kind.MESSAGE_PART, id + payload.copyOfRange(at, end))
            at = end
        } while (at < payload.size)
        return out
    }

    /** J2534 filter rule inside the adapter: at least one pass / flow-control match and no block match. */
    private fun passes(ch: Channel, data: ByteArray): Boolean {
        var pass = false
        for (f in ch.filters.values) {
            if (!f.matches(data)) continue
            if (f.type == J2534Filter.BLOCK_FILTER) return false
            pass = true
        }
        return pass
    }

    /** Ready-made vehicle-side faults for [injectVehicleFrameFault] (ISO-TP consecutive frames = PCI 0x2n). */
    object VehicleFrameFaults {
        private fun isConsecutive(f: CanFrame) = f.data.isNotEmpty() && (f.data[0].toInt() and 0xF0) == 0x20

        /** Loses the [n]-th consecutive frame (1-based) seen from now on. */
        @JvmStatic
        fun dropConsecutiveFrame(n: Int = 1): (CanFrame) -> List<CanFrame> {
            var seen = 0
            return { f -> if (isConsecutive(f) && ++seen == n) emptyList() else listOf(f) }
        }

        /** Delivers the first two consecutive frames seen from now on in the wrong order. */
        @JvmStatic
        fun swapFirstTwoConsecutiveFrames(): (CanFrame) -> List<CanFrame> {
            var held: CanFrame? = null
            var done = false
            return { f ->
                val h = held
                when {
                    done || !isConsecutive(f) -> listOf(f)
                    h == null -> { held = f; emptyList() }
                    else -> { done = true; held = null; listOf(f, h) }
                }
            }
        }
    }

    private companion object {
        const val POLL_SLICE_MS = 10L
    }
}
