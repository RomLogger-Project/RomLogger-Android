package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import java.io.IOException

/**
 * SYNTHETIC USB side of an OpenPort-like adapter for CAN / ISO15765: a byte-stream parser and
 * printer written from the public description (openport-can.md §3, S3 §2–§9) in front of the
 * semantic [FakeOpenPortCanAdapter], which does channels, filters, ISO-TP and the bus.
 *
 * It consumes host bytes the way the description says the adapter does: a line announces how
 * many payload bytes follow, and exactly that many are taken, whatever they are. A host that
 * announces the wrong length therefore derails this fake as it would the adapter. An `att` with
 * a budget but no command number is not answered; an unknown command is not answered.
 *
 * Every [open] is one plug-in / claim of the pipe. Threading: one host thread.
 */
class FakeOpenPortCanUsb(
    val adapter: FakeOpenPortCanAdapter,
    /** False: firmware 1.15 style, replies never carry the command number. */
    private val numbersReplies: Boolean = true,
    /** Bytes per bulk IN packet. */
    private val packetSize: Int = 64,
    /** True: replies and records run together in one stream; false: each starts its own packet. */
    private val joinUnits: Boolean = false,
) : UsbBulkIoFactory {
    /** Every complete host line, without CR LF. */
    val lines = mutableListOf<String>()

    /** All bytes the host wrote. */
    var bytesWritten = 0
        private set

    /** Bytes put in front of the next reply (noise, a stray record, …). */
    var beforeNextReply: ByteArray? = null

    /** `are <code>` for the next line with this prefix. */
    var refuseNext: Pair<String, Int>? = null

    /** Lines with this prefix are carried out but not answered. */
    var silentFor: String? = null

    /** Pin 16 as the adapter measures it now (null: `are 19`). */
    var pin16: () -> Int? = { adapter.readBatteryMillivolts() }

    /** The next bulk OUT accepts only this many bytes. */
    var truncateNextWrite: Int? = null

    private val config = HashMap<Pair<Int, Int>, Int>()
    private val units = ArrayDeque<ByteArray>()
    private var current: Pipe? = null
    private var firmware = ""

    /** Makes [bytes] arrive at the host as received data. */
    fun inject(bytes: ByteArray) { units.addLast(bytes) }

    override fun open(): UsbBulkIo {
        firmware = try { adapter.open() } catch (e: J2534Exception) { throw IOException("no such device") }
        units.clear()
        return Pipe().also { current = it }
    }

    private inner class Pipe : UsbBulkIo {
        private var pending = ByteArray(0)
        private var closed = false
        private val gone get() = closed || adapter.state != FakeOpenPortCanAdapter.State.OPEN

        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
            if (gone) return -1
            val n = truncateNextWrite?.coerceAtMost(bytes.size) ?: bytes.size
            truncateNextWrite = null
            bytesWritten += n
            pending += bytes.copyOf(n)
            while (step()) { /* next command */ }
            return n
        }

        /** Carries out one complete command of [pending]; false when more bytes are needed. */
        private fun step(): Boolean {
            val nl = (0 until pending.size - 1).firstOrNull { pending[it] == '\r'.code.toByte() && pending[it + 1] == '\n'.code.toByte() } ?: return false
            val line = String(pending, 0, nl, Charsets.US_ASCII)
            val payloadSize = payloadSize(line)
            if (pending.size < nl + 2 + payloadSize) return false
            val payload = pending.copyOfRange(nl + 2, nl + 2 + payloadSize)
            pending = pending.copyOfRange(nl + 2 + payloadSize, pending.size)
            if (line.isNotEmpty()) {
                lines += line
                carryOut(line, payload)
            }
            return true
        }

        override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
            val until = System.nanoTime() + timeoutMs * 1_000_000L
            while (true) {
                if (gone) return -1
                collectRecords()
                if (units.isNotEmpty()) return packet(buffer)
                if (System.nanoTime() >= until) return 0
                Thread.sleep(1)
            }
        }

        private fun packet(buffer: ByteArray): Int {
            var n = 0
            val max = minOf(packetSize, buffer.size)
            while (n < max && units.isNotEmpty()) {
                val u = units.removeFirst()
                val take = minOf(max - n, u.size)
                System.arraycopy(u, 0, buffer, n, take)
                n += take
                if (take < u.size) units.addFirst(u.copyOfRange(take, u.size))
                if (!joinUnits) break
            }
            return n
        }

        override fun close() {
            if (closed) return
            closed = true
            if (current === this) adapter.close()
        }
    }

    private fun payloadSize(line: String): Int {
        val t = line.split(' ')
        return when {
            t[0].startsWith("att") -> t[1].toInt()
            t[0].startsWith("atf") -> t[3].toInt() * if (t[1] == "3") 3 else 2
            else -> 0
        }
    }

    private fun collectRecords() {
        for (p in adapter.openChannelProtocols) {
            while (true) units.addLast(bytesOf(adapter.poll(p, 0) ?: break))
        }
    }

    private fun carryOut(line: String, payload: ByteArray) {
        val t = line.split(' ')
        val verb = t[0].take(3)
        val ch = t[0].drop(3).toIntOrNull() ?: -1
        val args = when (verb) { "ati", "ata", "atc" -> 0; "atr", "atk", "atg" -> 1; "ats" -> 2; "ato", "atf", "att" -> 3; else -> return }
        val number = t.getOrNull(1 + args)
        if (verb == "att" && t.size == 1 + args) return // budget without number: no reply, nothing sent
        val text = try {
            refuseNext?.takeIf { line.startsWith(it.first) }?.let { refuseNext = null; throw J2534Exception(it.second, "scripted") }
            when (verb) {
                "ati" -> "ari $firmware"
                "ata" -> { adapter.openChannelProtocols.forEach(adapter::closeChannel); "aro" }
                "atr" -> "arr 16 ${pin16() ?: throw J2534Exception(S.ERR_PIN_INVALID, "")}"
                "ato" -> { adapter.openChannel(ch, t[1].toInt(), t[2].toInt()); "aro" }
                "atc" -> { adapter.closeChannel(ch); "aro" }
                "atf" -> {
                    val n = t[3].toInt()
                    fun part(i: Int) = payload.copyOfRange(i * n, (i + 1) * n)
                    "arf$ch ${adapter.startFilter(ch, t[1].toInt(), t[2].toInt(), part(0), part(1), if (t[1] == "3") part(2) else null)}"
                }
                "atk" -> { adapter.stopFilter(ch, t[1].toInt()); "aro" }
                "ats" -> { adapter.setConfig(ch, t[1].toInt(), t[2].toInt()); config[ch to t[1].toInt()] = t[2].toInt(); "aro" }
                "atg" -> "arg$ch ${t[1]} ${config[ch to t[1].toInt()] ?: 0}"
                else -> { adapter.transmit(ch, t[2].toInt(), payload, (t.getOrNull(3)?.toInt() ?: 1_000_000) / 1000); "aro" }
            }
        } catch (e: J2534Exception) {
            if (adapter.commandsSilent || adapter.state != FakeOpenPortCanAdapter.State.OPEN) return
            "are ${e.status}"
        }
        if (silentFor?.let { line.startsWith(it) } == true) return
        val tail = when {
            verb == "ati" -> ""
            !numbersReplies -> ""
            number != null -> " $number"
            text.startsWith("arf") || text.startsWith("arg") -> " 0"
            else -> ""
        }
        beforeNextReply?.let { units.addLast(it); beforeNextReply = null }
        units.addLast("$text$tail\r\n".toByteArray(Charsets.US_ASCII))
    }

    companion object {
        /** One binary record: 'a' 'r' digit, length, status, µs time, id and data. */
        fun record(channel: Int, status: Int, timestampUs: Long, idAndData: ByteArray): ByteArray {
            val head = byteArrayOf('a'.code.toByte(), 'r'.code.toByte(), ('0'.code + channel).toByte(), (5 + idAndData.size).toByte(), status.toByte())
            return head + ByteArray(4) { (timestampUs ushr (24 - 8 * it)).toByte() } + idAndData
        }

        private fun bytesOf(r: OpenPortCanRecord): ByteArray {
            val status = when (r.kind) {
                OpenPortCanRecord.Kind.RAW_FRAME, OpenPortCanRecord.Kind.MESSAGE_PART -> 0x00
                OpenPortCanRecord.Kind.TX_DONE -> 0x10
                OpenPortCanRecord.Kind.MESSAGE_START -> 0x80
                OpenPortCanRecord.Kind.MESSAGE_END -> 0x40
            } or if (r.extendedId) 0x02 else 0
            check(r.protocolId == J2534Protocol.CAN || r.protocolId == J2534Protocol.ISO15765)
            return record(r.protocolId, status, r.timestampUs, r.data)
        }
    }
}
