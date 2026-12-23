package io.github.zawa356.romlogger.core.vehicle.ssm

import io.github.zawa356.romlogger.core.vehicle.LinkFault

/**
 * SSM2 over K-Line (ISO 9141, 4800 bps 8N1) constants, written from the public packet
 * description: `0x80, destination, source, length, data..., checksum`, where the checksum
 * is the low 8 bits of the sum of all preceding bytes and `length` counts the data bytes.
 *
 * Only the read-only subset is modelled: ECU init (0xBF -> 0xFF), memory address read
 * (0xA8 -> 0xE8, answered once or continuously) and short block read (0xA0 -> 0xE0).
 * Write/reset commands are intentionally absent.
 */
object SsmProtocol {
    const val HEADER: Int = 0x80
    const val ADDR_ECU: Int = 0x10
    /** Transmission control unit on the same line (automatic cars). NOT verified on a vehicle. */
    const val ADDR_TCU: Int = 0x18
    const val ADDR_TESTER: Int = 0xF0

    const val CMD_INIT: Int = 0xBF
    const val CMD_READ_ADDRESSES: Int = 0xA8
    /** Consecutive addresses, answered once. */
    const val CMD_READ_BLOCK: Int = 0xA0
    const val RESP_INIT: Int = 0xFF
    const val RESP_READ_ADDRESSES: Int = 0xE8
    const val RESP_READ_BLOCK: Int = 0xE0

    /** 0xA8 padding byte: 0x00 = answer once. */
    const val READ_MODE_SINGLE: Int = 0x00

    /** 0xA8 padding byte: 0x01 = answer again and again until the next request. */
    const val READ_MODE_CONTINUOUS: Int = 0x01

    /** Longest block read: enough for neighbouring logger items, useless for copying a ROM. */
    const val MAX_BLOCK_LENGTH: Int = 32

    /** Request command bytes that may ever be encoded towards the ECU. */
    val ALLOWED_REQUEST_COMMANDS: Set<Int> = setOf(CMD_INIT, CMD_READ_ADDRESSES, CMD_READ_BLOCK)

    /** header + dst + src + len + checksum. */
    const val FRAME_OVERHEAD: Int = 5
    const val MAX_DATA_LENGTH: Int = 0xFF

    /** (255 data bytes - command - mode) / 3 bytes per address. */
    const val MAX_ADDRESSES_PER_REQUEST: Int = (MAX_DATA_LENGTH - 2) / 3

    /**
     * What the app asks for at most in one request. On the owner's car (2026-12-23) 43 addresses were
     * answered and 44 never, without an error; 40 also continuously, 201 answers in a row.
     */
    const val ADDRESSES_PER_REQUEST: Int = 40
    const val MAX_ADDRESS: Int = 0xFFFFFF

    /** Init response: 0xFF + SSM ID (3) + ROM ID (5) + capability bytes. */
    const val SSM_ID_LENGTH: Int = 3
    const val ROM_ID_LENGTH: Int = 5

    fun checksum(bytes: ByteArray, from: Int = 0, toExclusive: Int = bytes.size): Int {
        var sum = 0
        for (i in from until toExclusive) sum += bytes[i].toInt() and 0xFF
        return sum and 0xFF
    }
}

/** The control unit a request goes to and an answer comes from. */
enum class SsmModule(val address: Int) { ENGINE(SsmProtocol.ADDR_ECU), TRANSMISSION(SsmProtocol.ADDR_TCU) }

enum class SsmErrorKind {
    /** No complete response before the deadline. */
    TIMEOUT,
    /** Transport threw or reported a closed/broken link. */
    TRANSPORT,
    CHECKSUM_MISMATCH,
    /** Frame length/structure invalid or response size does not match the request. */
    LENGTH_MISMATCH,
    /** Frame direction is not ECU -> tester where a response was expected. */
    BAD_DIRECTION,
    /** A valid frame with a response code other than the expected one. */
    UNEXPECTED_RESPONSE,
    /** Too much unparseable input while waiting for a response. */
    GARBAGE,
}

/**
 * [partialBytes]: bytes of an incomplete response received before a [SsmErrorKind.TIMEOUT].
 * [fault]: the adapter-side reason of a [SsmErrorKind.TRANSPORT], when known.
 */
data class SsmError(val kind: SsmErrorKind, val detail: String, val partialBytes: Int? = null, val fault: LinkFault? = null)

/** Typed result; failures never carry substitute values. */
sealed interface SsmOutcome<out T> {
    data class Ok<T>(val value: T) : SsmOutcome<T>
    data class Failed(val error: SsmError) : SsmOutcome<Nothing>
}

internal fun <T> failed(kind: SsmErrorKind, detail: String, fault: LinkFault? = null): SsmOutcome<T> =
    SsmOutcome.Failed(SsmError(kind, detail, fault = fault))

internal fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
