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
    /**
     * No frame could be attributed to this request with certainty: an unexpected, mis-sized or
     * extra frame arrived, or request/response sync could not be re-established before the
     * request, so it was not sent (PR #52 review P1-2). Never filled with a value.
     */
    const val SYNC_UNCERTAIN = "sync_uncertain"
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
 * communication failure ([SsmMissingReasons.NO_RESPONSE]), conversion failure
 * ([SsmMissingReasons.DECODE_FAILED]), unsupported address
 * ([SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS], heuristic: silence for the parameter alone
 * while the ECU answered other requests in the same cycle), not read
 * ([SsmJ2534MissingReasons.NOT_READ]) and sync uncertain ([SsmJ2534MissingReasons.SYNC_UNCERTAIN]).
 *
 * Request/response sync fails closed (PR #52 review P1-2). An SSM read answer carries no
 * request id: a late answer to an earlier request with the same width cannot be told apart
 * by content. So the client keeps a `syncUncertain` state, set by any of: CLEAR_RX_BUFFER
 * failing, a request without answer (timeout/write or read failure), an answer that fails
 * validation (wrong command, length mismatch), or an extra frame/bytes after an answer.
 * While it is set no request is sent until [resync] succeeds:
 * 1. CLEAR_RX_BUFFER (result only noted) and ReadMsgs drain until nothing arrived for
 *    [Options.quietMs] (bounded by [Options.maxDrainMs]), like the product SsmExchanger's
 *    post-failure drain;
 * 2. an SSM init (0xBF) as a sync marker: frames before its 0xFF answer are stale and
 *    dropped; because the ECU answers requests in order on the half-duplex K-line, its 0xFF
 *    answer means every earlier answer has already arrived (and was dropped). A read answer
 *    (0xE8) cannot be mistaken for the marker;
 * 3. no further frame for [Options.probationQuietMs] after the marker.
 * The first read after a resync is "on probation": after its answer the client listens for
 * [Options.probationQuietMs] and treats any extra frame as desync (the answer is then not
 * attributed). Otherwise it only checks what has already arrived (no added latency).
 * When resync fails, the request and the rest of the cycle are reported SYNC_UNCERTAIN and
 * nothing more is sent in that cycle; the next cycle tries again (or reconnect).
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
        // Defaults are the values RomRaider and the product transport set (P1_MAX=1, P3_MIN=1,
        // P4_MIN=0); the OpenPort backend accepts exactly these and no others.
        val p1MaxHalfMs: Int = 1,
        val p3MinHalfMs: Int = 1,
        val p4MinHalfMs: Int = 0,
        val responseMs: Int = 500,
        val perByteMs: Int = 3,
        val maxParameters: Int = 20,
        val maxAddressesPerRequest: Int = SsmProtocol.MAX_ADDRESSES_PER_REQUEST,
        /** Re-read silent parameters one by one to tell unsupported addresses from link loss. */
        val probeSilentParameters: Boolean = true,
        /** Resync drain: the line must be quiet this long (ms). */
        val quietMs: Int = 20,
        /** Resync drain gives up (sync stays uncertain) after this long (ms). */
        val maxDrainMs: Int = 500,
        /** After the resync marker and after the first read following it: listen this long for extra frames (ms). */
        val probationQuietMs: Int = 30,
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

    /** True when the next request must be preceded by a successful [resync]. */
    var syncUncertain = false
        private set

    /** First read after a resync: extra frames are looked for during [Options.probationQuietMs]. */
    private var probation = false

    /** Resync attempts / successes, and ECU frames dropped as stale or extra (diagnostics). */
    var resyncAttempts = 0
        private set
    var resyncSuccesses = 0
        private set
    var staleFramesDropped = 0L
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

    // ---- receive helpers --------------------------------------------------------------

    private sealed interface Rx {
        class Msg(val msg: PassThruMsg) : Rx
        data object None : Rx
        /** ReadMsgs failed; [linkLost] when the device/channel is gone. */
        class Failed(val status: Int, val linkLost: Boolean) : Rx
    }

    private val slot = arrayOfNulls<PassThruMsg>(1)

    private fun readOne(timeoutMs: Int): Rx {
        val cnt = intArrayOf(1)
        val st = api.passThruReadMsgs(channelId, slot, cnt, timeoutMs.coerceAtLeast(0))
        if (cnt[0] == 1) return Rx.Msg(slot[0]!!)
        return when (st) {
            S.STATUS_NOERROR, S.ERR_TIMEOUT, S.ERR_BUFFER_EMPTY -> Rx.None
            S.ERR_BUFFER_OVERFLOW -> { notes0 += "receive buffer overflow reported"; Rx.Failed(st, false) }
            else -> {
                j2534Fail("PassThruReadMsgs", st)
                Rx.Failed(st, st == S.ERR_DEVICE_NOT_CONNECTED || st == S.ERR_INVALID_CHANNEL_ID)
            }
        }
    }

    private fun isEcho(m: PassThruMsg) = m.rxStatus and J2534RxStatus.TX_MSG_TYPE != 0

    /** Next ECU→tester frame already in [decoder]; tester→ECU (echo) frames are skipped. */
    private fun nextEcuFrame(decoder: SsmFrameDecoder): SsmFrame? {
        while (true) {
            val f = decoder.next() ?: return null
            if (f.direction == SsmDirection.TESTER_TO_ECU) { echoesSkipped++; continue }
            return f
        }
    }

    /**
     * True when anything beyond the accepted frame is seen: a further ECU frame or partial
     * bytes in [decoder], or a non-echo message within [windowMs] (0 = only what has already
     * arrived). A receive failure here also counts as uncertain.
     */
    private fun extraAfterResponse(decoder: SsmFrameDecoder, windowMs: Int): Boolean {
        if (nextEcuFrame(decoder) != null || decoder.bufferedBytes > 0) return true
        val deadline = clock.nowMs() + windowMs
        var reads = 0
        while (reads++ <= MAX_READS_PER_EXCHANGE) {
            val remaining = (deadline - clock.nowMs()).toInt()
            when (val r = readOne(remaining.coerceAtLeast(0))) {
                is Rx.Msg -> if (isEcho(r.msg)) echoesSkipped++ else {
                    decoder.feed(r.msg.data)
                    if (nextEcuFrame(decoder) != null || decoder.bufferedBytes > 0) return true
                }
                Rx.None -> if (remaining <= 0) return false
                is Rx.Failed -> return true
            }
        }
        return true
    }

    private fun markUncertain(why: String) {
        syncUncertain = true
        probation = false
        val note = "sync uncertain: $why"
        if (note !in notes0 && notes0.size < MAX_NOTES) notes0 += note
    }

    /**
     * Re-establishes request/response sync (see class doc). Returns null on success, or the
     * reason it failed ([Ex.Silent] with linkLost when the link is gone, else [Ex.Desync]).
     * Sends exactly one request (the 0xBF init marker), and only after the line is quiet.
     */
    private fun resync(): Ex? {
        resyncAttempts++
        val cst = api.passThruIoctl(channelId, J2534Ioctl.CLEAR_RX_BUFFER, null, null)
        if (cst != S.STATUS_NOERROR) noteClearFailure(cst)
        // 1. drain until quiet
        val start = clock.nowMs()
        var lastData = start
        var reads = 0
        while (true) {
            when (val r = readOne(options.quietMs)) {
                is Rx.Msg -> if (isEcho(r.msg)) echoesSkipped++ else { staleFramesDropped++; lastData = clock.nowMs() }
                Rx.None -> if (clock.nowMs() - lastData >= options.quietMs) break
                is Rx.Failed -> return if (r.linkLost) Ex.Silent(true, "resync drain: ${S.name(r.status)}")
                else Ex.Desync("resync drain failed: ${S.name(r.status)}", sent = false)
            }
            if (clock.nowMs() - start >= options.maxDrainMs || reads++ > MAX_READS_PER_EXCHANGE) {
                return Ex.Desync("line not quiet for ${options.quietMs}ms within ${options.maxDrainMs}ms", sent = false)
            }
        }
        // 2. init marker
        val out = SsmRequests.init().toBytes()
        val n = intArrayOf(1)
        val wst = api.passThruWriteMsgs(channelId, arrayOf(PassThruMsg(J2534Protocol.ISO9141, data = out)), n, WRITE_TIMEOUT_MS)
        if (wst != S.STATUS_NOERROR || n[0] != 1) {
            j2534Fail("PassThruWriteMsgs (resync marker)", wst)
            return if (wst == S.ERR_DEVICE_NOT_CONNECTED) Ex.Silent(true, "resync marker write ${S.name(wst)}")
            else Ex.Desync("resync marker write ${S.name(wst)}", sent = false)
        }
        val decoder = SsmFrameDecoder()
        val deadline = clock.nowMs() + responseDeadlineMs(out.size, null)
        reads = 0
        var marker = false
        while (!marker) {
            val remaining = (deadline - clock.nowMs()).toInt()
            if (remaining <= 0 || reads++ > MAX_READS_PER_EXCHANGE) break
            when (val r = readOne(remaining)) {
                is Rx.Msg -> if (isEcho(r.msg)) echoesSkipped++ else {
                    decoder.feed(r.msg.data)
                    while (true) {
                        val f = nextEcuFrame(decoder) ?: break
                        if (f.command == SsmProtocol.RESP_INIT) { marker = true; break }
                        staleFramesDropped++ // an earlier answer, arriving before the marker: dropped
                    }
                }
                Rx.None -> Unit
                is Rx.Failed -> return if (r.linkLost) Ex.Silent(true, "resync marker read: ${S.name(r.status)}")
                else Ex.Desync("resync marker read failed: ${S.name(r.status)}", sent = false)
            }
        }
        if (!marker) return Ex.Desync("no answer to the resync marker", sent = false)
        // 3. nothing may follow the marker
        if (extraAfterResponse(decoder, options.probationQuietMs)) {
            staleFramesDropped++
            return Ex.Desync("extra frame after the resync marker", sent = false)
        }
        resyncSuccesses++
        syncUncertain = false
        probation = true
        return null
    }

    private fun noteClearFailure(st: Int) {
        val note = "CLEAR_RX_BUFFER returned ${S.name(st)}; resync (drain + init marker) required before the next request"
        if (note !in notes0) notes0 += note
    }

    private fun responseDeadlineMs(requestSize: Int, expectedDataLength: Int?): Long {
        val expected = (expectedDataLength ?: 64) + SsmProtocol.FRAME_OVERHEAD
        return options.responseMs + options.perByteMs.toLong() * (requestSize * 2 + expected)
    }

    // ---- one exchange -------------------------------------------------------------------

    private sealed interface Ex {
        class Frame(val frame: SsmFrame) : Ex
        /** No answer: [linkLost] when the J2534 layer reported the device/link gone. */
        class Silent(val linkLost: Boolean, val detail: String) : Ex
        /** No frame can be attributed; [sent] is false when the request was not sent (resync failed). */
        class Desync(val detail: String, val sent: Boolean) : Ex
    }

    private fun exchange(request: SsmRequest, expectedDataLength: Int?): Ex {
        if (!isOpen) return Ex.Silent(true, "not open")
        // Drop late answers of an earlier request before sending; failure means we cannot know.
        val cst = api.passThruIoctl(channelId, J2534Ioctl.CLEAR_RX_BUFFER, null, null)
        if (cst != S.STATUS_NOERROR) {
            noteClearFailure(cst)
            markUncertain("CLEAR_RX_BUFFER ${S.name(cst)}")
        }
        if (syncUncertain) resync()?.let { return it }
        val onProbation = probation
        probation = false
        val out = request.toBytes()
        val n = intArrayOf(1)
        val wst = api.passThruWriteMsgs(channelId, arrayOf(PassThruMsg(J2534Protocol.ISO9141, data = out)), n, WRITE_TIMEOUT_MS)
        if (wst != S.STATUS_NOERROR || n[0] != 1) {
            j2534Fail("PassThruWriteMsgs", wst)
            markUncertain("write ${S.name(wst)}")
            return Ex.Silent(wst == S.ERR_DEVICE_NOT_CONNECTED, "write ${S.name(wst)}")
        }
        val deadline = clock.nowMs() + responseDeadlineMs(out.size, expectedDataLength)
        val decoder = SsmFrameDecoder()
        var reads = 0
        while (true) {
            val remaining = (deadline - clock.nowMs()).toInt()
            if (remaining <= 0 || reads++ > MAX_READS_PER_EXCHANGE) break
            when (val r = readOne(remaining)) {
                is Rx.Msg -> if (isEcho(r.msg)) echoesSkipped++ else {
                    decoder.feed(r.msg.data)
                    val f = nextEcuFrame(decoder)
                    if (f != null) {
                        if (extraAfterResponse(decoder, if (onProbation) options.probationQuietMs else 0)) {
                            staleFramesDropped += 2
                            markUncertain("extra frame after a response")
                            return Ex.Desync("extra frame after the response; neither attributed", sent = true)
                        }
                        return Ex.Frame(f)
                    }
                }
                Rx.None -> Unit
                is Rx.Failed -> {
                    markUncertain("read ${S.name(r.status)}")
                    return Ex.Silent(r.linkLost, "read ${S.name(r.status)}")
                }
            }
        }
        markUncertain("no response within deadline")
        return Ex.Silent(false, "no response within deadline")
    }

    // ---- init / read --------------------------------------------------------------------

    fun init(): SsmJ2534Init = when (val r = exchange(SsmRequests.init(), null)) {
        is Ex.Silent -> SsmJ2534Init.Failed(true, r.detail)
        is Ex.Desync -> SsmJ2534Init.Failed(true, "${SsmJ2534MissingReasons.SYNC_UNCERTAIN}: ${r.detail}")
        is Ex.Frame -> when (val p = SsmResponses.parseInit(r.frame)) {
            is SsmOutcome.Ok -> SsmJ2534Init.Ok(p.value)
            is SsmOutcome.Failed -> {
                markUncertain("unexpected init answer")
                SsmJ2534Init.Failed(false, "${p.error.kind}: ${p.error.detail}")
            }
        }
    }

    private sealed interface ChunkResult {
        class Bytes(val bytes: ByteArray) : ChunkResult
        /** No value may be attributed; [sent] is false when the request was never sent. */
        class Unsynced(val detail: String, val sent: Boolean) : ChunkResult
        class Silent(val linkLost: Boolean, val detail: String) : ChunkResult
    }

    private fun readChunk(addresses: List<Int>): ChunkResult =
        when (val ex = exchange(SsmRequests.readAddresses(addresses), 1 + addresses.size)) {
            is Ex.Silent -> ChunkResult.Silent(ex.linkLost, ex.detail)
            is Ex.Desync -> ChunkResult.Unsynced(ex.detail, ex.sent)
            is Ex.Frame -> when (val p = SsmResponses.parseRead(ex.frame, addresses.size)) {
                is SsmOutcome.Ok -> ChunkResult.Bytes(p.value)
                is SsmOutcome.Failed -> {
                    // Opcode/direction/length are all parseRead can check: a frame failing them may
                    // be an answer to another request, so it is evidence of lost sync.
                    markUncertain("read answer failed validation")
                    ChunkResult.Unsynced("${p.error.kind}: ${p.error.detail}", sent = true)
                }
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

        // Set when resync failed: nothing more is sent in this cycle (fail closed).
        var unsynced = false

        fun unsyncedValue(p: SsmParameterAddress) = SsmJ2534Value(p.parameterId, null, SsmJ2534MissingReasons.SYNC_UNCERTAIN)

        for (chunk in chunks(parameters)) {
            if (linkLost) {
                chunk.forEach { result[it.parameterId] = SsmJ2534Value(it.parameterId, null, SsmJ2534MissingReasons.NOT_READ) }
                continue
            }
            if (unsynced) { chunk.forEach { result[it.parameterId] = unsyncedValue(it) }; continue }
            when (val r = readChunk(chunk.flatMap { it.addresses })) {
                is ChunkResult.Bytes -> { answered = true; decode(chunk, r.bytes) }
                is ChunkResult.Unsynced -> {
                    errors += "${SsmJ2534MissingReasons.SYNC_UNCERTAIN}: ${r.detail}"
                    if (!r.sent) unsynced = true
                    chunk.forEach { result[it.parameterId] = unsyncedValue(it) }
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
        // Each probe follows a silence, so it is preceded by a resync (see class doc).
        val stillSilent = mutableListOf<SsmParameterAddress>()
        var probeSilentCount = 0
        var probesSkipped = false
        for (p in silent) {
            val skip = linkLost || unsynced || !options.probeSilentParameters || (!answered && probeSilentCount > 0) ||
                (silent.size == 1 && !answered && parameters.size == 1)
            if (skip) { stillSilent += p; if (unsynced) probesSkipped = true; continue }
            when (val r = readChunk(p.addresses)) {
                is ChunkResult.Bytes -> { answered = true; decode(listOf(p), r.bytes) }
                is ChunkResult.Unsynced -> {
                    errors += "${SsmJ2534MissingReasons.SYNC_UNCERTAIN}: ${r.detail}"
                    if (r.sent) {
                        result[p.parameterId] = unsyncedValue(p)
                    } else {
                        // The probe was never sent; the parameter's own request stayed silent.
                        unsynced = true
                        probesSkipped = true
                        stillSilent += p
                    }
                }
                is ChunkResult.Silent -> { probeSilentCount++; if (r.linkLost) linkLost = true; stillSilent += p }
            }
        }
        val reason = if (answered && !linkLost && !probesSkipped && options.probeSilentParameters) SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS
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
        private const val WRITE_TIMEOUT_MS = 300
        private const val MAX_NOTES = 32
    }
}
