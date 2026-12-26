package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Limits
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy

/** Creates the backend for PassThruOpen(name); throws [J2534Exception] for an unknown name. */
fun interface BackendFactory {
    fun create(name: String?): J2534Backend
}

/**
 * Optional interface of a [J2534Backend]: the transmit policy of a protocol channel.
 * A backend that does not implement it gets [TransmitPolicies.DENY_ALL] (nothing is sent).
 */
interface TransmitPolicyProvider {
    fun transmitPolicy(protocolId: Int): TransmitPolicy
}

/**
 * Optional interface of a [BackendChannel]: the channel produces its own loopback echoes
 * (rxStatus [J2534RxStatus.TX_MSG_TYPE]) once LOOPBACK = 1 has been applied through
 * [BackendChannel.applyConfig]. The device layer then does not add its own echo, so each
 * transmitted message is echoed exactly once. Channels without it (K-Line backends) get
 * the device-generated echo.
 */
interface NativeLoopback

object TransmitPolicies {
    /** Default for backends that do not state a policy: refuse every transmit. */
    @JvmField
    val DENY_ALL = TransmitPolicy { "no transmit policy for this channel" }

    /** Virtual/mock backends only (tests); never for a real adapter. */
    @JvmField
    val PERMISSIVE_VIRTUAL_ONLY = TransmitPolicy { null }
}

data class PassThruDeviceOptions(
    /** Messages kept per channel; further received messages are dropped and reported. */
    val rxBufferCapacity: Int = 256,
    /** Longest single wait handed to [BackendChannel.receive] inside one ReadMsgs. */
    val receiveSliceMs: Int = 50,
    val dllVersion: String = "romlogger-j2534-experimental 0.1 (Issue #50)",
    val apiVersion: String = "04.04",
) {
    init {
        require(rxBufferCapacity >= 1 && receiveSliceMs >= 1)
    }
}

/**
 * J2534-1 (04.04 style) device layer over [J2534Backend]s: IDs, lifecycle, config table,
 * filters, receive buffer, timeouts, loopback, timestamps and last-error.
 *
 * Threading: designed for one owner thread (as most J2534 clients use a DLL). Every call is
 * `@Synchronized`, so a close() from another thread is safe but waits for a blocking
 * ReadMsgs/WriteMsgs in progress to return.
 *
 * Semantics chosen where the API leaves room (see docs/research/j2534-compat/jb-notes.md):
 * - One device per [PassThruDevice] instance ("one DLL, one adapter"); a second open while
 *   it is open returns ERR_DEVICE_IN_USE.
 * - Device and channel IDs come from one counter, so an ID is never both.
 * - Last error is the text of the most recent failing call (not cleared on success).
 * - Timestamps: a non-zero timestamp from the backend (adapter time base) is kept;
 *   otherwise the message is stamped from the injected [Clock] (microseconds since
 *   PassThruOpen, unsigned 32 bit). A delivered timestamp is never 0 (RomRaider ignores
 *   messages with timestamp 0); the 32-bit wrap skips 0.
 * - Loopback: channels implementing [NativeLoopback] (CAN / ISO15765) echo by themselves;
 *   for the others this layer produces the echo after the backend reports the transmit
 *   done. Echoes carry [J2534RxStatus.TX_MSG_TYPE].
 * - Filtering: on ISO15765, messages with TX_MSG_TYPE (loopback echoes, TX_INDICATION
 *   0x09) are delivered without filter matching; received messages (including
 *   START_OF_MESSAGE indications) are delivered when a flow-control or pass filter matches
 *   and no block filter does. On other protocols every message, echoes included, goes
 *   through pass/block filters.
 * - TxFlags: only flags meaningful for the protocol are accepted (ISO9141/ISO14230:
 *   WAIT_P3_MIN_ONLY; CAN/ISO15765: ISO15765_FRAME_PAD, ISO15765_ADDR_TYPE, CAN_29BIT_ID);
 *   others → ERR_INVALID_FLAGS, nothing sent.
 * - Unsupported by design (ERR_NOT_SUPPORTED): programming voltage, periodic messages,
 *   FIVE_BAUD_INIT/FAST_INIT, functional message lookup tables, READ_PROG_VOLTAGE.
 */
