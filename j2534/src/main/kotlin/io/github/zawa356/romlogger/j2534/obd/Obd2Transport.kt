package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData

/** Transport failure with the J2534 status that caused it. */
class Obd2TransportException(val status: Int, message: String) : Exception(message)

/**
 * The boundary between [Obd2Client] and whatever carries ISO-TP messages. Requests and
 * responses are ISO-TP payloads (service id first); addressing is the transport's business.
 */
interface Obd2Transport {
    /** Sends one request. [functional] selects the broadcast id (0x7DF) instead of the physical one. */
    @Throws(Obd2TransportException::class)
    fun send(request: ByteArray, functional: Boolean)

    /** Next complete response payload from the ECU, or null after [timeoutMs]. */
    @Throws(Obd2TransportException::class)
    fun receive(timeoutMs: Int): ByteArray?
}

/** CAN identifiers of one OBD-II request/response pair (11-bit legislated defaults: ECU #1). */
data class Obd2CanIds(
    val physicalRequest: Int = 0x7E0,
    val response: Int = 0x7E8,
    val functionalRequest: Int = 0x7DF,
    val extended: Boolean = false,
)

private fun requestMsg(ids: Obd2CanIds, request: ByteArray, functional: Boolean, pad: Boolean): PassThruMsg {
    val id = if (functional) ids.functionalRequest else ids.physicalRequest
    var flags = if (pad) J2534TxFlags.ISO15765_FRAME_PAD else 0
    if (ids.extended) flags = flags or J2534TxFlags.CAN_29BIT_ID
    return PassThruMsg(J2534Protocol.ISO15765, 0, flags, 0, J2534CanData.build(id, request))
}

/** True for indications/echoes that carry no ECU response. */
private fun isIndication(m: PassThruMsg) =
    m.rxStatus and (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.START_OF_MESSAGE or J2534RxStatus.TX_INDICATION) != 0

/**
 * Transport straight on an ISO15765 [BackendChannel] (no device layer). Used by the
 * synthetic tests; checks [policy] itself because no device layer does it here.
 * The caller must already have installed the flow-control filter (see [installFilter]).
 */
class BackendChannelObd2Transport @JvmOverloads constructor(
    private val channel: BackendChannel,
    private val ids: Obd2CanIds = Obd2CanIds(),
    private val policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
    private val pad: Boolean = true,
    private val writeTimeoutMs: Int = 1_000,
) : Obd2Transport {

    override fun send(request: ByteArray, functional: Boolean) {
        val msg = requestMsg(ids, request, functional, pad)
        policy.check(msg)?.let { throw Obd2TransportException(J2534Status.ERR_INVALID_MSG, it) }
        try {
            channel.transmit(msg, writeTimeoutMs)
        } catch (e: J2534Exception) {
            throw Obd2TransportException(e.status, e.message ?: "transmit failed")
        }
    }

    override fun receive(timeoutMs: Int): ByteArray? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (left <= 0) return null
            val m = try {
                channel.receive(left)
            } catch (e: J2534Exception) {
                throw Obd2TransportException(e.status, e.message ?: "receive failed")
            } ?: return null
            if (isIndication(m) || m.data.size <= J2534CanData.ID_BYTES) continue
            if (J2534CanData.readId(m.data) != ids.response) continue
            return J2534CanData.payload(m.data)
        }
    }

    companion object {
        /** Installs the standard OBD flow-control filter (mask all, pattern = response, FC = physical request). */
        @JvmStatic
        @JvmOverloads
        fun installFilter(channel: BackendChannel, filterId: Int = 1, ids: Obd2CanIds = Obd2CanIds(), pad: Boolean = true): Int {
            val f = if (ids.extended) J2534TxFlags.CAN_29BIT_ID else 0
            val fcFlags = f or (if (pad) J2534TxFlags.ISO15765_FRAME_PAD else 0)
            val mask = PassThruMsg(J2534Protocol.ISO15765, 0, f, 0, J2534CanData.build(if (ids.extended) 0x1FFFFFFF else 0x7FF))
            val pattern = PassThruMsg(J2534Protocol.ISO15765, 0, f, 0, J2534CanData.build(ids.response))
            val fc = PassThruMsg(J2534Protocol.ISO15765, 0, fcFlags, 0, J2534CanData.build(ids.physicalRequest))
            return channel.startFlowControlFilter(filterId, mask, pattern, fc)
        }
    }
}

