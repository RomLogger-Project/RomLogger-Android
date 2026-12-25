package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrameDecoder
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.PassThruMsg

/** Waits; virtual backends use it so that tests can run on virtual time. */
fun interface Sleeper {
    fun sleep(ms: Long)

    companion object {
        @JvmField
        val SYSTEM = Sleeper { if (it > 0) Thread.sleep(it) }
    }
}

/**
 * Manually advanced clock for virtual backends and tests: [sleep] advances time instead
 * of blocking, so timeout behaviour is deterministic.
 */
class VirtualClock @JvmOverloads constructor(start: Long = 1_000_000L) : Clock, Sleeper {
    @Volatile
    var now: Long = start
        private set

    override fun nowMs(): Long = now

    override fun sleep(ms: Long) { if (ms > 0) now += ms }

    fun advance(ms: Long) = sleep(ms)
}

/** SSM-specific K-line constants of this research layer (SSM2: ISO 9141, 4800 8N1, no init). */
object SsmKLine {
    const val BAUD = 4800

    /** ~2.08 ms per byte at 4800 bps 8N1 (10 bits). */
    const val MS_PER_BYTE_X100 = 208

    /** Wire bytes of a validated frame (header, addresses, length, data, checksum). */
    fun encode(frame: SsmFrame): ByteArray {
        val d = frame.data()
        val out = ByteArray(d.size + SsmProtocol.FRAME_OVERHEAD)
        out[0] = SsmProtocol.HEADER.toByte()
        out[1] = frame.destination.toByte()
        out[2] = frame.source.toByte()
        out[3] = d.size.toByte()
        d.copyInto(out, 4)
        out[out.size - 1] = SsmProtocol.checksum(out, 0, out.size - 1).toByte()
        return out
    }

    /** ECU -> tester frame bytes with a correct checksum (virtual ECU use). */
    fun ecuFrame(data: ByteArray): ByteArray {
        val out = ByteArray(data.size + SsmProtocol.FRAME_OVERHEAD)
        out[0] = SsmProtocol.HEADER.toByte()
        out[1] = SsmProtocol.ADDR_TESTER.toByte()
        out[2] = SsmProtocol.ADDR_ECU.toByte()
        out[3] = data.size.toByte()
        data.copyInto(out, 4)
        out[out.size - 1] = SsmProtocol.checksum(out, 0, out.size - 1).toByte()
        return out
    }
}

/**
 * Turns the received K-line byte stream into J2534 messages, one per complete, valid SSM
 * frame (product [SsmFrameDecoder]: garbage and bad-checksum frames are skipped and only
 * counted). Real J2534 drivers split ISO9141 input by inter-byte time (P1_MAX); framing by
 * SSM structure is this layer's choice because both backends deliver bytes in arbitrary
 * chunks (virtual split delivery, OpenPort bulk records).
 */
class SsmRxFramer {
    private val decoder = SsmFrameDecoder()

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) = decoder.feed(bytes, offset, length)

    fun next(): PassThruMsg? {
        val f = decoder.next() ?: return null
        return PassThruMsg(protocolId = J2534Protocol.ISO9141, data = SsmKLine.encode(f))
    }

    fun clear() = decoder.clear()

    val discardedBytes: Long get() = decoder.discardedBytes
    val checksumErrors: Int get() = decoder.checksumErrors
    val bufferedBytes: Int get() = decoder.bufferedBytes
}

/** Diagnostics of a K-line receive path; counters only, never ECU payloads. */
data class KLineRxDiagnostics(val discardedBytes: Long, val checksumErrors: Int, val bufferedBytes: Int)

internal fun SsmRxFramer.diagnostics() = KLineRxDiagnostics(discardedBytes, checksumErrors, bufferedBytes)
