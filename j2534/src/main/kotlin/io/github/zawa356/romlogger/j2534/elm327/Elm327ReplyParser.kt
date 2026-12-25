package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.obd.Obd2KLineFraming

/**
 * Turns the text between a request and its `>` into payloads. Strict on purpose: one line
 * that is not understood rejects the whole reply, because a dropped character elsewhere in
 * it cannot be ruled out. Lengths are checked against the ISO-TP PCI (CAN) or the header and
 * checksum (K-Line), which `AT H1` makes visible; a lost hex pair therefore shows up instead
 * of shifting the data. A character changed into another hex digit is not detectable on CAN.
 */
object Elm327ReplyParser {
    private val HEX = Regex("[0-9A-F]+")
    private val SEGMENT = Regex("([0-9A-F]):([0-9A-F]+)")
    private val PROGRESS = Regex("^(SEARCHING\\.*|BUSINIT:\\.*(OK)?)")
    private val INTERNAL_ERROR = Regex("ERR[0-9A-F]{2}")

    /** Non-empty lines, upper case, without spaces, NULs and the echoed [command] in front. */
    fun lines(text: String, command: String?): List<String> {
        val all = text.uppercase().split('\r', '\n').map { l -> l.filter { it != ' ' && it != '\u0000' } }.filter { it.isNotEmpty() }
        return if (command != null && all.firstOrNull() == command) all.drop(1) else all
    }

    /** The adapter message in [lines], if there is one. Any such message outranks data. */
    fun errorIn(lines: List<String>, identity: String?): Elm327Reply.Failed? {
        fun failed(e: Elm327Error) = Elm327Reply.Failed(e, "adapter reported ${e.name}")
        for (l in lines) {
            when {
                l == "?" -> return failed(Elm327Error.NOT_UNDERSTOOD)
                l.endsWith("NODATA") -> return failed(Elm327Error.NO_DATA)
                l.endsWith("UNABLETOCONNECT") -> return failed(Elm327Error.UNABLE_TO_CONNECT)
                l.startsWith("BUSINIT") && l.endsWith("ERROR") -> return failed(Elm327Error.BUS_INIT_ERROR)
                l.endsWith("CANERROR") -> return failed(Elm327Error.CAN_ERROR)
                l.endsWith("BUSBUSY") || l.endsWith("BUSERROR") || l.endsWith("FBERROR") -> return failed(Elm327Error.BUS_ERROR)
                l.endsWith("STOPPED") -> return failed(Elm327Error.STOPPED)
                // May share a line with the last, often incomplete, frame.
                l.endsWith("BUFFERFULL") || l.endsWith("OUTOFMEMORY") -> return failed(Elm327Error.BUFFER_FULL)
                l.endsWith("RXERROR") -> return failed(Elm327Error.RX_ERROR)
                l.endsWith("DATAERROR") -> return failed(Elm327Error.DATA_ERROR)
                isRestart(l, identity) -> return failed(Elm327Error.ADAPTER_RESET)
                INTERNAL_ERROR.matches(l) -> return failed(Elm327Error.ADAPTER_ERROR)
            }
        }
        return null
    }

    /** Start-up text or low-voltage message, possibly behind characters printed before it. */
    fun isRestart(line: String, identity: String?): Boolean {
        val id = identity?.uppercase()?.filter { it != ' ' }
        return line.endsWith("LVRESET") || "ELM327" in line || !id.isNullOrEmpty() && id in line
    }

