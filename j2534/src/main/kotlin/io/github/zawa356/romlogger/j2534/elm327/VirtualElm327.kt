package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.obd.Obd2KLineFraming
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.obd.ObdOnUds
import io.github.zawa356.romlogger.j2534.obd.VirtualObdFaults
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.Collections

/** How a [VirtualElm327] deviates from the documented behaviour. Everything here is synthetic. */
class Elm327Quirks @JvmOverloads constructor(
    val identity: String = "ELM327 v2.2",
    /** Lines answered with `?` (prefix match, upper case, no spaces). */
    val unknownCommands: List<String> = emptyList(),
    /** `AT E0` is answered with OK but ignored. */
    val echoStuckOn: Boolean = false,
    /** Never echoes, whatever `AT E` says. */
    val noEcho: Boolean = false,
    /** `AT H1` is answered with OK but ignored. */
    val headersStuckOff: Boolean = false,
    /** `AT S0` is answered with OK but ignored. */
    val spacesStuckOn: Boolean = false,
    /** `AT L0` is answered with OK but ignored. */
    val linefeedsStuckOn: Boolean = false,
    /** Linefeeds are on after a restart (a pin decides that on the documented chip). */
    val linefeedsByDefault: Boolean = false,
    /** Echo as an earlier user left it; a restart turns it on. */
    val echoAtFirst: Boolean = true,
    /** Only this many bytes of a request reach the bus (a reported defect of some clones). */
    val maxRequestBytes: Int = 8,
    /** Keeps working on a request when characters arrive, instead of `STOPPED`. */
    val ignoresInterrupt: Boolean = false,
    /** Largest piece one read returns (1; 20 for a small BLE MTU). */
    val chunk: Int = Int.MAX_VALUE,
    /** Time before any answer. */
    val latencyMs: Int = 0,
    /** Printed at the start of the first bus request, as during an automatic search. */
    val searching: Boolean = true,
) {
    companion object {
        /** As documented. */
        @JvmStatic fun genuineLike() = Elm327Quirks()

        /** A version ELM Electronics never made, with refusals of the kind users report for such clones. */
        @JvmStatic fun cloneV15Like() = Elm327Quirks(
            identity = "ELM327 v1.5", spacesStuckOn = true, maxRequestBytes = 2,
            unknownCommands = listOf("ATS0", "ATAT", "ATST", "ATCRA", "ATAL", "ATSW", "ATPP", "ATR", "ATCF"),
        )
    }
}

/**
 * A pretend ECU behind the adapter. [address] is the CAN response id or the K-Line address.
 * Without a [profile] it takes no part in OBD-II. [records] are its answers to 0x21 / 0x22 by
 * (service, identifier), as in `VirtualManufacturerEcu`, and only on [requestId].
 */
class VirtualElmEcu @JvmOverloads constructor(
    val address: Int,
    val profile: Obd2VehicleProfile? = Obd2VehicleProfile.synthetic(),
    /** Null = the standard id belonging to [address]. */
    val requestId: Int? = null,
    @Volatile var records: Map<Pair<Int, Int>, ByteArray> = emptyMap(),
    /** Unit address of extended addressing (BMW). */
    val target: Int? = null,
    /** Mode 01 values as 0x22 F4xx only (J1979-2). */
    val obdOnUds: Boolean = false,
    /** Trouble codes; null = service 04 is confirmed and the others are not answered. */
    val faults: VirtualObdFaults? = null,
    /** Answers to anything else, e.g. SSM; asked first when the request is addressed to this unit alone. */
    val other: (ByteArray) -> ByteArray? = { null },
) {
    /** Do not answer anything. */
    @Volatile var silent = false

    /** Answer (service, identifier) with `7F service nrc`. */
    @Volatile var negatives: Map<Pair<Int, Int>, Int> = emptyMap()

    /** Requests that reached this unit. */
    val requests: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
}

/**
 * A pretend ELM327 with its bus and ECUs, as a [ByteStreamLink]. SYNTHETIC: written from the
 * public description of the command language, not from any adapter; it approximates the text
 * protocol only and proves nothing about real devices. It has no I/O.
 *
 * Like the documented chip it accepts an odd number of hex digits, taking the last one as a
 * response count. That is what makes a lost input character dangerous and testable.
 */
