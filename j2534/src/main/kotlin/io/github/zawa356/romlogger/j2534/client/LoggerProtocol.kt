package io.github.zawa356.romlogger.j2534.client

import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.SConfig

/** What a protocol says about one received payload with respect to the pending request. */
enum class ResponseMatch {
    /** Positive answer that fits the request (as far as the protocol lets us tell). */
    MATCH,

    /** "Still working" notice (OBD/UDS NRC 0x78): keep waiting. */
    PENDING,

    /** The ECU answered the request negatively. */
    NEGATIVE,

    /** Well-formed, but not an answer to this request. */
    UNEXPECTED,
}

/**
 * Protocol parameter object of [ReadOnlyLoggerClient]: everything that differs between
 * vehicle protocols (connect parameters, receive filter, request framing, response
 * matching), so that the client's call sequence stays identical.
 *
 * Request and response "payloads" are the protocol's service bytes (SSM: command + data;
 * OBD-II: service id + PIDs); addresses, CAN ids and checksums are added/removed here.
 *
 * A protocol object is not a safety policy. Which requests may be sent is decided by the
 * channel's transmit policy inside the J2534 device layer; the client only reports the
 * refusal.
 */
abstract class LoggerProtocol(
    @JvmField val name: String,
    @JvmField val protocolId: Int,
    @JvmField val connectFlags: Int,
    @JvmField val baudRate: Int,
) {
    /** SET_CONFIG entries applied once after connect (empty: keep the channel defaults). */
    open fun config(): Array<SConfig> = emptyArray()

    abstract val filterType: Int
    abstract fun filterMask(): PassThruMsg
    abstract fun filterPattern(): PassThruMsg

    /** Flow-control message of a FLOW_CONTROL_FILTER; null for pass filters. */
    open fun filterFlowControl(): PassThruMsg? = null

    abstract fun encodeRequest(payload: ByteArray): PassThruMsg

    /** Payload of [msg] when it is a frame from the ECU to this tester, else null. */
    abstract fun decodeResponse(msg: PassThruMsg): ByteArray?

    abstract fun match(request: ByteArray, response: ByteArray): ResponseMatch
}

/**
 * Subaru SSM2 over ISO9141 (K-Line, 4800 bps 8N1, no init sequence). Frame layout from the
 * public packet description (same facts as the product `SsmProtocol` KDoc):
 * `0x80, destination, source, length, data…, checksum(sum of all previous bytes)`.
 *
 * Matching limit: an SSM answer carries only a response code and data, not the requested
 * addresses. [match] can therefore check code and length only; it cannot tell a late
 * answer to an earlier request of the same width from the current one. The client
 * compensates by refusing further requests after any exchange that did not end cleanly.
 */
class SsmIso9141Protocol @JvmOverloads constructor(baudRate: Int = 4800) :
    LoggerProtocol("SSM2/ISO9141", J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, baudRate) {

    override val filterType = J2534Filter.PASS_FILTER

    /**
     * K-Line timing as RomRaider and the product (rc.2) set it: P1_MAX = 1, P3_MIN = 1,
     * P4_MIN = 0 (0.5 ms units). P4_MIN = 0 is required: with the adapter default (5 ms
     * between bytes) the ECU answered the short init but no 0xA8 read on the car
     * (X270 USBPcap 2026-12-22). A backend that cannot apply these fails the set-up.
     */
    override fun config(): Array<SConfig> = arrayOf(
        SConfig(J2534Config.P1_MAX, 1), SConfig(J2534Config.P3_MIN, 1), SConfig(J2534Config.P4_MIN, 0),
    )

    // One byte, mask 0: pass everything (the K-Line carries only this conversation).
    override fun filterMask() = PassThruMsg(protocolId, data = byteArrayOf(0))
    override fun filterPattern() = PassThruMsg(protocolId, data = byteArrayOf(0))

    override fun encodeRequest(payload: ByteArray): PassThruMsg {
        require(payload.size in 1..0xFF) { "SSM data length ${payload.size}" }
        val out = ByteArray(payload.size + 5)
        out[0] = HEADER.toByte()
        out[1] = ECU.toByte()
        out[2] = TESTER.toByte()
        out[3] = payload.size.toByte()
        payload.copyInto(out, 4)
        out[out.size - 1] = checksum(out, out.size - 1)
        return PassThruMsg(protocolId, data = out)
    }

    override fun decodeResponse(msg: PassThruMsg): ByteArray? {
        val d = msg.data
        if (d.size < 6 || (d[0].toInt() and 0xFF) != HEADER) return null
        if ((d[1].toInt() and 0xFF) != TESTER || (d[2].toInt() and 0xFF) != ECU) return null
        if ((d[3].toInt() and 0xFF) != d.size - 5 || d[d.size - 1] != checksum(d, d.size - 1)) return null
        return d.copyOfRange(4, d.size - 1)
    }

    override fun match(request: ByteArray, response: ByteArray): ResponseMatch {
        val ok = when (request[0].toInt() and 0xFF) {
            CMD_READ_ADDRESSES -> (response[0].toInt() and 0xFF) == 0xE8 && response.size == 1 + (request.size - 2) / 3
            CMD_INIT -> (response[0].toInt() and 0xFF) == 0xFF && response.size >= 1 + 3 + 5
            else -> false
        }
        return if (ok) ResponseMatch.MATCH else ResponseMatch.UNEXPECTED
    }

    companion object {
        const val HEADER = 0x80
        const val ECU = 0x10
        const val TESTER = 0xF0
        const val CMD_INIT = 0xBF
        const val CMD_READ_ADDRESSES = 0xA8

        /** `A8 00 aa aa aa`: read one byte at a 24-bit address, answered once. */
        @JvmStatic
        fun readAddressRequest(address: Int): ByteArray {
            require(address in 0..0xFFFFFF)
            return byteArrayOf(CMD_READ_ADDRESSES.toByte(), 0, (address ushr 16).toByte(), (address ushr 8).toByte(), address.toByte())
        }

        private fun checksum(bytes: ByteArray, toExclusive: Int): Byte {
            var sum = 0
            for (i in 0 until toExclusive) sum += bytes[i].toInt() and 0xFF
            return sum.toByte()
        }
    }
}

