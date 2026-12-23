package io.github.zawa356.romlogger.core.vehicle.ssm

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.LinkFault
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortException

/**
 * Parsed 0xFF init response. [romId] identifies the ECU/vehicle calibration: do not log
 * it, put it in CI output or send it anywhere without the user's consent. [toString]
 * redacts it.
 */
class SsmInitResponse(ssmId: ByteArray, romId: ByteArray, capabilities: ByteArray) {
    private val ssm = ssmId.copyOf()
    private val rom = romId.copyOf()
    private val caps = capabilities.copyOf()

    val ssmId: ByteArray get() = ssm.copyOf()
    val romId: ByteArray get() = rom.copyOf()

    /** Capability bit field, kept raw (to be matched against definition ecubyte/ecubit). */
    val capabilities: ByteArray get() = caps.copyOf()

    fun romIdHex(): String = rom.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    /** True if bit [bit] (0 = LSB) of capability byte [byteIndex] is set; null if absent. */
    fun capabilityBit(byteIndex: Int, bit: Int): Boolean? {
        require(bit in 0..7) { "bit out of range" }
        if (byteIndex !in caps.indices) return null
        return (caps[byteIndex].toInt() shr bit) and 1 == 1
    }

    override fun toString(): String = "SsmInitResponse(romId=<redacted>, capabilityBytes=${caps.size})"
}

object SsmResponses {
    fun parseInit(frame: SsmFrame): SsmOutcome<SsmInitResponse> {
        if (frame.direction != SsmDirection.ECU_TO_TESTER) return failed(SsmErrorKind.BAD_DIRECTION, "not an ECU response")
        if (frame.command != SsmProtocol.RESP_INIT) {
            return failed(SsmErrorKind.UNEXPECTED_RESPONSE, "not an init response")
        }
        val d = frame.data()
        val min = 1 + SsmProtocol.SSM_ID_LENGTH + SsmProtocol.ROM_ID_LENGTH
        if (d.size < min) return failed(SsmErrorKind.LENGTH_MISMATCH, "init response too short: ${d.size} < $min")
        val romStart = 1 + SsmProtocol.SSM_ID_LENGTH
        val capStart = romStart + SsmProtocol.ROM_ID_LENGTH
        return SsmOutcome.Ok(
            SsmInitResponse(d.copyOfRange(1, romStart), d.copyOfRange(romStart, capStart), d.copyOfRange(capStart, d.size))
        )
    }

    /** Returns one byte per requested address, in request order. */
    fun parseRead(frame: SsmFrame, expectedAddressCount: Int): SsmOutcome<ByteArray> {
        if (frame.direction != SsmDirection.ECU_TO_TESTER) return failed(SsmErrorKind.BAD_DIRECTION, "not an ECU response")
        if (frame.command != SsmProtocol.RESP_READ_ADDRESSES) {
            return failed(SsmErrorKind.UNEXPECTED_RESPONSE, "not an address read response")
        }
        val d = frame.data()
        if (d.size - 1 != expectedAddressCount) {
            return failed(SsmErrorKind.LENGTH_MISMATCH, "read response has ${d.size - 1} bytes, expected $expectedAddressCount")
        }
        return SsmOutcome.Ok(d.copyOfRange(1, d.size))
    }
}

/**
 * Timeouts in milliseconds. The response deadline is [responseMs] plus [perByteMs] for
 * every byte of request, echo and expected response (K-Line runs at 4800 bps, ~2 ms/byte).
 */
data class SsmTimeouts(
    val writeMs: Int = 300,
    val responseMs: Int = 500,
    val perByteMs: Int = 3,
    val readSliceMs: Int = 50,
    val drainMs: Int = 20,
) {
    init {
        require(writeMs > 0 && responseMs > 0 && perByteMs >= 0 && readSliceMs > 0 && drainMs >= 0) { "invalid timeouts" }
    }
}

