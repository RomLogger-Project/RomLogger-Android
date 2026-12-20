package io.github.zawa356.romlogger.j2534.ssm

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmDirection
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrameDecoder
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequest
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmResponses
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.SConfig

/** Reasons beyond the product [SsmMissingReasons] that only this client emits. */
object SsmJ2534MissingReasons {
    /** The ECU stayed silent for this parameter alone while other requests in the cycle were answered. */
    const val UNSUPPORTED_ADDRESS = "ecu_unsupported_address"
    /** Not requested because the link was lost earlier in the cycle. */
    const val NOT_READ = "not_read_link_down"
}

/** One parameter of a cycle: [value] or [missingReason], never both; a missing value is never 0. */
data class SsmJ2534Value(val parameterId: String, val value: Double?, val missingReason: String?) {
    init { require((value == null) != (missingReason == null)) }
}

data class SsmJ2534Poll(val capturedAtMs: Long, val values: List<SsmJ2534Value>, val errors: List<String>) {
    fun of(parameterId: String): SsmJ2534Value? = values.firstOrNull { it.parameterId == parameterId }
}

sealed interface SsmJ2534Init {
    class Ok(val response: SsmInitResponse) : SsmJ2534Init
    class Failed(val communication: Boolean, val detail: String) : SsmJ2534Init
}

/**
 * Read-only SSM2 client that talks only through [PassThruApi], following the shape of a
 * J2534 SSM client such as RomRaider's: connect ISO9141 with ISO9141_NO_CHECKSUM at 4800,
 * SET_CONFIG P1_MAX / P3_MIN / P4_MIN / LOOPBACK, one pass-all filter, then per request
 * CLEAR_RX_BUFFER → WriteMsgs → ReadMsgs until the ECU frame (loopback echoes skipped).
 *
 * Requests are built only with the product [SsmRequests] (0xBF / 0xA8), responses parsed
 * with the product [SsmResponses]. Missing values carry a reason:
 * communication failure ([SsmMissingReasons.NO_RESPONSE]), malformed/unexpected answer
 * ([SsmMissingReasons.BAD_RESPONSE]), conversion failure ([SsmMissingReasons.DECODE_FAILED]),
 * unsupported address ([SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS], heuristic: silence for
 * the parameter alone while the ECU answered other requests in the same cycle) and not read
 * ([SsmJ2534MissingReasons.NOT_READ]).
 *
 * Timing parameters a backend refuses with ERR_NOT_SUPPORTED are noted in [notes] and do not
 * stop the session (the OpenPort backend cannot apply them; see OpenPortKLineBackend).
 * Single owner thread.
 */