class VirtualElm327 @JvmOverloads constructor(
    private val busProtocol: Elm327Protocol = Elm327Protocol.CAN_11BIT_500K,
    private val quirks: Elm327Quirks = Elm327Quirks(),
    internal val ecus: List<VirtualElmEcu> = listOf(VirtualElmEcu(defaultAddress(busProtocol))),
) : ByteStreamLink {

    private class Out(val atNanos: Long, val bytes: ByteArray, val busy: Boolean) {
        var pos = 0
    }

    override val kind = "virtual-elm327"

    /** Requests that reached the pretend bus. */
    val busRequests: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    /** J1939 broadcasts on the bus: parameter group to data. */
    @Volatile var broadcasts: Map<Int, ByteArray> = emptyMap()

    /** Address of the unit that sends the next broadcast, and what it changes in the data. */
    @Volatile var nextSender: (Int, ByteArray) -> Pair<Int, ByteArray> = { _, d -> 0 to d }

    /** Ids on which the adapter sent flow control frames. */
    val flowControlIds: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    /** Lines executed (after CR), upper case without spaces. */
    val executedLines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Bytes received from the host. */
    @Volatile var bytesReceived = 0
        private set

    /** Replaces the text answering a line (echo and prompt excluded); identity by default. */
    @Volatile var replyFilter: (line: String, reply: String) -> String = { _, r -> r }

    /** Changes what arrives at the adapter, e.g. to lose a character. */
    @Volatile var inputFilter: (ByteArray) -> ByteArray = { it }

    /** Extra time before the answer to a line. */
    @Volatile var extraDelayMs: (line: String) -> Int = { 0 }

    /** False: the prompt after this line gets lost. */
    @Volatile var promptAfter: (line: String) -> Boolean = { true }

    private val lock = Object()
    private val out = ArrayDeque<Out>()
    private val input = StringBuilder()
    private var lost = false
    private var closed = false

    private var echo = quirks.echoAtFirst
    private var headers = false
    private var spaces = true
    private var linefeeds = false
    private var requestId: Int? = null
    private var receiveId: Int? = null
    private var flowId: Int? = null
    private var flowData: String? = null
    private var extension: Int? = null
    private var flowMode = 0
    private var protocolChar: Char = '0'
    private var searched = false
    private var lastLine = ""

    /** Breaks the connection: every later call throws. */
    fun loseLink() = synchronized(lock) {
        lost = true
        lock.notifyAll()
    }

    /**
     * The adapter restarts, as after a voltage drop: all volatile settings and unsent text are
     * gone, and it prints its start-up text unless [banner] is false (lost on the way).
     */
    fun restart(banner: Boolean = true) = synchronized(lock) {
        out.clear()
        input.setLength(0)
        lastLine = ""
        defaults()
        if (banner) emit("$eol$eol${quirks.identity}$eol$eol>", 0, false)
    }

    /** The adapter's own periodic K-Line messages; on by default, `AT SW 00` stops them. */
    @Volatile var keepAlive = true
        private set

    /** Text the host did not ask for. */
    fun injectUnsolicited(text: String) = synchronized(lock) { emit(text, 0, false) }

    override fun write(bytes: ByteArray) = synchronized(lock) {
        requireUp()
        bytesReceived += bytes.size
        for (b in inputFilter(bytes)) onChar((b.toInt() and 0xFF).toChar())
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int = synchronized(lock) {
        val deadline = System.nanoTime() + timeoutMs * NS
        while (true) {
            requireUp()
            val now = System.nanoTime()
            val head = out.firstOrNull()
            if (head != null && head.atNanos <= now) {
                val n = minOf(buffer.size, quirks.chunk, head.bytes.size - head.pos)
                head.bytes.copyInto(buffer, 0, head.pos, head.pos + n)
                head.pos += n
                if (head.pos == head.bytes.size) out.removeFirst()
                return@synchronized n
            }
            val until = minOf(deadline, head?.atNanos ?: deadline)
            if (now >= deadline) return@synchronized 0
            val waitNs = maxOf(1L, until - now)
            lock.wait(waitNs / NS, (waitNs % NS).toInt())
        }
        @Suppress("UNREACHABLE_CODE")
        0
    }

    override fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    private fun requireUp() {
        if (closed) throw IOException("link closed")
        if (lost) throw IOException("link lost")
    }

    private fun emit(text: String, delayMs: Int, busy: Boolean) {
        if (text.isEmpty()) return
        // Strictly in order: nothing overtakes an earlier answer.
        val at = maxOf(System.nanoTime() + delayMs * NS, out.lastOrNull()?.atNanos ?: 0L)
        out.addLast(Out(at, text.toByteArray(Charsets.ISO_8859_1), busy))
        lock.notifyAll()
    }

    private fun onChar(c: Char) {
        val now = System.nanoTime()
        if (!quirks.ignoresInterrupt && out.any { it.busy && it.pos == 0 && it.atNanos > now }) {
            out.removeAll { it.busy && it.pos == 0 }
            emit("STOPPED$eol$eol>", 0, false)
            return // the interrupting character is discarded
        }
        if (echo && !quirks.noEcho) emit(if (c == '\r') eol else c.toString(), 0, false)
        if (c != '\r') {
            if (c > ' ') input.append(c.uppercaseChar())
            return
        }
        val line = input.toString().ifEmpty { lastLine } // an empty line repeats the last command
        input.setLength(0)
        lastLine = line
        executedLines += line
        val body = replyFilter(line, execute(line))
        val shown = body.split('\r').filter { it.isNotEmpty() }.joinToString("") { it + eol }
        // Listening for something nobody sends ends only by an interruption.
        val forever = line.startsWith("ATMP") && body.isEmpty()
        emit(shown + eol + (if (promptAfter(line)) ">" else ""), if (forever) 3_600_000 else quirks.latencyMs + extraDelayMs(line), true)
    }

    private val eol: String get() = if (linefeeds) "\r\n" else "\r"

    private fun execute(line: String): String {
        if (quirks.unknownCommands.any { line.startsWith(it) }) return "?"
        return if (line.startsWith("AT")) at(line.drop(2)) else request(line)
    }

    private fun defaults() {
        echo = true; headers = false; spaces = true; linefeeds = quirks.linefeedsStuckOn || quirks.linefeedsByDefault
        requestId = null; receiveId = null; flowId = null; flowData = null; extension = null; flowMode = 0; searched = false; protocolChar = '0'
        keepAlive = true
    }

    private fun at(c: String): String {
        when {
            c == "Z" -> {
                defaults()
                return "\r" + quirks.identity
            }
            c == "I" -> return quirks.identity
            c == "DPN" -> return (if (protocolChar == '0') "A" else "") + busProtocol.number
            c == "E0" -> echo = quirks.echoStuckOn
            c == "E1" -> echo = true
            c == "H0" || c == "H1" -> headers = c == "H1" && !quirks.headersStuckOff
            c == "S0" || c == "S1" -> spaces = c == "S1" || quirks.spacesStuckOn
            c == "L0" || c == "L1" -> linefeeds = c == "L1" || quirks.linefeedsStuckOn
            Regex("[ST]P[0-9A-C]").matches(c) -> protocolChar = c[2]
            Regex("SH[0-9A-F]{3}").matches(c) -> requestId = c.drop(2).toInt(16)
            Regex("SH[0-9A-F]{6}").matches(c) -> requestId = 0x18000000 or c.drop(2).toInt(16)
            Regex("CRA([0-9A-F]{3}|[0-9A-F]{8})").matches(c) -> receiveId = c.drop(3).toInt(16)
            Regex("FCSH([0-9A-F]{3}|[0-9A-F]{8})").matches(c) -> flowId = c.drop(4).toInt(16)
            Regex("FCSD([0-9A-F]{2}){1,5}").matches(c) -> flowData = c.drop(4)
            c == "CEA" -> extension = null
            Regex("CEA[0-9A-F]{2}").matches(c) -> extension = c.drop(3).toInt(16)
            Regex("MP[0-9A-F]{4}1").matches(c) -> {
                val pgn = c.substring(2, 6)
                return broadcasts[pgn.toInt(16)]?.let { d -> nextSender(pgn.toInt(16), d) }?.let { (from, d) -> "18$pgn%02X".format(from) + hex(d).replace(" ", "") }.orEmpty()
            }
            c == "FCSM0" -> flowMode = 0
            // Id and data must have been defined before.
            c == "FCSM1" -> if (flowId != null && flowData != null) flowMode = 1 else return "?"
            c == "SW00" -> keepAlive = false
            Regex("M[01]|AL|NL|CSM1|JHF0|CAF[01]|AT[012]|ST[0-9A-F]{2}|CP18|AR").matches(c) -> Unit
            else -> return "?"
        }
        return "OK"
    }

    private fun request(line: String): String {
        if (line.isEmpty() || line.length > 16 || !line.all { it in "0123456789ABCDEF" }) return "?"
        val digits = line.take(line.length / 2 * 2) // an odd last digit is the response count
        if (digits.isEmpty()) return "?"
        val req = ByteArray(minOf(digits.length / 2, quirks.maxRequestBytes)) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val fixed = protocolChar != '0'
        val prefix = when {
            searched -> ""
            busProtocol.isCan -> if (fixed || !quirks.searching) "" else "SEARCHING...\r"
            busProtocol.isKLine -> "BUS INIT: ...OK\r"
            else -> if (fixed || !quirks.searching) "" else "SEARCHING...\r"
        }
        if (ecus.isEmpty() || fixed && protocolChar != busProtocol.number) {
            return when {
                !fixed -> "SEARCHING...\rUNABLE TO CONNECT"
                protocolChar in '3'..'5' -> "BUS INIT: ...ERROR"
                else -> "CAN ERROR"
            }
        }
        searched = true
        busRequests += req
        val lines = ecus.filter { reaches(it) }.flatMap { ecu ->
            ecu.requests += req
            val p = if (ecu.silent) null else answer(ecu, req)
            val lines = p?.let { format(ecu, it) }.orEmpty()
            // Without flow control on its own request id the unit stops after the first frame.
            if (p != null && p.size > (if (ecu.target == null) 7 else 6) && busProtocol.isCan && !flowControlReaches(ecu)) lines.take(if (headers) 1 else 2) else lines
        }
        return prefix + if (lines.isEmpty()) "NO DATA" else lines.joinToString("\r")
    }

    private fun requestIdOf(e: VirtualElmEcu): Int = e.requestId
        ?: if (busProtocol.framing == Elm327Framing.CAN_11BIT) e.address - 8 else 0x18DA00F1 or ((e.address and 0xFF) shl 8)

    private fun functional() = requestId.let { it == null || it == 0x7DF || it == 0x18DB33F1 }

    private fun reaches(e: VirtualElmEcu): Boolean {
        if (!busProtocol.isCan) return true
        if (extension != e.target) return false
        if (!functional() && requestId != requestIdOf(e)) return false
        // The default filter passes the OBD-II response ids only.
        return receiveId?.let { it == e.address } ?: Elm327Allowlist.isDiagnosticResponseId(e.address, busProtocol.framing)
    }

    /** Mode 0 is modelled as "standard partner of the response id"; the documents name no rule for other pairs. */
    private fun flowControlReaches(e: VirtualElmEcu): Boolean {
        val id = if (flowMode == 1) flowId!! else requestIdOf(VirtualElmEcu(e.address, null))
        flowControlIds += id
        return id == requestIdOf(e) && (e.target == null || flowMode == 1 && flowData!!.startsWith("%02X30".format(e.target)))
    }

    private fun answer(e: VirtualElmEcu, req: ByteArray): ByteArray? {
        if (busProtocol.isCan && !functional()) e.other(req)?.let { return it }
        if (!e.obdOnUds) e.faults?.takeIf { it.handles(req) }?.let { return it.answer(req) }
        if (e.obdOnUds && ObdFaultReads.isUds(req)) return e.faults?.answerUds(req)
        if (e.obdOnUds) return if (ObdOnUds.refusal(req) != null) null else answer(VirtualElmEcu(e.address, e.profile), byteArrayOf(1, req[2]))?.let { byteArrayOf(0x62, 0xF4.toByte()) + it.drop(1) }
        val sid = req[0].toInt() and 0xFF
        if (sid == 0x21 || sid == 0x22) return record(e, sid, req)
        val profile = e.profile ?: return null
        val data = profile.mode01
        return when (sid) {
            0x01 -> {
                var out = byteArrayOf(0x41)
                for (b in req.drop(1)) {
                    val pid = b.toInt() and 0xFF
                    if (Obd2Pids.isBitmapPid(pid)) {
                        val all = data.keys + (0x20..0xE0 step 0x20).filter { base -> data.keys.any { it > base } }
                        if (pid == 0 || pid in all) out += byteArrayOf(b) + Obd2Pids.encodeBitmap(pid, all)
                    } else {
                        data[pid]?.let { out += byteArrayOf(b) + it }
                    }
                }
                out.takeIf { it.size > 1 }
            }
            0x09 -> if (req.size == 2 && req[1].toInt() == 2) byteArrayOf(0x49, 2, 1) + profile.vin.toByteArray(Charsets.US_ASCII) else null
            0x04 -> byteArrayOf(0x44) // recorded in busRequests; tests assert it never happens
            else -> null
        }
    }

    private fun record(e: VirtualElmEcu, sid: Int, req: ByteArray): ByteArray? {
        if (busProtocol.isCan && functional()) return null
        fun negative(nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())
        if (e.records.isEmpty()) return negative(0x11)
        val width = if (sid == 0x22) 2 else 1
        if (req.size == 1 || (req.size - 1) % width != 0) return negative(0x13)
        val ids = (1 until req.size step width).map { at -> (0 until width).fold(0) { acc, i -> (acc shl 8) or (req[at + i].toInt() and 0xFF) } }
        ids.firstNotNullOfOrNull { e.negatives[sid to it] }?.let { return negative(it) }
        var out = byteArrayOf((sid + 0x40).toByte())
        for (id in ids) e.records[sid to id]?.let { d ->
            for (i in width - 1 downTo 0) out += (id ushr (8 * i)).toByte()
            out += d
        }
        return if (out.size == 1) negative(0x31) else out
    }

    private fun hex(b: ByteArray) = b.joinToString(if (spaces) " " else "") { "%02X".format(it) }

    private fun format(e: VirtualElmEcu, p: ByteArray): List<String> {
        val address = e.address
        if (!busProtocol.isCan) return withChecksum(address, p)
        if (e.target != null) return extendedFrames(address, p)
        if (!headers) {
            if (p.size <= 7) return listOf(hex(p))
            val parts = listOf(p.copyOf(6)) + p.drop(6).chunked(7).map { it.toByteArray().copyOf(7) }
            return listOf("%03X".format(p.size)) + parts.mapIndexed { i, d -> "%X:".format(i and 0xF) + (if (spaces) " " else "") + hex(d) }
        }
        val frames = if (p.size <= 7) {
            listOf((byteArrayOf(p.size.toByte()) + p).copyOf(8))
        } else {
            listOf(byteArrayOf((0x10 or (p.size ushr 8)).toByte(), p.size.toByte()) + p.copyOf(6)) +
                p.drop(6).chunked(7).mapIndexed { i, d -> (byteArrayOf((0x20 or ((i + 1) and 0xF)).toByte()) + d.toByteArray()).copyOf(8) }
        }
        val id = if (busProtocol.framing == Elm327Framing.CAN_11BIT) "%03X".format(address) else hex(ByteArray(4) { (address ushr (24 - 8 * it)).toByte() })
        return frames.map { id + (if (spaces) " " else "") + hex(it) }
    }

    /** The tester address comes first, so one byte less fits. */
    private fun extendedFrames(address: Int, p: ByteArray): List<String> {
        val bodies = if (p.size <= 6) listOf(byteArrayOf(p.size.toByte()) + p)
        else listOf(byteArrayOf((0x10 or (p.size ushr 8)).toByte(), p.size.toByte()) + p.copyOf(5)) +
            p.drop(5).chunked(6).mapIndexed { i, d -> byteArrayOf((0x20 or ((i + 1) and 0xF)).toByte()) + d.toByteArray() }
        return bodies.map { "%03X".format(address) + (if (spaces) " " else "") + hex((byteArrayOf(0xF1.toByte()) + it).copyOf(8)) }
    }

    private fun withChecksum(address: Int, p: ByteArray): List<String> {
        // Long service 09 data travel in numbered four-byte parts, padded in front.
        val codes = p[0].toInt() in setOf(0x43, 0x47)
        // Three codes per message and no count.
        val parts = if (codes) p.drop(2).chunked(6).ifEmpty { listOf(emptyList()) }.map { byteArrayOf(p[0]) + it.toByteArray().copyOf(6) } else if (p.size <= 7) listOf(p) else p.drop(3).let { d -> List((4 - d.size % 4) % 4) { 0.toByte() } + d }
            .chunked(4).mapIndexed { i, d -> byteArrayOf(p[0], p[1], (i + 1).toByte()) + d.toByteArray() }
        return parts.map {
            if (!busProtocol.isKLine) return@map hex(if (headers) J1850Framing.answerFrame(busProtocol.framing, address, it) else it)
            val head = if (busProtocol.framing == Elm327Framing.ISO9141) byteArrayOf(0x48, 0x6B, address.toByte())
            else byteArrayOf((0x80 or it.size).toByte(), Obd2KLineFraming.TESTER.toByte(), address.toByte())
            hex(if (headers) Obd2KLineFraming.withChecksum(head + it) else it)
        }
    }

    companion object {
        private const val NS = 1_000_000L

        /** Address of the engine ECU on [p]. */
        @JvmStatic
        fun defaultAddress(p: Elm327Protocol): Int = when (p.framing) {
            Elm327Framing.CAN_11BIT -> 0x7E8
            Elm327Framing.CAN_29BIT -> 0x18DAF110
            else -> 0x10
        }
    }
}
