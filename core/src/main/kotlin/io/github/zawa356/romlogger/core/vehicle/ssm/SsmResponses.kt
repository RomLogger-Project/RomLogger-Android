package io.github.zawa356.romlogger.core.vehicle.ssm

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.LinkFault
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearAnswer
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearRequest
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

    /** The answer of the transmission control unit on the same line; null = not asked, or it did not answer. */
    var transmission: SsmInitResponse? = null
        private set

    fun withTransmission(tcu: SsmInitResponse?): SsmInitResponse = SsmInitResponse(ssm, rom, caps).also { it.transmission = tcu }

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
    fun parseRead(frame: SsmFrame, expectedAddressCount: Int, code: Int = SsmProtocol.RESP_READ_ADDRESSES): SsmOutcome<ByteArray> {
        if (frame.direction != SsmDirection.ECU_TO_TESTER) return failed(SsmErrorKind.BAD_DIRECTION, "not an ECU response")
        if (frame.command != code) {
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
 * - Continuous answers ([SsmRequest.continuous]): [next] waits for one more, [stopContinuous] ends them.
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

    /** Data length of the continuous answers the ECU may still be sending; null = none. */
    var continuousLength: Int? = null
        private set

    fun exchange(request: SsmRequest, expectedResponseDataLength: Int? = null): SsmOutcome<SsmFrame> {
        if (request.continuous) continuousLength = 1 + request.addressCount
        val out = request.toBytes()
        send(out)?.let { return it }
        // After an app restart or a lost adapter the ECU may still be answering an older request.
        return receive(out.size * 2 + (expectedResponseDataLength ?: 64) + SsmProtocol.FRAME_OVERHEAD) { f ->
            // A late answer of the other control unit is not the answer to this request.
            f.module != request.module || request.command == SsmProtocol.CMD_INIT && f.command == SsmProtocol.RESP_READ_ADDRESSES
        }
    }

    /**
     * Sends the fixed clear request once; it is never repeated here. Only the ECU's own confirmation counts
     * as [FaultClearAnswer.ACCEPTED]; silence or anything else leaves the result open.
     */
    fun clearFaultMemory(permit: FaultClearPermit): FaultClearAnswer {
        check(continuousLength == null) { "continuous read running" }
        if (needsDrain) drain()
        decoder.clear()
        try {
            transport.clearFaultMemory(permit)
        } catch (e: VehicleSafetyRefusedException) {
            return FaultClearAnswer.NOT_SENT
        } catch (e: Exception) {
            needsDrain = true
            return FaultClearAnswer.UNKNOWN
        }
        val r = receive(FaultClearRequest.ANSWER_WAIT_BYTES) { it.command != FaultClearRequest.RESPONSE }
        val confirmed = r is SsmOutcome.Ok && r.value.module == SsmModule.ENGINE && FaultClearRequest.isConfirmation(r.value.data())
        return if (confirmed) FaultClearAnswer.ACCEPTED else FaultClearAnswer.UNKNOWN
    }

    /**
     * Ends continuous answers. Any request does that, but the ECU does not answer the one it was
     * interrupted by: it breaks off its current answer and is quiet (owner's car, 2026-12-23, every time).
     * The start of that answer may still come about 500 ms later. So [stop] is sent, everything arriving
     * within [SETTLE_MS] is thrown away, and [QUIET_MS] of silence at the end mean success; answers that
     * go on mean that the ECU missed it. Null = quiet, otherwise the failure.
     */
    fun stopContinuous(stop: SsmRequest): SsmError? {
        val length = continuousLength ?: return null
        val error = SsmError(SsmErrorKind.UNEXPECTED_RESPONSE, "the ECU keeps answering continuously")
        repeat(STOP_ATTEMPTS) {
            send(stop.toBytes())?.let { return it.error }
            var received = 0
            val sentAt = clock.nowMs()
            var quietSince = sentAt
            var idleReads = 0
            while (received <= MAX_LEFTOVERS * (length + SsmProtocol.FRAME_OVERHEAD)) {
                val now = clock.nowMs()
                if (now - quietSince >= QUIET_MS && now - sentAt >= SETTLE_MS || idleReads > SETTLE_MS / timeouts.readSliceMs) {
                    continuousLength = null
                    decoder.clear()
                    return null
                }
                val n = try { transport.read(readBuf, timeouts.readSliceMs) } catch (e: Exception) { -1 }
                if (n < 0) return SsmError(SsmErrorKind.TRANSPORT, "transport closed", fault = LinkFault.DISCONNECTED)
                if (n == 0) idleReads++ else { received += n; quietSince = clock.nowMs(); idleReads = 0 }
            }
        }
        return error
    }

    /** One more continuous answer. Anything lost or damaged since the last one is a failure. */
    fun next(): SsmOutcome<SsmFrame> {
        val length = checkNotNull(continuousLength) { "no continuous read" }
        val r = receive(length + SsmProtocol.FRAME_OVERHEAD) { false }
        if (r !is SsmOutcome.Ok) return r
        val lost = decoder.discardedBytes
        return if (lost == 0L) r else failed(SsmErrorKind.GARBAGE, "$lost bytes lost between continuous answers")
    }

    private fun send(out: ByteArray): SsmOutcome.Failed? {
        if (needsDrain) drain()
        decoder.clear()
        try {
            val written = transport.write(out, timeouts.writeMs)
            if (written != out.size) {
                needsDrain = true
                return SsmOutcome.Failed(SsmError(SsmErrorKind.TRANSPORT, "short write: $written of ${out.size}"))
            }
        } catch (e: Exception) {
            needsDrain = true
            return SsmOutcome.Failed(SsmError(SsmErrorKind.TRANSPORT, "write failed: ${reason(e)}", fault = (e as? OpenPortException)?.fault))
        }
        return null
    }

    private fun receive(bytesOnWire: Int, leftover: (SsmFrame) -> Boolean): SsmOutcome<SsmFrame> {
        val deadline = clock.nowMs() + timeouts.responseMs + timeouts.perByteMs.toLong() * bytesOnWire
        var leftovers = 0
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
                if (leftover(frame)) {
                    if (++leftovers <= MAX_LEFTOVERS) continue
                    needsDrain = true
                    return failed(SsmErrorKind.UNEXPECTED_RESPONSE, "the ECU keeps answering an earlier request")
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

    private companion object {
        /** Answers in flight when a request ends them; more means that the ECU missed the request. */
        const val MAX_LEFTOVERS = 4
        const val STOP_ATTEMPTS = 3

        const val QUIET_MS = 200L

        /** From the stop to the next request: longer than the latest rest of an answer seen on the car (about 500 ms). */
        const val SETTLE_MS = 700L
    }

    private fun drain() {
        needsDrain = false
        repeat(16) {
            val n = try { transport.read(readBuf, timeouts.drainMs) } catch (e: Exception) { return }
            if (n <= 0) return
        }
    }
}
