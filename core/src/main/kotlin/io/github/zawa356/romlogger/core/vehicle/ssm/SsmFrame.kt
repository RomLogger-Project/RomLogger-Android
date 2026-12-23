package io.github.zawa356.romlogger.core.vehicle.ssm

enum class SsmDirection { TESTER_TO_ECU, ECU_TO_TESTER }

/**
 * One validated SSM2 frame. Instances only exist after full validation (header,
 * destination/source pair, length, checksum). Encoding is internal: the only public way
 * to obtain bytes for the ECU is [SsmRequests].
 */
class SsmFrame private constructor(
    val direction: SsmDirection,
    private val dataBytes: ByteArray,
    /** The control unit at the other end. */
    val module: SsmModule = SsmModule.ENGINE,
) {
    init {
        require(dataBytes.isNotEmpty()) { "SSM frame without data" }
        require(dataBytes.size <= SsmProtocol.MAX_DATA_LENGTH) { "SSM data too long: ${dataBytes.size}" }
    }

    val destination: Int get() = if (direction == SsmDirection.TESTER_TO_ECU) module.address else SsmProtocol.ADDR_TESTER
    val source: Int get() = if (direction == SsmDirection.TESTER_TO_ECU) SsmProtocol.ADDR_TESTER else module.address

    /** First data byte: request command or response code. */
    val command: Int get() = dataBytes[0].toInt() and 0xFF

    /** Copy of the data bytes (command/response code included). */
    fun data(): ByteArray = dataBytes.copyOf()

    internal fun toBytes(): ByteArray {
        val out = ByteArray(dataBytes.size + SsmProtocol.FRAME_OVERHEAD)
        out[0] = SsmProtocol.HEADER.toByte()
        out[1] = destination.toByte()
        out[2] = source.toByte()
        out[3] = dataBytes.size.toByte()
        dataBytes.copyInto(out, 4)
        out[out.size - 1] = SsmProtocol.checksum(out, 0, out.size - 1).toByte()
        return out
    }

    override fun equals(other: Any?): Boolean =
        other is SsmFrame && other.direction == direction && other.module == module && other.dataBytes.contentEquals(dataBytes)

    override fun hashCode(): Int = 31 * (31 * direction.hashCode() + module.hashCode()) + dataBytes.contentHashCode()

    /** Only direction, command and size: payloads may contain ECU identifiers. */
    override fun toString(): String =
        "SsmFrame(direction=$direction, command=0x%02X, dataLength=${dataBytes.size})".format(command)

    companion object {
        /** Tester -> ECU frame; refuses any command outside the read-only allowlist. */
        internal fun request(data: ByteArray, module: SsmModule = SsmModule.ENGINE): SsmFrame {
            require(data.isNotEmpty() && (data[0].toInt() and 0xFF) in SsmProtocol.ALLOWED_REQUEST_COMMANDS) {
                "SSM request command not in read-only allowlist"
            }
            return SsmFrame(SsmDirection.TESTER_TO_ECU, data.copyOf(), module)
        }

        /** ECU -> tester frame (used by test ECU emulators only). */
        internal fun response(data: ByteArray, module: SsmModule = SsmModule.ENGINE): SsmFrame = SsmFrame(SsmDirection.ECU_TO_TESTER, data.copyOf(), module)

        /**
         * Strictly parses exactly one frame occupying `bytes[offset, offset+length)`.
         * Extra or missing bytes are an error.
         */
        fun parse(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): SsmOutcome<SsmFrame> =
            when (val r = decodeAt(bytes, offset, offset + length)) {
                is Decode.Frame -> if (r.consumed == length) SsmOutcome.Ok(r.frame)
                    else failed(SsmErrorKind.LENGTH_MISMATCH, "frame length ${r.consumed} != buffer length $length")
                is Decode.NeedMore -> failed(SsmErrorKind.LENGTH_MISMATCH, "incomplete frame")
                is Decode.Invalid -> SsmOutcome.Failed(r.error)
            }

        internal sealed interface Decode {
            data class Frame(val frame: SsmFrame, val consumed: Int) : Decode
            data object NeedMore : Decode
            data class Invalid(val error: SsmError) : Decode
        }

        /** Tries to decode a frame starting at [start]; [end] is exclusive. */
        internal fun decodeAt(bytes: ByteArray, start: Int, end: Int): Decode {
            val avail = end - start
            if (avail < 1) return Decode.NeedMore
            if (bytes[start].toInt() and 0xFF != SsmProtocol.HEADER) {
                return Decode.Invalid(SsmError(SsmErrorKind.GARBAGE, "missing 0x80 header"))
            }
            if (avail < 4) {
                // Check the address pair early so garbage is rejected without waiting.
                if (avail >= 3 && directionOf(bytes[start + 1], bytes[start + 2]) == null) {
                    return Decode.Invalid(SsmError(SsmErrorKind.BAD_DIRECTION, "unknown address pair"))
                }
                return Decode.NeedMore
            }
            val (direction, module) = directionOf(bytes[start + 1], bytes[start + 2])
                ?: return Decode.Invalid(SsmError(SsmErrorKind.BAD_DIRECTION, "unknown address pair"))
            val dataLen = bytes[start + 3].toInt() and 0xFF
            if (dataLen == 0) return Decode.Invalid(SsmError(SsmErrorKind.LENGTH_MISMATCH, "zero data length"))
            val total = dataLen + SsmProtocol.FRAME_OVERHEAD
            if (avail < total) return Decode.NeedMore
            val expected = SsmProtocol.checksum(bytes, start, start + total - 1)
            val actual = bytes[start + total - 1].toInt() and 0xFF
            if (expected != actual) {
                return Decode.Invalid(SsmError(SsmErrorKind.CHECKSUM_MISMATCH, "checksum mismatch"))
            }
            val data = bytes.copyOfRange(start + 4, start + 4 + dataLen)
            return Decode.Frame(SsmFrame(direction, data, module), total)
        }

        private fun directionOf(dst: Byte, src: Byte): Pair<SsmDirection, SsmModule>? {
            val d = dst.toInt() and 0xFF
            val s = src.toInt() and 0xFF
            val module = SsmModule.entries.firstOrNull { it.address == (if (s == SsmProtocol.ADDR_TESTER) d else s) } ?: return null
            return when (SsmProtocol.ADDR_TESTER) {
                s -> SsmDirection.TESTER_TO_ECU to module
                d -> SsmDirection.ECU_TO_TESTER to module
                else -> null
            }
        }
    }
}

