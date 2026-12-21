package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmDirection
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import java.util.ArrayDeque

/**
 * SYNTHETIC SSM2 ECU (no vehicle data). Answers 0xBF with invented SSM/ROM IDs and 0xA8
 * single-mode reads from an invented memory map; everything else, including a read that
 * touches an address outside the map, gets silence (like an ECU ignoring the request).
 *
 * Faults are queued with [inject] and apply to the next requests, one per request.
 * Not thread-safe (single owner thread, like the device layer).
 */
class VirtualSsmEcu @JvmOverloads constructor(
    memory: Map<Int, Int> = DEFAULT_MEMORY,
    ssmId: ByteArray = SYNTHETIC_SSM_ID,
    romId: ByteArray = SYNTHETIC_ROM_ID,
) {
    enum class Fault {
        /** No answer at all. */
        NO_REPLY,
        /** Answer cut short (last 2 bytes never arrive). */
        SHORT_FRAME,
        /** Answer with a wrong checksum byte. */
        BAD_CHECKSUM,
        /** Header byte destroyed; the rest arrives. */
        CORRUPT_HEADER,
        /** Valid frame, but one data byte too few for the request. */
        WRONG_LENGTH,
        /** Valid frame with a response code that is not the expected one (negative-like). */
        UNEXPECTED_CODE,
        /** Noise bytes before a valid answer. */
        GARBAGE_PREFIX,
        /** Valid answer delivered 1 byte per chunk with gaps. */
        SPLIT_DELIVERY,
        /** The link drops right after the request. */
        DISCONNECT,
        /**
         * Late reply: the valid answer is withheld and arrives just before the answer to the
         * next request of any kind (PR #52 review P1-2 regression tests).
         */
        LATE_REPLY_NEXT_REQUEST,
        /**
         * Late reply that lands inside the response wait of the next 0xA8 read: withheld until
         * then and delivered just before that read's own answer. Not physical for a serial ECU
         * (it would have to skip intervening requests); used to prove a client never attributes
         * an unverifiable frame.
         */
        LATE_REPLY_NEXT_READ,
        /** The valid answer is put on the line twice, back to back. */
        DUPLICATE_REPLY,
    }

    /** What the ECU puts on the line for one request. */
    sealed interface Reply {
        data object Silent : Reply
        data object Disconnect : Reply
        /** Byte chunks delivered [gapMs] apart, the first [delayMs] after the request. */
        class Bytes(val chunks: List<ByteArray>, val delayMs: Long, val gapMs: Long) : Reply
    }

    private val mem = HashMap(memory)
    private val ssm = ssmId.copyOf()
    private val rom = romId.copyOf()
    private val faults = ArrayDeque<Fault>()
    private var deferred: ByteArray? = null
    private var deferredToNextRead = false

    /** Response delay after the request (ms). */
    var responseDelayMs: Long = 20

    /** Every request seen (copies), for assertions that nothing unexpected reached the "ECU". */
    val requests = mutableListOf<ByteArray>()

    fun inject(vararg f: Fault) { f.forEach { faults.add(it) } }

    fun pendingFaults(): Int = faults.size

    fun poke(address: Int, value: Int) { mem[address] = value and 0xFF }

    /** A late reply is still withheld (see [Fault.LATE_REPLY_NEXT_REQUEST]). */
    val hasDeferredReply: Boolean get() = deferred != null

    fun answer(request: ByteArray): Reply {
        requests += request.copyOf()
        val isRead = request.size > 4 && request[4] == SsmProtocol.CMD_READ_ADDRESSES.toByte()
        val late = deferred?.takeIf { !deferredToNextRead || isRead }
        if (late != null) deferred = null
        val own = answerOwn(request)
        if (late == null) return own
        // The late frame arrives first, half a response delay before this request's own answer.
        val first = responseDelayMs / 2
        return when (own) {
            is Reply.Bytes -> Reply.Bytes(listOf(late) + own.chunks, first, (own.delayMs - first).coerceAtLeast(1))
            Reply.Silent -> Reply.Bytes(listOf(late), first, 0)
            Reply.Disconnect -> own
        }
    }

    private fun answerOwn(request: ByteArray): Reply {
        val fault = faults.poll()
        if (fault == Fault.DISCONNECT) return Reply.Disconnect
        if (fault == Fault.NO_REPLY) return Reply.Silent
        val frame = (SsmFrame.parse(request) as? SsmOutcome.Ok)?.value ?: return Reply.Silent
        if (frame.direction != SsmDirection.TESTER_TO_ECU) return Reply.Silent
        val req = frame.data()
        val data: ByteArray = when (frame.command) {
            SsmProtocol.CMD_INIT -> byteArrayOf(SsmProtocol.RESP_INIT.toByte()) + ssm + rom + CAPS
            SsmProtocol.CMD_READ_ADDRESSES -> {
                if (req.size < 5 || (req.size - 2) % 3 != 0 || req[1].toInt() != SsmProtocol.READ_MODE_SINGLE) return Reply.Silent
                val n = (req.size - 2) / 3
                val out = ByteArray(1 + n)
                out[0] = SsmProtocol.RESP_READ_ADDRESSES.toByte()
                for (i in 0 until n) {
                    val a = ((req[2 + i * 3].toInt() and 0xFF) shl 16) or
                        ((req[3 + i * 3].toInt() and 0xFF) shl 8) or (req[4 + i * 3].toInt() and 0xFF)
                    out[1 + i] = (mem[a] ?: return Reply.Silent).toByte()
                }
                out
            }
            else -> return Reply.Silent
        }
        return shape(fault, data)
    }

    private fun shape(fault: Fault?, data: ByteArray): Reply {
        val good = SsmKLine.ecuFrame(data)
        if (fault == Fault.LATE_REPLY_NEXT_REQUEST || fault == Fault.LATE_REPLY_NEXT_READ) {
            deferred = good
            deferredToNextRead = fault == Fault.LATE_REPLY_NEXT_READ
            return Reply.Silent
        }
        val one = { b: ByteArray -> Reply.Bytes(listOf(b), responseDelayMs, 0) }
        return when (fault) {
            null -> one(good)
            Fault.SHORT_FRAME -> one(good.copyOf(good.size - 2))
            Fault.BAD_CHECKSUM -> one(good.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
            Fault.CORRUPT_HEADER -> one(good.copyOf().also { it[0] = 0x00 })
            Fault.WRONG_LENGTH -> one(SsmKLine.ecuFrame(data.copyOf(data.size - 1).takeIf { it.isNotEmpty() } ?: data))
            Fault.UNEXPECTED_CODE -> one(SsmKLine.ecuFrame(byteArrayOf(0x7F, data[0])))
            Fault.GARBAGE_PREFIX -> one(byteArrayOf(0x55, 0x00, 0x80.toByte(), 0x12, 0x34) + good)
            Fault.SPLIT_DELIVERY -> Reply.Bytes(good.map { byteArrayOf(it) }, responseDelayMs, 3)
            Fault.DUPLICATE_REPLY -> Reply.Bytes(listOf(good, good.copyOf()), responseDelayMs, 0)
            Fault.NO_REPLY, Fault.DISCONNECT, Fault.LATE_REPLY_NEXT_REQUEST, Fault.LATE_REPLY_NEXT_READ -> Reply.Silent // handled above
        }
    }

    /**
     * The same ECU as a product [VehicleTransport] (answers become readable immediately), so
     * the product [io.github.zawa356.romlogger.core.vehicle.SsmReader] can be compared with
     * the J2534 path on identical memory.
     */
    fun vehicleTransport(): VehicleTransport = object : VehicleTransport {
        private val rx = ArrayDeque<Byte>()
        private var gone = false
        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            if (gone) throw java.io.IOException("disconnected")
            when (val r = answer(bytes)) {
                Reply.Silent -> Unit
                Reply.Disconnect -> gone = true
                is Reply.Bytes -> r.chunks.forEach { c -> c.forEach { rx.add(it) } }
            }
            return bytes.size
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (gone) return -1
            var n = 0
            while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.poll()
            return n
        }

        override fun close() { gone = true }
    }

    companion object {
        /** Invented identifiers, recognisable as synthetic (not a real ROM). */
        @JvmField val SYNTHETIC_SSM_ID: ByteArray = byteArrayOf(0x00, 0x00, 0x00)
        @JvmField val SYNTHETIC_ROM_ID: ByteArray = byteArrayOf(0x00, 0x5E, 0x5E, 0x5E, 0x5E)
        private val CAPS: ByteArray = byteArrayOf(0x00, 0x00, 0x00)

        /**
         * Invented memory map (same addresses as the product mock catalog):
         * 0x000100..0x000101 engine speed raw u16 = rpm*4 (here 2000 rpm),
         * 0x000102 coolant raw = °C+40 (here 85 °C), 0x000103 throttle raw = %*2.55 (here 0x33),
         * 0x000200..0x00020F filler bytes 0x00..0x0F.
         */
        @JvmField
        val DEFAULT_MEMORY: Map<Int, Int> = buildMap {
            put(0x000100, 8000 ushr 8)
            put(0x000101, 8000 and 0xFF)
            put(0x000102, 125)
            put(0x000103, 0x33)
            for (i in 0 until 16) put(0x000200 + i, i)
        }
    }
}