class PassThruDevice @JvmOverloads constructor(
    private val factory: BackendFactory,
    private val clock: Clock,
    private val options: PassThruDeviceOptions = PassThruDeviceOptions(),
) : PassThruApi {

    private inner class Device(val id: Int, val backend: J2534Backend, val openedAtMs: Long) {
        val channels = LinkedHashMap<Int, Channel>()
    }

    private inner class Channel(
        val id: Int,
        val device: Device,
        val protocolId: Int,
        val backend: BackendChannel,
        val config: ChannelConfig,
        val policy: TransmitPolicy,
    ) {
        val filters = MsgFilters()
        val rx = ArrayDeque<PassThruMsg>()
        var overflowed = false
        var droppedMessages = 0L
    }

    private var nextId = 1
    private var device: Device? = null
    private val channels = HashMap<Int, Channel>()
    private var lastError = ""

    /** Messages dropped because a channel's receive buffer was full (diagnostics). */
    @get:Synchronized
    val droppedRxMessages: Long get() = channels.values.sumOf { it.droppedMessages }

    // ---- helpers -------------------------------------------------------------------------

    private fun allocId(): Int = nextId++.also { if (nextId <= 0) nextId = 1 }

    private fun fail(status: Int, text: String): Int {
        lastError = "${S.name(status)}: $text"
        return status
    }

    private inline fun guarded(op: String, block: () -> Int): Int = try {
        block()
    } catch (e: J2534Exception) {
        fail(e.status, "$op: ${e.message}")
    } catch (e: RuntimeException) {
        fail(S.ERR_FAILED, "$op: ${e.javaClass.simpleName}: ${e.message}")
    }

    /** Microseconds since open, unsigned 32 bit, never 0 (0 is skipped at wrap too). */
    private fun nowUs(d: Device): Long = (((clock.nowMs() - d.openedAtMs) * 1000L) and 0xFFFF_FFFFL).let { if (it == 0L) 1L else it }

    private fun deviceOrNull(id: Int): Device? = device?.takeIf { it.id == id }

    private fun allowedFlags(protocolId: Int): Int = when (protocolId) {
        J2534Protocol.ISO9141, J2534Protocol.ISO14230 ->
            J2534ConnectFlags.ISO9141_NO_CHECKSUM or J2534ConnectFlags.ISO9141_K_LINE_ONLY
        J2534Protocol.CAN, J2534Protocol.ISO15765 -> J2534ConnectFlags.CAN_29BIT_ID or J2534ConnectFlags.CAN_ID_BOTH
        else -> 0
    }

    /** TxFlags a message may carry on [protocolId]; null = not checked (protocol without a backend here). */
    private fun allowedTxFlags(protocolId: Int): Int? = when (protocolId) {
        J2534Protocol.ISO9141, J2534Protocol.ISO14230 -> J2534TxFlags.WAIT_P3_MIN_ONLY
        J2534Protocol.CAN, J2534Protocol.ISO15765 ->
            J2534TxFlags.ISO15765_FRAME_PAD or J2534TxFlags.ISO15765_ADDR_TYPE or J2534TxFlags.CAN_29BIT_ID
        else -> null
    }

    private fun filterAccepts(ch: Channel, msg: PassThruMsg): Boolean {
        if (ch.protocolId == J2534Protocol.ISO15765 && msg.rxStatus and J2534RxStatus.TX_MSG_TYPE != 0) return true
        return ch.filters.accepts(msg)
    }

    /** Puts [msg] into [ch]'s buffer if the filters accept it. */
    private fun deliver(ch: Channel, msg: PassThruMsg) {
        if (!filterAccepts(ch, msg)) return
        if (ch.rx.size >= options.rxBufferCapacity) {
            ch.overflowed = true
            ch.droppedMessages++
            return
        }
        val ts = msg.timestampUs and 0xFFFF_FFFFL
        msg.timestampUs = if (ts != 0L) ts else nowUs(ch.device)
        ch.rx.addLast(msg)
    }

    /** Pulls one message from the backend into the buffer; false when none arrived. */
    private fun pull(ch: Channel, waitMs: Int): Boolean {
        val m = ch.backend.receive(waitMs) ?: return false
        val copy = m.copy().also { it.protocolId = ch.protocolId }
        deliver(ch, copy)
        return true
    }

    // ---- open / close --------------------------------------------------------------------

    @Synchronized
    override fun passThruOpen(name: String?, deviceId: IntArray): Int = guarded("PassThruOpen") {
        if (deviceId.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "PassThruOpen: deviceId")
        if (device != null) return fail(S.ERR_DEVICE_IN_USE, "PassThruOpen: device already open")
        val backend = factory.create(name)
        try {
            backend.open()
        } catch (e: Throwable) {
            backend.close()
            throw e
        }
        val d = Device(allocId(), backend, clock.nowMs())
        device = d
        deviceId[0] = d.id
        S.STATUS_NOERROR
    }

    @Synchronized
    override fun passThruClose(deviceId: Int): Int {
        val d = deviceOrNull(deviceId) ?: return fail(S.ERR_INVALID_DEVICE_ID, "PassThruClose: $deviceId")
        var firstError: String? = null
        for (ch in d.channels.values.toList()) {
            releaseChannel(ch)?.let { if (firstError == null) firstError = it }
        }
        device = null
        try { d.backend.close() } catch (e: RuntimeException) {
            if (firstError == null) firstError = "backend close: ${e.javaClass.simpleName}"
        }
        // Close always releases; problems during release are only reported as text.
        firstError?.let { lastError = "PassThruClose released with problems: $it" }
        return S.STATUS_NOERROR
    }

    /** Releases everything of [ch]; returns a problem description or null. Never throws. */
    private fun releaseChannel(ch: Channel): String? {
        var problem: String? = null
        for (f in ch.filters.clear()) {
            if (f.type == J2534Filter.FLOW_CONTROL_FILTER) {
                try { ch.backend.stopFlowControlFilter(f.id) } catch (e: RuntimeException) { problem = "stop FC filter: ${e.message}" }
            }
        }
        ch.rx.clear()
        try { ch.backend.close() } catch (e: RuntimeException) { problem = problem ?: "channel close: ${e.message}" }
        ch.device.channels.remove(ch.id)
        channels.remove(ch.id)
        return problem
    }

    // ---- connect / disconnect ------------------------------------------------------------

    @Synchronized
    override fun passThruConnect(deviceId: Int, protocolId: Int, flags: Int, baudRate: Int, channelId: IntArray): Int =
        guarded("PassThruConnect") {
            if (channelId.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "PassThruConnect: channelId")
            val d = deviceOrNull(deviceId) ?: return fail(S.ERR_INVALID_DEVICE_ID, "PassThruConnect: $deviceId")
            if (protocolId !in J2534Protocol.J1850VPW..J2534Protocol.SCI_B_TRANS || !d.backend.supportsProtocol(protocolId)) {
                return fail(S.ERR_INVALID_PROTOCOL_ID, "PassThruConnect: ${J2534Protocol.name(protocolId)} not supported by ${d.backend.name}")
            }
            if (d.channels.values.any { it.protocolId == protocolId }) {
                return fail(S.ERR_CHANNEL_IN_USE, "PassThruConnect: ${J2534Protocol.name(protocolId)} already connected")
            }
            if (flags and allowedFlags(protocolId).inv() != 0) {
                return fail(S.ERR_INVALID_FLAGS, "PassThruConnect: flags 0x%X".format(flags))
            }
            if (baudRate <= 0) return fail(S.ERR_INVALID_BAUDRATE, "PassThruConnect: $baudRate")
            val bc = d.backend.connect(protocolId, flags, baudRate)
            val policy = (d.backend as? TransmitPolicyProvider)?.transmitPolicy(protocolId) ?: TransmitPolicies.DENY_ALL
            val ch = Channel(allocId(), d, protocolId, bc, ChannelConfig(protocolId, baudRate), policy)
            d.channels[ch.id] = ch
            channels[ch.id] = ch
            channelId[0] = ch.id
            S.STATUS_NOERROR
        }

    @Synchronized
    override fun passThruDisconnect(channelId: Int): Int {
        val ch = channels[channelId] ?: return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruDisconnect: $channelId")
        releaseChannel(ch)?.let { lastError = "PassThruDisconnect released with problems: $it" }
        return S.STATUS_NOERROR
    }

    // ---- read / write --------------------------------------------------------------------

    @Synchronized
    override fun passThruReadMsgs(channelId: Int, msgs: Array<PassThruMsg?>, numMsgs: IntArray, timeoutMs: Int): Int {
        if (numMsgs.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "PassThruReadMsgs: numMsgs")
        val ch = channels[channelId] ?: run { numMsgs[0] = 0; return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruReadMsgs: $channelId") }
        val wanted = numMsgs[0]
        numMsgs[0] = 0
        if (wanted < 0 || wanted > msgs.size) return fail(S.ERR_NULL_PARAMETER, "PassThruReadMsgs: numMsgs $wanted > array ${msgs.size}")
        if (timeoutMs < 0) return fail(S.ERR_FAILED, "PassThruReadMsgs: negative timeout")
        if (wanted == 0) return S.STATUS_NOERROR
        var count = 0
        fun take() { while (count < wanted && ch.rx.isNotEmpty()) msgs[count++] = ch.rx.removeFirst() }
        try {
            take()
            if (timeoutMs == 0) {
                // Collect what the backend already holds, without waiting (bounded).
                var polls = 0
                while (count < wanted && polls++ < options.rxBufferCapacity * 4 && pull(ch, 0)) take()
            } else {
                val deadline = clock.nowMs() + timeoutMs
                var idle = 0
                val maxIdle = timeoutMs / options.receiveSliceMs + 2
                while (count < wanted) {
                    val remaining = deadline - clock.nowMs()
                    if (remaining <= 0 || idle >= maxIdle) break
                    if (pull(ch, minOf(remaining, options.receiveSliceMs.toLong()).toInt())) take() else idle++
                }
            }
        } catch (e: J2534Exception) {
            numMsgs[0] = count
            return fail(e.status, "PassThruReadMsgs: ${e.message}")
        } catch (e: RuntimeException) {
            numMsgs[0] = count
            return fail(S.ERR_FAILED, "PassThruReadMsgs: ${e.javaClass.simpleName}")
        }
        numMsgs[0] = count
        if (ch.overflowed) {
            ch.overflowed = false
            return fail(S.ERR_BUFFER_OVERFLOW, "PassThruReadMsgs: receive buffer overflowed (${ch.droppedMessages} dropped so far)")
        }
        return when {
            count == wanted -> S.STATUS_NOERROR
            count == 0 && timeoutMs == 0 -> fail(S.ERR_BUFFER_EMPTY, "PassThruReadMsgs: no message")
            else -> fail(S.ERR_TIMEOUT, "PassThruReadMsgs: $count of $wanted within ${timeoutMs}ms")
        }
    }

    @Synchronized
    override fun passThruWriteMsgs(channelId: Int, msgs: Array<PassThruMsg>, numMsgs: IntArray, timeoutMs: Int): Int {
        if (numMsgs.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "PassThruWriteMsgs: numMsgs")
        val ch = channels[channelId] ?: run { numMsgs[0] = 0; return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruWriteMsgs: $channelId") }
        val wanted = numMsgs[0]
        numMsgs[0] = 0
        if (wanted < 0 || wanted > msgs.size) return fail(S.ERR_NULL_PARAMETER, "PassThruWriteMsgs: numMsgs $wanted > array ${msgs.size}")
        if (timeoutMs < 0) return fail(S.ERR_FAILED, "PassThruWriteMsgs: negative timeout")
        for (i in 0 until wanted) {
            // A Java caller can leave a slot null; the native API answers that with a status.
            @Suppress("UNCHECKED_CAST")
            val msg = (msgs as Array<PassThruMsg?>)[i] ?: return fail(S.ERR_NULL_PARAMETER, "PassThruWriteMsgs[$i]: null message")
            if (msg.protocolId != ch.protocolId) {
                return fail(S.ERR_MSG_PROTOCOL_ID, "PassThruWriteMsgs[$i]: ${J2534Protocol.name(msg.protocolId)} on ${J2534Protocol.name(ch.protocolId)} channel")
            }
            if (msg.data.isEmpty() || msg.data.size > J2534Limits.MAX_MSG_DATA) {
                return fail(S.ERR_INVALID_MSG, "PassThruWriteMsgs[$i]: data size ${msg.data.size}")
            }
            allowedTxFlags(ch.protocolId)?.let { allowed ->
                if (msg.txFlags and allowed.inv() != 0) {
                    return fail(S.ERR_INVALID_FLAGS, "PassThruWriteMsgs[$i]: TxFlags 0x%X not valid on ${J2534Protocol.name(ch.protocolId)}".format(msg.txFlags))
                }
            }
            val out = msg.copy()
            // Fail closed: a policy that cannot judge the message (throws) refuses it.
            val refusal = try {
                ch.policy.check(out)
            } catch (e: RuntimeException) {
                "policy could not check the message (${e.javaClass.simpleName})"
            }
            refusal?.let { return fail(S.ERR_INVALID_MSG, "PassThruWriteMsgs[$i]: refused by transmit policy: $it") }
            try {
                ch.backend.transmit(out, timeoutMs)
            } catch (e: J2534Exception) {
                return fail(e.status, "PassThruWriteMsgs[$i]: ${e.message}")
            } catch (e: RuntimeException) {
                return fail(S.ERR_FAILED, "PassThruWriteMsgs[$i]: ${e.javaClass.simpleName}")
            }
            numMsgs[0] = i + 1
            if (ch.config.loopback && ch.backend !is NativeLoopback) {
                deliver(ch, out.copy().also { it.rxStatus = J2534RxStatus.TX_MSG_TYPE; it.protocolId = ch.protocolId })
            }
        }
        return S.STATUS_NOERROR
    }

    // ---- periodic (refused) --------------------------------------------------------------

    @Synchronized
    override fun passThruStartPeriodicMsg(channelId: Int, msg: PassThruMsg, msgId: IntArray, timeIntervalMs: Int): Int {
        if (channels[channelId] == null) return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruStartPeriodicMsg: $channelId")
        return fail(S.ERR_NOT_SUPPORTED, "PassThruStartPeriodicMsg: no unattended transmit in this research layer")
    }

    @Synchronized
    override fun passThruStopPeriodicMsg(channelId: Int, msgId: Int): Int {
        if (channels[channelId] == null) return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruStopPeriodicMsg: $channelId")
        return fail(S.ERR_NOT_SUPPORTED, "PassThruStopPeriodicMsg: periodic messages are not supported")
    }

    // ---- filters -------------------------------------------------------------------------

    @Synchronized
    override fun passThruStartMsgFilter(
        channelId: Int,
        filterType: Int,
        mask: PassThruMsg,
        pattern: PassThruMsg,
        flowControl: PassThruMsg?,
        filterId: IntArray,
    ): Int = guarded("PassThruStartMsgFilter") {
        if (filterId.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "PassThruStartMsgFilter: filterId")
        val ch = channels[channelId] ?: return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruStartMsgFilter: $channelId")
        if (filterType !in J2534Filter.PASS_FILTER..J2534Filter.FLOW_CONTROL_FILTER) {
            return fail(S.ERR_FAILED, "PassThruStartMsgFilter: unknown filter type $filterType")
        }
        if (mask.protocolId != ch.protocolId || pattern.protocolId != ch.protocolId) {
            return fail(S.ERR_MSG_PROTOCOL_ID, "PassThruStartMsgFilter: mask/pattern protocol")
        }
        if (mask.data.isEmpty() || mask.data.size > J2534Limits.MAX_FILTER_BYTES || mask.data.size != pattern.data.size) {
            return fail(S.ERR_INVALID_MSG, "PassThruStartMsgFilter: mask ${mask.data.size} / pattern ${pattern.data.size} bytes")
        }
        if (filterType == J2534Filter.FLOW_CONTROL_FILTER) {
            if (ch.protocolId != J2534Protocol.ISO15765) {
                return fail(S.ERR_NOT_SUPPORTED, "PassThruStartMsgFilter: FLOW_CONTROL_FILTER only on ISO15765")
            }
            val fc = flowControl ?: return fail(S.ERR_NULL_PARAMETER, "PassThruStartMsgFilter: flow control message")
            if (fc.protocolId != ch.protocolId || fc.data.size != mask.data.size) {
                return fail(S.ERR_INVALID_MSG, "PassThruStartMsgFilter: flow control message shape")
            }
            if (ch.filters.count(J2534Filter.FLOW_CONTROL_FILTER) >= J2534Limits.MAX_FILTERS) {
                return fail(S.ERR_EXCEEDED_LIMIT, "PassThruStartMsgFilter: flow control filters")
            }
            val id = allocId()
            val st = ch.backend.startFlowControlFilter(id, mask.copy(), pattern.copy(), fc.copy())
            if (st != S.STATUS_NOERROR) return fail(st, "PassThruStartMsgFilter: backend refused flow control filter")
            ch.filters.add(MsgFilter(id, filterType, mask.data, pattern.data))
            filterId[0] = id
            return S.STATUS_NOERROR
        }
        // PASS/BLOCK: a supplied flowControl message is ignored (it must be NULL per API).
        if (ch.filters.countPassBlock() >= J2534Limits.MAX_FILTERS) {
            return fail(S.ERR_EXCEEDED_LIMIT, "PassThruStartMsgFilter: ${J2534Limits.MAX_FILTERS} filters already")
        }
        if (filterType == J2534Filter.PASS_FILTER) ch.backend.startPassFilter()
        val id = allocId()
        ch.filters.add(MsgFilter(id, filterType, mask.data, pattern.data))
        filterId[0] = id
        S.STATUS_NOERROR
    }

    @Synchronized
    override fun passThruStopMsgFilter(channelId: Int, filterId: Int): Int {
        val ch = channels[channelId] ?: return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruStopMsgFilter: $channelId")
        val f = ch.filters.remove(filterId) ?: return fail(S.ERR_INVALID_FILTER_ID, "PassThruStopMsgFilter: $filterId")
        if (f.type == J2534Filter.FLOW_CONTROL_FILTER) {
            try { ch.backend.stopFlowControlFilter(f.id) } catch (e: RuntimeException) {
                lastError = "PassThruStopMsgFilter: backend: ${e.message}"
            }
        }
        return S.STATUS_NOERROR
    }

    // ---- device-level --------------------------------------------------------------------

    @Synchronized
    override fun passThruSetProgrammingVoltage(deviceId: Int, pinNumber: Int, voltage: Int): Int {
        if (deviceOrNull(deviceId) == null) return fail(S.ERR_INVALID_DEVICE_ID, "PassThruSetProgrammingVoltage: $deviceId")
        return fail(S.ERR_NOT_SUPPORTED, "PassThruSetProgrammingVoltage: refused (read-only research layer)")
    }

    @Synchronized
    override fun passThruReadVersion(deviceId: Int, version: PassThruVersion): Int = guarded("PassThruReadVersion") {
        val d = deviceOrNull(deviceId) ?: return fail(S.ERR_INVALID_DEVICE_ID, "PassThruReadVersion: $deviceId")
        version.firmwareVersion = d.backend.firmwareVersion()
        version.dllVersion = options.dllVersion
        version.apiVersion = options.apiVersion
        S.STATUS_NOERROR
    }

    @Synchronized
    override fun passThruGetLastError(): String = lastError

    @Synchronized
    override fun passThruIoctl(id: Int, ioctlId: Int, input: Any?, output: Any?): Int = guarded("PassThruIoctl") {
        when (ioctlId) {
            J2534Ioctl.READ_VBATT -> {
                // Accepts the device ID (API) or one of its channel IDs (some clients use it).
                val d = deviceOrNull(id) ?: channels[id]?.device ?: return fail(S.ERR_INVALID_DEVICE_ID, "READ_VBATT: $id")
                val out = output as? IntArray
                if (out == null || out.isEmpty()) return fail(S.ERR_NULL_PARAMETER, "READ_VBATT: output IntArray(1)")
                val mv = d.backend.readVbattMillivolts() ?: return fail(S.ERR_NOT_SUPPORTED, "READ_VBATT: adapter cannot measure pin 16")
                out[0] = mv
                return S.STATUS_NOERROR
            }
            J2534Ioctl.READ_PROG_VOLTAGE -> {
                if (deviceOrNull(id) == null && channels[id] == null) return fail(S.ERR_INVALID_DEVICE_ID, "READ_PROG_VOLTAGE: $id")
                return fail(S.ERR_NOT_SUPPORTED, "READ_PROG_VOLTAGE: programming voltage not supported")
            }
        }
        val ch = channels[id] ?: return fail(S.ERR_INVALID_CHANNEL_ID, "PassThruIoctl 0x%X: channel $id".format(ioctlId))
        when (ioctlId) {
            J2534Ioctl.GET_CONFIG -> getConfig(ch, input)
            J2534Ioctl.SET_CONFIG -> setConfig(ch, input)
            J2534Ioctl.CLEAR_TX_BUFFER -> S.STATUS_NOERROR // writes are synchronous: no TX queue
            J2534Ioctl.CLEAR_RX_BUFFER -> { ch.rx.clear(); ch.overflowed = false; ch.backend.clearRx(); S.STATUS_NOERROR }
            J2534Ioctl.CLEAR_PERIODIC_MSGS -> S.STATUS_NOERROR // none can exist
            J2534Ioctl.CLEAR_MSG_FILTERS -> {
                for (f in ch.filters.clear()) if (f.type == J2534Filter.FLOW_CONTROL_FILTER) ch.backend.stopFlowControlFilter(f.id)
                S.STATUS_NOERROR
            }
            J2534Ioctl.FIVE_BAUD_INIT, J2534Ioctl.FAST_INIT ->
                fail(S.ERR_NOT_SUPPORTED, "PassThruIoctl: K-line init not supported (SSM needs no init)")
            J2534Ioctl.CLEAR_FUNCT_MSG_LOOKUP_TABLE, J2534Ioctl.ADD_TO_FUNCT_MSG_LOOKUP_TABLE,
            J2534Ioctl.DELETE_FROM_FUNCT_MSG_LOOKUP_TABLE ->
                fail(S.ERR_NOT_SUPPORTED, "PassThruIoctl: functional lookup table (J1850PWM) not supported")
            else -> fail(S.ERR_INVALID_IOCTL_ID, "PassThruIoctl: 0x%X".format(ioctlId))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun configList(input: Any?): Array<SConfig>? = when (input) {
        is Array<*> -> if (input.all { it is SConfig }) input as Array<SConfig> else null
        is List<*> -> if (input.all { it is SConfig }) (input as List<SConfig>).toTypedArray() else null
        else -> null
    }

    private fun getConfig(ch: Channel, input: Any?): Int {
        val list = configList(input) ?: return fail(S.ERR_NULL_PARAMETER, "GET_CONFIG: input Array<SConfig>")
        for (c in list) {
            val v = ch.config.get(c.parameter)
                ?: return fail(S.ERR_NOT_SUPPORTED, "GET_CONFIG: parameter 0x%X not available on ${J2534Protocol.name(ch.protocolId)}".format(c.parameter))
            c.value = v
        }
        return S.STATUS_NOERROR
    }

    /** Applies entries in order and stops at the first refused one (earlier ones stay applied). */
    private fun setConfig(ch: Channel, input: Any?): Int {
        val list = configList(input) ?: return fail(S.ERR_NULL_PARAMETER, "SET_CONFIG: input Array<SConfig>")
        for (c in list) {
            val pname = "0x%X".format(c.parameter)
            if (!ch.config.has(c.parameter)) {
                return fail(S.ERR_NOT_SUPPORTED, "SET_CONFIG: parameter $pname not available on ${J2534Protocol.name(ch.protocolId)}")
            }
            val v = ch.config.validate(c.parameter, c.value)
            if (v != S.STATUS_NOERROR) return fail(v, "SET_CONFIG: parameter $pname value ${c.value}")
            val st = ch.backend.applyConfig(c.parameter, c.value)
            if (st != S.STATUS_NOERROR) {
                return fail(st, "SET_CONFIG: parameter $pname value ${c.value} not applied by backend")
            }
            ch.config[c.parameter] = c.value
        }
        return S.STATUS_NOERROR
    }

    /** Current table value (tests/diagnostics); null for an unknown channel or parameter. */
    @Synchronized
    fun configValue(channelId: Int, parameter: Int): Int? = channels[channelId]?.config?.get(parameter)

    /** True while a device is open. */
    @get:Synchronized
    val isOpen: Boolean get() = device != null
}