class SsmOverJ2534 @JvmOverloads constructor(
    private val api: PassThruApi,
    private val clock: Clock,
    private val options: Options = Options(),
) : AutoCloseable {

    data class Options(
        val loopback: Boolean = true,
        val p1MaxHalfMs: Int = 2,
        val p3MinHalfMs: Int = 0,
        val p4MinHalfMs: Int = 0,
        val responseMs: Int = 500,
        val perByteMs: Int = 3,
        val maxParameters: Int = 20,
        val maxAddressesPerRequest: Int = SsmProtocol.MAX_ADDRESSES_PER_REQUEST,
        /** Re-read silent parameters one by one to tell unsupported addresses from link loss. */
        val probeSilentParameters: Boolean = true,
    )

    private var deviceId = -1
    private var channelId = -1
    private val notes0 = mutableListOf<String>()

    /** Non-fatal observations (refused optional settings etc.). */
    val notes: List<String> get() = notes0.toList()

    /** Last J2534 status/text that ended an operation, for diagnostics. */
    var lastStatus: Int = S.STATUS_NOERROR
        private set
    var lastErrorText: String = ""
        private set

    var echoesSkipped = 0L
        private set

    val isOpen: Boolean get() = channelId >= 0

    private fun j2534Fail(op: String, st: Int): Int {
        lastStatus = st
        lastErrorText = "$op: ${S.name(st)} (${api.passThruGetLastError()})"
        return st
    }

    /** PassThruOpen + Connect + SET_CONFIG + pass-all filter. Returns STATUS_NOERROR or the failing status (everything released). */
    fun open(deviceName: String? = null): Int {
        check(!isOpen) { "already open" }
        val dev = IntArray(1)
        var st = api.passThruOpen(deviceName, dev)
        if (st != S.STATUS_NOERROR) return j2534Fail("PassThruOpen", st)
        deviceId = dev[0]
        val ch = IntArray(1)
        st = api.passThruConnect(deviceId, J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, BAUD, ch)
        if (st != S.STATUS_NOERROR) { j2534Fail("PassThruConnect", st); close(); return st }
        channelId = ch[0]
        for ((p, v) in listOf(
            J2534Config.P1_MAX to options.p1MaxHalfMs,
            J2534Config.P3_MIN to options.p3MinHalfMs,
            J2534Config.P4_MIN to options.p4MinHalfMs,
        )) {
            st = api.passThruIoctl(channelId, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(p, v)), null)
            if (st == S.ERR_NOT_SUPPORTED) notes0 += "SET_CONFIG 0x%X not supported by backend; adapter default timing used".format(p)
            else if (st != S.STATUS_NOERROR) { j2534Fail("SET_CONFIG 0x%X".format(p), st); close(); return st }
        }
        st = api.passThruIoctl(channelId, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(J2534Config.LOOPBACK, if (options.loopback) 1 else 0)), null)
        if (st != S.STATUS_NOERROR) { j2534Fail("SET_CONFIG LOOPBACK", st); close(); return st }
        val mask = PassThruMsg(J2534Protocol.ISO9141, data = byteArrayOf(0))
        val pattern = PassThruMsg(J2534Protocol.ISO9141, data = byteArrayOf(0))
        st = api.passThruStartMsgFilter(channelId, J2534Filter.PASS_FILTER, mask, pattern, null, IntArray(1))
        if (st != S.STATUS_NOERROR) { j2534Fail("PassThruStartMsgFilter", st); close(); return st }
        return S.STATUS_NOERROR
    }

    // ---- one exchange -------------------------------------------------------------------

    private sealed interface Ex {
        class Frame(val frame: SsmFrame) : Ex
        /** No answer: [linkLost] when the J2534 layer reported the device/link gone. */
        class Silent(val linkLost: Boolean, val detail: String) : Ex
    }

    private fun exchange(request: SsmRequest, expectedDataLength: Int?): Ex {
        if (!isOpen) return Ex.Silent(true, "not open")
        // Drop late answers of an earlier request before sending.
        val cst = api.passThruIoctl(channelId, J2534Ioctl.CLEAR_RX_BUFFER, null, null)
        if (cst != S.STATUS_NOERROR) {
            // Not fatal: a stale frame is still rejected by the decoder/expected length. Noted once per status.
            val note = "CLEAR_RX_BUFFER returned ${S.name(cst)}; stale frames from earlier requests may remain"
            if (note !in notes0) notes0 += note
        }
        val out = request.toBytes()
        val n = intArrayOf(1)
        val wst = api.passThruWriteMsgs(channelId, arrayOf(PassThruMsg(J2534Protocol.ISO9141, data = out)), n, 300)
        if (wst != S.STATUS_NOERROR || n[0] != 1) {
            j2534Fail("PassThruWriteMsgs", wst)
            return Ex.Silent(wst == S.ERR_DEVICE_NOT_CONNECTED, "write ${S.name(wst)}")
        }
        val expected = (expectedDataLength ?: 64) + SsmProtocol.FRAME_OVERHEAD
        val deadline = clock.nowMs() + options.responseMs + options.perByteMs.toLong() * (out.size * 2 + expected)
        val decoder = SsmFrameDecoder()
        val slot = arrayOfNulls<PassThruMsg>(1)
        var reads = 0
        while (true) {
            val remaining = deadline - clock.nowMs()
            if (remaining <= 0 || reads++ > MAX_READS_PER_EXCHANGE) break
            val cnt = intArrayOf(1)
            val st = api.passThruReadMsgs(channelId, slot, cnt, remaining.toInt())
            if (cnt[0] == 1) {
                val m = slot[0]!!
                if (m.rxStatus and J2534RxStatus.TX_MSG_TYPE != 0) {
                    echoesSkipped++
                } else {
                    decoder.feed(m.data)
                    while (true) {
                        val f = decoder.next() ?: break
                        if (f.direction == SsmDirection.TESTER_TO_ECU) { echoesSkipped++; continue }
                        return Ex.Frame(f)
                    }
                }
            }
            when (st) {
                S.STATUS_NOERROR, S.ERR_TIMEOUT, S.ERR_BUFFER_EMPTY -> Unit
                S.ERR_BUFFER_OVERFLOW -> notes0 += "receive buffer overflow reported"
                else -> {
                    j2534Fail("PassThruReadMsgs", st)
                    return Ex.Silent(st == S.ERR_DEVICE_NOT_CONNECTED || st == S.ERR_INVALID_CHANNEL_ID, "read ${S.name(st)}")
                }
            }
        }
        return Ex.Silent(false, "no response within deadline")
    }

    // ---- init / read --------------------------------------------------------------------

    fun init(): SsmJ2534Init = when (val r = exchange(SsmRequests.init(), null)) {
        is Ex.Silent -> SsmJ2534Init.Failed(true, r.detail)
        is Ex.Frame -> when (val p = SsmResponses.parseInit(r.frame)) {
            is SsmOutcome.Ok -> SsmJ2534Init.Ok(p.value)
            is SsmOutcome.Failed -> SsmJ2534Init.Failed(false, "${p.error.kind}: ${p.error.detail}")
        }
    }

    private sealed interface ChunkResult {
        class Bytes(val bytes: ByteArray) : ChunkResult
        class Bad(val detail: String) : ChunkResult
        class Silent(val linkLost: Boolean, val detail: String) : ChunkResult
    }

    private fun readChunk(addresses: List<Int>): ChunkResult =
        when (val ex = exchange(SsmRequests.readAddresses(addresses), 1 + addresses.size)) {
            is Ex.Silent -> ChunkResult.Silent(ex.linkLost, ex.detail)
            is Ex.Frame -> when (val p = SsmResponses.parseRead(ex.frame, addresses.size)) {
                is SsmOutcome.Ok -> ChunkResult.Bytes(p.value)
                is SsmOutcome.Failed -> ChunkResult.Bad("${p.error.kind}: ${p.error.detail}")
            }
        }

    /** One polling cycle over [parameters] (≤ [Options.maxParameters], no duplicates). */
    fun read(parameters: List<SsmParameterAddress>): SsmJ2534Poll {
        require(parameters.isNotEmpty() && parameters.size <= options.maxParameters) { "1..${options.maxParameters} parameters" }
        require(parameters.map { it.parameterId }.toSet().size == parameters.size) { "duplicate parameterId" }
        val capturedAt = clock.nowMs()
        val result = LinkedHashMap<String, SsmJ2534Value>()
        val errors = mutableListOf<String>()
        val silent = mutableListOf<SsmParameterAddress>()
        var answered = false
        var linkLost = false

        fun decode(chunk: List<SsmParameterAddress>, bytes: ByteArray) {
            var pos = 0
            for (p in chunk) {
                val raw = bytes.copyOfRange(pos, pos + p.byteLength)
                pos += p.byteLength
                val v = try { p.decode(raw) } catch (e: RuntimeException) { null }
                result[p.parameterId] = if (v != null && v.isFinite()) SsmJ2534Value(p.parameterId, v, null)
                else SsmJ2534Value(p.parameterId, null, SsmMissingReasons.DECODE_FAILED)
            }
        }

        for (chunk in chunks(parameters)) {
            if (linkLost) {
                chunk.forEach { result[it.parameterId] = SsmJ2534Value(it.parameterId, null, SsmJ2534MissingReasons.NOT_READ) }
                continue
            }
            when (val r = readChunk(chunk.flatMap { it.addresses })) {
                is ChunkResult.Bytes -> { answered = true; decode(chunk, r.bytes) }
                is ChunkResult.Bad -> {
                    answered = true
                    errors += r.detail
                    chunk.forEach { result[it.parameterId] = SsmJ2534Value(it.parameterId, null, SsmMissingReasons.BAD_RESPONSE) }
                }
                is ChunkResult.Silent -> {
                    errors += r.detail
                    if (r.linkLost) {
                        linkLost = true
                        chunk.forEach { result[it.parameterId] = SsmJ2534Value(it.parameterId, null, SsmMissingReasons.NO_RESPONSE) }
                    } else {
                        silent += chunk
                    }
                }
            }
        }

        // Silent chunks: probe parameters one by one while the link is there. When nothing has
        // answered yet, a first silent probe means the ECU is quiet as a whole: stop probing.
        val stillSilent = mutableListOf<SsmParameterAddress>()
        var probeSilentCount = 0
        for (p in silent) {
            val skip = linkLost || !options.probeSilentParameters || (!answered && probeSilentCount > 0) ||
                (silent.size == 1 && !answered && parameters.size == 1)
            if (skip) { stillSilent += p; continue }
            when (val r = readChunk(p.addresses)) {
                is ChunkResult.Bytes -> { answered = true; decode(listOf(p), r.bytes) }
                is ChunkResult.Bad -> {
                    answered = true
                    errors += r.detail
                    result[p.parameterId] = SsmJ2534Value(p.parameterId, null, SsmMissingReasons.BAD_RESPONSE)
                }
                is ChunkResult.Silent -> { probeSilentCount++; if (r.linkLost) linkLost = true; stillSilent += p }
            }
        }
        val reason = if (answered && !linkLost && options.probeSilentParameters) SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS
        else SsmMissingReasons.NO_RESPONSE
        stillSilent.forEach { result[it.parameterId] = SsmJ2534Value(it.parameterId, null, reason) }

        return SsmJ2534Poll(capturedAt, parameters.map { result.getValue(it.parameterId) }, errors)
    }

    /** Splits into requests without splitting a parameter (same rule as the product SsmReader). */
    private fun chunks(parameters: List<SsmParameterAddress>): List<List<SsmParameterAddress>> {
        val out = mutableListOf<List<SsmParameterAddress>>()
        var cur = mutableListOf<SsmParameterAddress>()
        var count = 0
        for (p in parameters) {
            require(p.byteLength <= options.maxAddressesPerRequest) { "parameter wider than one request" }
            if (count + p.byteLength > options.maxAddressesPerRequest) { out += cur; cur = mutableListOf(); count = 0 }
            cur += p
            count += p.byteLength
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** Disconnect + close; idempotent, also after failures. */
    override fun close() {
        if (channelId >= 0) { api.passThruDisconnect(channelId); channelId = -1 }
        if (deviceId >= 0) { api.passThruClose(deviceId); deviceId = -1 }
    }

    companion object {
        const val BAUD = 4800
        private const val MAX_READS_PER_EXCHANGE = 1000
    }
}