/**
 * Transport over the JVM [PassThruApi] (any implementation, e.g. the J-B device layer).
 * Wiring is one call: `PassThruObd2Transport.open(api, deviceId)`.
 * The device layer enforces its own TransmitPolicy; [policy] is checked here as well.
 */
class PassThruObd2Transport @JvmOverloads constructor(
    private val api: PassThruApi,
    val channelId: Int,
    private val ids: Obd2CanIds = Obd2CanIds(),
    private val policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
    private val pad: Boolean = true,
    private val writeTimeoutMs: Int = 1_000,
) : Obd2Transport {

    override fun send(request: ByteArray, functional: Boolean) {
        val msg = requestMsg(ids, request, functional, pad)
        policy.check(msg)?.let { throw Obd2TransportException(J2534Status.ERR_INVALID_MSG, it) }
        val n = intArrayOf(1)
        val st = api.passThruWriteMsgs(channelId, arrayOf(msg), n, writeTimeoutMs)
        if (st != J2534Status.STATUS_NOERROR) throw Obd2TransportException(st, "PassThruWriteMsgs: ${J2534Status.name(st)} ${api.passThruGetLastError()}")
        if (n[0] != 1) throw Obd2TransportException(J2534Status.ERR_FAILED, "PassThruWriteMsgs sent ${n[0]} of 1")
    }

    override fun receive(timeoutMs: Int): ByteArray? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val buf = arrayOfNulls<PassThruMsg>(1)
        while (true) {
            val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (left <= 0) return null
            val n = intArrayOf(1)
            buf[0] = PassThruMsg()
            val st = api.passThruReadMsgs(channelId, buf, n, left)
            when (st) {
                J2534Status.STATUS_NOERROR -> Unit
                J2534Status.ERR_TIMEOUT, J2534Status.ERR_BUFFER_EMPTY -> if (n[0] == 0) return null
                else -> throw Obd2TransportException(st, "PassThruReadMsgs: ${J2534Status.name(st)} ${api.passThruGetLastError()}")
            }
            if (n[0] == 0) continue
            val m = buf[0] ?: continue
            if (isIndication(m) || m.data.size <= J2534CanData.ID_BYTES) continue
            if (J2534CanData.readId(m.data) != ids.response) continue
            return J2534CanData.payload(m.data)
        }
    }

    /** Disconnects the channel this transport opened. */
    fun close(): Int = api.passThruDisconnect(channelId)

    companion object {
        /**
         * Connects ISO15765 at [baudRate], installs the flow-control filter for [ids] and
         * returns a ready transport. Throws [Obd2TransportException] on any failing call
         * (and disconnects what it opened).
         */
        @JvmStatic
        @JvmOverloads
        fun open(
            api: PassThruApi,
            deviceId: Int,
            ids: Obd2CanIds = Obd2CanIds(),
            baudRate: Int = 500_000,
            policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
        ): PassThruObd2Transport {
            val ch = IntArray(1)
            val flags = if (ids.extended) io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags.CAN_29BIT_ID else 0
            var st = api.passThruConnect(deviceId, J2534Protocol.ISO15765, flags, baudRate, ch)
            if (st != J2534Status.STATUS_NOERROR) throw Obd2TransportException(st, "PassThruConnect: ${J2534Status.name(st)} ${api.passThruGetLastError()}")
            st = installFilter(api, ch[0], ids)
            if (st != J2534Status.STATUS_NOERROR) {
                val err = api.passThruGetLastError()
                api.passThruDisconnect(ch[0])
                throw Obd2TransportException(st, "PassThruStartMsgFilter: ${J2534Status.name(st)} $err")
            }
            return PassThruObd2Transport(api, ch[0], ids, policy)
        }

        /** The standard OBD flow-control filter (mask all, pattern = response, FC = physical request); returns the J2534 status. */
        @JvmStatic
        fun installFilter(api: PassThruApi, channelId: Int, ids: Obd2CanIds = Obd2CanIds()): Int {
            val f = if (ids.extended) J2534TxFlags.CAN_29BIT_ID else 0
            fun msg(flags: Int, id: Int) = PassThruMsg(J2534Protocol.ISO15765, 0, flags, 0, J2534CanData.build(id))
            return api.passThruStartMsgFilter(channelId, J2534Filter.FLOW_CONTROL_FILTER, msg(f, if (ids.extended) 0x1FFFFFFF else 0x7FF), msg(f, ids.response),
                msg(f or J2534TxFlags.ISO15765_FRAME_PAD, ids.physicalRequest), IntArray(1))
        }
    }
}