/**
 * Sends one allowlisted [SsmRequest] and waits for the matching ECU response.
 *
 * - Echo removal: tester -> ECU frames on the receive side (KKL half-duplex echo) are skipped.
 * - Resynchronisation: garbage/corrupted bytes are skipped by [SsmFrameDecoder].
 * - After a failed exchange, stale input is drained before the next request so a late
 *   answer is not attributed to the next request.
 */
class SsmExchanger(
    private val transport: VehicleTransport,
    private val clock: Clock,
    private val timeouts: SsmTimeouts = SsmTimeouts(),
) {
    private val decoder = SsmFrameDecoder()
    private val readBuf = ByteArray(512)
    private var needsDrain = false

    /** Echo frames skipped since creation (diagnostics). */
    var echoFramesSkipped: Long = 0
        private set

    fun exchange(request: SsmRequest, expectedResponseDataLength: Int? = null): SsmOutcome<SsmFrame> {
        val out = request.toBytes()
        if (needsDrain) drain()
        decoder.clear()
        try {
            val written = transport.write(out, timeouts.writeMs)
            if (written != out.size) {
                needsDrain = true
                return failed(SsmErrorKind.TRANSPORT, "short write: $written of ${out.size}")
            }
        } catch (e: Exception) {
            needsDrain = true
            return failed(SsmErrorKind.TRANSPORT, "write failed: ${reason(e)}", (e as? OpenPortException)?.fault)
        }
        val expectedBytes = (expectedResponseDataLength ?: 64) + SsmProtocol.FRAME_OVERHEAD
        val deadline = clock.nowMs() + timeouts.responseMs + timeouts.perByteMs.toLong() * (out.size * 2 + expectedBytes)
        // Upper bound on loop iterations even if the clock does not advance.
        var idleReads = 0
        val maxIdleReads = (deadline - clock.nowMs()) / timeouts.readSliceMs + 2
        while (true) {
            while (true) {
                val frame = decoder.next() ?: break
                if (frame.direction == SsmDirection.TESTER_TO_ECU) {
                    echoFramesSkipped++
                    continue
                }
                needsDrain = false
                return SsmOutcome.Ok(frame)
            }
            val remaining = deadline - clock.nowMs()
            if (remaining <= 0 || idleReads >= maxIdleReads) break
            val n = try {
                transport.read(readBuf, minOf(remaining, timeouts.readSliceMs.toLong()).toInt())
            } catch (e: Exception) {
                needsDrain = true
                return failed(SsmErrorKind.TRANSPORT, "read failed: ${reason(e)}", (e as? OpenPortException)?.fault)
            }
            if (n < 0) {
                needsDrain = true
                return failed(SsmErrorKind.TRANSPORT, "transport closed", LinkFault.DISCONNECTED)
            }
            if (n == 0) idleReads++ else decoder.feed(readBuf, 0, n)
        }
        needsDrain = true
        val err = decoder.lastError
        return when {
            decoder.checksumErrors > 0 -> failed(SsmErrorKind.CHECKSUM_MISMATCH,
                "no valid response; ${decoder.checksumErrors} frame(s) with bad checksum")
            decoder.discardedBytes > 0 && err != null -> failed(SsmErrorKind.GARBAGE,
                "no valid response; ${decoder.discardedBytes} bytes discarded (${err.detail})")
            else -> SsmOutcome.Failed(SsmError(SsmErrorKind.TIMEOUT,
                "no response before deadline (${decoder.bufferedBytes} partial bytes)", decoder.bufferedBytes))
        }
    }

    /** An [OpenPortException] names the adapter command only (no ECU data); other messages may hold device paths. */
    private fun reason(e: Exception) = e.javaClass.simpleName + if (e is OpenPortException) " (${e.message})" else ""

    private fun drain() {
        needsDrain = false
        repeat(16) {
            val n = try { transport.read(readBuf, timeouts.drainMs) } catch (e: Exception) { return }
            if (n <= 0) return
        }
    }
}
