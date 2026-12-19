package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import java.util.ArrayDeque

/** Settable clock for tests. */
class ManualClock(var now: Long = 1_000_000L) : Clock {
    override fun nowMs(): Long = now
}

/**
 * SYNTHETIC test ECU speaking SSM2 with self-made bytes. The ROM/SSM IDs and memory
 * contents are invented for tests and are not taken from any vehicle.
 *
 * Fault injection: KKL echo, checksum corruption, silence (timeout), garbage prefix,
 * byte-by-byte delivery, truncated frames, closed link.
 */
class FakeVehicleTransport(
    private val clock: ManualClock? = null,
    var echo: Boolean = false,
) : VehicleTransport {
    val memory = HashMap<Int, Byte>()
    var ssmId = byteArrayOf(0x01, 0x02, 0x03)
    var romId = byteArrayOf(0x7A, 0x00, 0x00, 0x00, 0x01) // invented test ROM ID
    var capabilities = byteArrayOf(0x5A.toByte(), 0x00, 0x81.toByte())

    /** Responses to skip entirely (ECU silent). */
    var silentResponses = 0
    /** Responses whose checksum byte is corrupted. */
    var corruptChecksumResponses = 0
    /** Responses cut after this many bytes (null = complete). */
    var truncateNextResponseAt: Int? = null
    /** Bytes put in front of the next response. */
    var garbageBeforeNextResponse: ByteArray? = null
    /** Bytes handed out per read() call. */
    var readChunk = 512
    /** Extra response data bytes appended to the next read response (length mismatch). */
    var extraReadBytes = 0
    /** Respond to read requests with this code instead of 0xE8 (null = normal). */
    var wrongResponseCode: Int? = null
    /** Requests for which this returns true get no response. */
    var silentWhen: ((ByteArray) -> Boolean)? = null
    /** Throw on write. */
    var failWrites = false
    var closed = false
        private set

    val requests = mutableListOf<ByteArray>()
    val rejected = mutableListOf<ByteArray>()
    var idleReads = 0
        private set

    private val rx = ArrayDeque<Byte>()

    fun putMemory(address: Int, vararg bytes: Int) {
        bytes.forEachIndexed { i, b -> memory[address + i] = b.toByte() }
    }

    fun enqueueRaw(bytes: ByteArray) { bytes.forEach { rx.add(it) } }

    override fun write(bytes: ByteArray, timeoutMs: Int): Int {
        check(!closed) { "closed" }
        if (failWrites) throw java.io.IOException("simulated write failure")
        val copy = bytes.copyOf()
        requests += copy
        if (echo) enqueueRaw(copy)
        val parsed = SsmFrame.parse(copy)
        if (parsed !is SsmOutcome.Ok) { rejected += copy; return bytes.size }
        val req = parsed.value.data()
        val response: ByteArray = when (req[0].toInt() and 0xFF) {
            SsmProtocol.CMD_INIT -> byteArrayOf(SsmProtocol.RESP_INIT.toByte()) + ssmId + romId + capabilities
            SsmProtocol.CMD_READ_ADDRESSES -> {
                val n = (req.size - 2) / 3
                val out = ByteArray(1 + n + extraReadBytes)
                out[0] = (wrongResponseCode ?: SsmProtocol.RESP_READ_ADDRESSES).toByte()
                for (i in 0 until n) {
                    val a = ((req[2 + i * 3].toInt() and 0xFF) shl 16) or
                        ((req[3 + i * 3].toInt() and 0xFF) shl 8) or (req[4 + i * 3].toInt() and 0xFF)
                    out[1 + i] = memory[a] ?: 0
                }
                extraReadBytes = 0
                out
            }
            else -> { rejected += copy; return bytes.size }
        }
        if (silentResponses > 0) { silentResponses--; return bytes.size }
        if (silentWhen?.invoke(copy) == true) return bytes.size
        var frame = SsmFrame.response(response).toBytes()
        if (corruptChecksumResponses > 0) {
            corruptChecksumResponses--
            frame[frame.size - 1] = (frame[frame.size - 1] + 1).toByte()
        }
        truncateNextResponseAt?.let { frame = frame.copyOf(it); truncateNextResponseAt = null }
        garbageBeforeNextResponse?.let { enqueueRaw(it); garbageBeforeNextResponse = null }
        enqueueRaw(frame)
        return bytes.size
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        if (rx.isEmpty()) {
            idleReads++
            clock?.let { it.now += timeoutMs }
            return 0
        }
        var n = 0
        while (n < buffer.size && n < readChunk && rx.isNotEmpty()) buffer[n++] = rx.poll()
        return n
    }

    override fun close() { closed = true }
}