    /**
     * Parses [lines] (from [lines]) of a reply on a bus with [framing]. CAN frames must come from
     * an OBD-II response id or from [responseId], the active manufacturer pair's. With
     * [extendedAddress] every frame starts with the tester address.
     */
    fun parse(lines: List<String>, framing: Elm327Framing, headers: Boolean, identity: String? = null, responseId: Int? = null, extendedAddress: Boolean = false): Elm327Reply {
        errorIn(lines, identity)?.let { return it }
        // Progress texts of the automatic search / K-Line initialisation precede the data.
        val data = lines.map { it.replace(PROGRESS, "") }.filter { it.isNotEmpty() }
        if (data.isEmpty()) return bad("no data and no message before the prompt")
        return when {
            // Without headers it stays open whether the address byte is shown.
            !headers -> if (extendedAddress) bad("extended addressing needs headers") else headerless(data)
            framing == Elm327Framing.CAN_11BIT -> can(data, 3, framing, responseId, extendedAddress)
            framing == Elm327Framing.CAN_29BIT -> can(data, 8, framing, responseId, extendedAddress)
            framing == Elm327Framing.J1939 -> bad("no answers on J1939")
            else -> withChecksum(data, framing)
        }
    }

    private fun bad(why: String) = Elm327Reply.Failed(Elm327Error.UNPARSEABLE, why)
    private fun incomplete(why: String) = Elm327Reply.Failed(Elm327Error.INCOMPLETE, why)