/**
 * Incremental frame decoder with resynchronisation: bytes that cannot start a valid
 * frame (garbage, corrupted frames) are skipped one at a time until a header that
 * yields a valid frame is found.
 */
class SsmFrameDecoder(private val maxBuffer: Int = 1024) {
    private var buf = ByteArray(256)
    private var size = 0

    /** Bytes discarded during resynchronisation since creation/[clear]. */
    var discardedBytes: Long = 0
        private set

    /** Frames rejected because of a checksum mismatch since creation/[clear]. */
    var checksumErrors: Int = 0
        private set

    /** Last structural error seen while resynchronising (diagnostics only). */
    var lastError: SsmError? = null
        private set

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length <= 0) return
        if (size + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + length))
        bytes.copyInto(buf, size, offset, offset + length)
        size += length
        if (size > maxBuffer) {
            val drop = size - maxBuffer
            discard(drop)
        }
    }

    /** Next complete frame, or null when more bytes are needed. */
    fun next(): SsmFrame? {
        while (size > 0) {
            when (val r = SsmFrame.decodeAt(buf, 0, size)) {
                is SsmFrame.Companion.Decode.Frame -> {
                    discardFront(r.consumed)
                    return r.frame
                }
                SsmFrame.Companion.Decode.NeedMore -> {
                    // A corrupted length byte could make us wait for bytes that never
                    // come. If a later header already yields a complete, checksum-valid
                    // frame, treat the partial prefix as garbage.
                    val later = findLaterFrame() ?: return null
                    lastError = SsmError(SsmErrorKind.GARBAGE, "incomplete frame superseded")
                    discard(later)
                }
                is SsmFrame.Companion.Decode.Invalid -> {
                    lastError = r.error
                    if (r.error.kind == SsmErrorKind.CHECKSUM_MISMATCH) checksumErrors++
                    discard(1)
                }
            }
        }
        return null
    }

    private fun findLaterFrame(): Int? {
        for (i in 1 until size) {
            if (buf[i].toInt() and 0xFF != SsmProtocol.HEADER) continue
            if (SsmFrame.decodeAt(buf, i, size) is SsmFrame.Companion.Decode.Frame) return i
        }
        return null
    }

    val bufferedBytes: Int get() = size

    fun clear() {
        size = 0
        discardedBytes = 0
        checksumErrors = 0
        lastError = null
    }

    private fun discard(n: Int) {
        discardedBytes += n
        discardFront(n)
    }

    private fun discardFront(n: Int) {
        buf.copyInto(buf, 0, n, size)
        size -= n
    }
}