/**
 * Generic OBD-II (SAE J1979 / ISO 15031-5 services) over ISO15765, 11-bit normal
 * addressing, one physically addressed ECU: requests go to [requestId], answers are taken
 * from [responseId] only. Functional addressing (0x7DF, several ECUs answering), 29-bit
 * ids and extended addressing are not covered by this object.
 *
 * Matching: positive response id = request service + 0x40 and, when the request names
 * PIDs, the first answered PID is one of them; `7F <service> 78` is PENDING, any other
 * `7F <service> <nrc>` is NEGATIVE.
 */
class ObdIso15765Protocol @JvmOverloads constructor(
    @JvmField val requestId: Int = 0x7E0,
    @JvmField val responseId: Int = 0x7E8,
    baudRate: Int = 500_000,
) : LoggerProtocol("OBD-II/ISO15765", J2534Protocol.ISO15765, 0, baudRate) {

    init {
        require(requestId in 0..0x7FF && responseId in 0..0x7FF) { "11-bit ids only" }
    }

    override val filterType = J2534Filter.FLOW_CONTROL_FILTER
    override fun filterMask() = PassThruMsg(protocolId, data = byteArrayOf(-1, -1, -1, -1))
    override fun filterPattern() = PassThruMsg(protocolId, data = idBytes(responseId))
    override fun filterFlowControl(): PassThruMsg? =
        PassThruMsg(protocolId, txFlags = J2534TxFlags.ISO15765_FRAME_PAD, data = idBytes(requestId))

    override fun encodeRequest(payload: ByteArray): PassThruMsg {
        require(payload.isNotEmpty()) { "empty request" }
        return PassThruMsg(protocolId, txFlags = J2534TxFlags.ISO15765_FRAME_PAD, data = idBytes(requestId) + payload)
    }

    override fun decodeResponse(msg: PassThruMsg): ByteArray? {
        val d = msg.data
        if (d.size <= 4) return null
        val id = ((d[0].toInt() and 0xFF) shl 24) or ((d[1].toInt() and 0xFF) shl 16) or
            ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF)
        return if (id == responseId) d.copyOfRange(4, d.size) else null
    }

    override fun match(request: ByteArray, response: ByteArray): ResponseMatch {
        val sid = request[0].toInt() and 0xFF
        val first = response[0].toInt() and 0xFF
        if (first == 0x7F) {
            if (response.size < 3 || (response[1].toInt() and 0xFF) != sid) return ResponseMatch.UNEXPECTED
            return if ((response[2].toInt() and 0xFF) == 0x78) ResponseMatch.PENDING else ResponseMatch.NEGATIVE
        }
        if (first != sid + 0x40) return ResponseMatch.UNEXPECTED
        if (request.size == 1) return ResponseMatch.MATCH
        if (response.size < 2) return ResponseMatch.UNEXPECTED
        for (i in 1 until request.size) if (request[i] == response[1]) return ResponseMatch.MATCH
        return ResponseMatch.UNEXPECTED
    }

    private fun idBytes(id: Int) = byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
}