    private fun hex(s: String): ByteArray? {
        if (s.isEmpty() || s.length % 2 != 0 || !HEX.matches(s)) return null
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private class Assembly(val total: Int) {
        var data = ByteArray(0)
        var next = 1
    }

    /** `<id><up to 8 bytes>` per line, PCI included. Same layout with automatic formatting on or off. */
    private fun can(lines: List<String>, idDigits: Int, framing: Elm327Framing, responseId: Int?, addressed: Boolean): Elm327Reply {
        val room = if (addressed) 7 else 8
        val out = ArrayList<Elm327Message>()
        val open = LinkedHashMap<Int, Assembly>()
        for (l in lines) {
            if (l.length <= idDigits || !HEX.matches(l)) return bad("line is not a CAN frame")
            val id = l.substring(0, idDigits).toLong(16).toInt()
            val all = hex(l.substring(idDigits))
            if (all == null || all.size > 8) return bad("CAN frame with a broken data length")
            if (addressed && (all.size < 2 || all[0] != Obd2KLineFraming.TESTER.toByte())) return bad("frame is not addressed to the tester")
            val d = if (addressed) all.copyOfRange(1, all.size) else all
            if (id != responseId && !Elm327Allowlist.isDiagnosticResponseId(id, framing)) return bad("not a diagnostic response id")
            val pci = d[0].toInt() and 0xFF
            // Legislated OBD frames are padded to 8 bytes; an unpadded frame has exactly the announced size.
            fun sizeOk(used: Int) = d.size == room || d.size == used + 1
            when (pci ushr 4) {
                0 -> {
                    if (pci !in 1 until room || !sizeOk(pci)) return bad("single frame length does not match its data")
                    if (id in open) return incomplete("single frame inside a multi-frame answer")
                    out += Elm327Message(id, d.copyOfRange(1, 1 + pci))
                }
                1 -> {
                    if (d.size != room) return bad("short first frame")
                    val total = ((pci and 0x0F) shl 8) or (d[1].toInt() and 0xFF)
                    if (total < room) return bad("first frame announces a single-frame length")
                    if (id in open) return incomplete("first frame inside a multi-frame answer")
                    open[id] = Assembly(total).apply { data = d.copyOfRange(2, room) }
                }
                2 -> {
                    val a = open[id] ?: return incomplete("consecutive frame without a first frame")
                    if (pci and 0x0F != a.next and 0x0F) return incomplete("consecutive frame number is out of order")
                    val used = minOf(room - 1, a.total - a.data.size)
                    if (!sizeOk(used)) return bad("consecutive frame length does not match its data")
                    a.data += d.copyOfRange(1, 1 + used)
                    a.next++
                    if (a.data.size == a.total) {
                        out += Elm327Message(id, a.data)
                        open.remove(id)
                    }
                }
                else -> return bad("unexpected ISO-TP frame type")
            }
        }
        return if (open.isNotEmpty()) incomplete("multi-frame answer is unfinished") else Elm327Reply.Messages(out)
    }

    private fun kLineAnswer(framing: Elm327Framing, raw: ByteArray): Pair<Int, ByteArray>? {
        val format = if (framing == Elm327Framing.ISO9141) Obd2KLineFraming.Format.ISO9141_2 else Obd2KLineFraming.Format.ISO14230_4
        val f = Obd2KLineFraming.parse(format, raw, hasChecksum = true) ?: return null
        // A request header (68 6A F1) is well-formed too, but is not an answer.
        val toTester = if (format == Obd2KLineFraming.Format.ISO9141_2) f.target == Obd2KLineFraming.ISO9141_RESP_TARGET else f.target == Obd2KLineFraming.TESTER
        return if (toTester) f.source to f.payload else null
    }

    /** K-Line and J1850: header, payload and checksum per line; numbered service 09 parts of one ECU are joined. */
    private fun withChecksum(lines: List<String>, framing: Elm327Framing): Elm327Reply {
        val byEcu = LinkedHashMap<Int, MutableList<ByteArray>>()
        for (l in lines) {
            val raw = hex(l) ?: return bad("line is not a frame")
            val (source, payload) = (if (framing == Elm327Framing.J1850_PWM || framing == Elm327Framing.J1850_VPW) J1850Framing.answer(framing, raw) else kLineAnswer(framing, raw))
                ?: return bad("header, length, checksum or destination is wrong")
            byEcu.getOrPut(source) { ArrayList() } += payload
        }
        val out = ArrayList<Elm327Message>()
        for ((ecu, parts) in byEcu) {
            val numbered = parts.size > 1 && parts.all { it.size > 3 && it[0] == 0x49.toByte() && it[1] == parts[0][1] }
            if (!numbered) {
                parts.forEach { out += Elm327Message(ecu, it) }
                continue
            }
            if (parts.withIndex().any { (i, p) -> p[2].toInt() and 0xFF != i + 1 }) return incomplete("service 09 parts are out of order")
            // Same shape as the CAN answer: 49 <type> <item count = 1> <data>.
            out += Elm327Message(ecu, byteArrayOf(0x49, parts[0][1], 1) + parts.map { it.copyOfRange(3, it.size) }.reduce { a, b -> a + b })
        }
        return Elm327Reply.Messages(out)
    }

    /**
     * Headers off (clones that ignore `AT H1`): plain payload lines, or a length line followed
     * by `0:…`, `1:…` segments. Senders are invisible, so only one answer can be accepted.
     */
    private fun headerless(lines: List<String>): Elm327Reply {
        if (lines.size == 1 && ':' !in lines[0]) {
            val p = hex(lines[0]) ?: return bad("line is not hex")
            return Elm327Reply.Messages(listOf(Elm327Message(null, p)))
        }
        if (lines[0].length == 3 && HEX.matches(lines[0])) {
            val total = lines[0].toInt(16)
            var data = ByteArray(0)
            for ((i, l) in lines.drop(1).withIndex()) {
                val m = SEGMENT.matchEntire(l) ?: return bad("line is not a numbered segment")
                if (m.groupValues[1].toInt(16) != i and 0x0F) return incomplete("segment number is out of order")
                val part = hex(m.groupValues[2]) ?: return bad("segment is not hex")
                val used = minOf(if (i == 0) 6 else 7, total - data.size)
                if (used <= 0 || part.size != used && part.size != (if (i == 0) 6 else 7)) return bad("segment length does not match")
                data += part.copyOf(used)
            }
            return if (data.size == total && total >= 8) Elm327Reply.Messages(listOf(Elm327Message(null, data))) else incomplete("segments do not add up to the announced length")
        }
        if (lines.all { hex(it) != null }) return Elm327Reply.Failed(Elm327Error.AMBIGUOUS, "several answers without headers")
        return bad("reply without headers has an unknown shape")
    }
}
