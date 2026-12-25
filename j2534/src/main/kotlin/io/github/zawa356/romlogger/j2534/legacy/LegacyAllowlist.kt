package io.github.zawa356.romlogger.j2534.legacy

/*
 * Everything the legacy sessions may write, as explicit lists of single values. The lists are
 * the outer limit and live in code: a definition can only choose from them. Each `check`
 * returns null when the bytes may be written, otherwise the reason for refusing.
 */

/**
 * Nissan Consult. Writable: initialise the engine unit, select one listed register, start, stop.
 * Deliberately absent: 0x0A (active tests), 0xC1 (clear fault codes), 0xC9 (memory), 0xD0
 * (identity), 0xD1, other unit ids, and register 0x0A, so that the byte 0x0A is never written.
 */
object ConsultAllowlist {
    const val SELECT = 0x5A
    const val START = 0xF0
    const val STOP = 0x30

    @JvmField
    val INIT: List<Int> = listOf(0xFF, 0xFF, 0xEF)

    @JvmField
    val REGISTERS: Set<Int> = setOf(
        0x00, 0x01, 0x04, 0x05, 0x08, 0x09, 0x0B, 0x0C, 0x0D, 0x11, 0x14, 0x15, 0x16, 0x17, 0x1A, 0x1B,
    )

    /** [afterSelect] is true only when the unit has just confirmed [SELECT] and waits for a register. */
    fun check(bytes: ByteArray, afterSelect: Boolean): String? {
        val b = bytes.unsigned()
        val allowed = if (afterSelect) b.size == 1 && b[0] in REGISTERS else b == INIT || b in COMMANDS
        return if (allowed) null else "not a listed Consult read"
    }

    private val COMMANDS = listOf(listOf(SELECT), listOf(START), listOf(STOP))
}

/**
 * Mitsubishi MUT-II. One byte is one complete request and has no checksum; elsewhere in the
 * value space single bytes clear fault codes (0xCA) or drive actuators and cut injectors
 * (0xF1-0xFC). Only values that a public source tried on a car as plain reads are listed.
 */
object MutAllowlist {
    @JvmField
    val REQUESTS: Set<Int> = setOf(0x06, 0x10, 0x11, 0x13, 0x14, 0x15, 0x17, 0x1A, 0x21, 0x2F)

    fun check(bytes: ByteArray): String? =
        if (bytes.size == 1 && bytes.unsigned()[0] in REQUESTS) null else "not a listed MUT read"
}

/**
 * Suzuki SDL. The only writable frame is `13 len address… checksum`. Header 0x15 (actuators)
 * and 0x10 (identity) cannot pass.
 */
object SdlAllowlist {
    const val READ = 0x13

    @JvmField
    val ADDRESSES: Set<Int> = setOf(0x04, 0x05, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0F, 0x10, 0x11, 0x13, 0x16)

    fun check(frame: ByteArray): String? {
        val b = frame.unsigned()
        val ok = b.size > 3 && b[0] == READ && b[1] == b.size && b.sum() and 0xFF == 0 &&
            b.subList(2, b.size - 1).let { a -> a.all { it in ADDRESSES } && a.size == a.toSet().size }
        return if (ok) null else "not a listed SDL read"
    }
}

internal fun ByteArray.unsigned(): List<Int> = map { it.toInt() and 0xFF }

internal fun bytesOf(values: List<Int>): ByteArray = ByteArray(values.size) { values[it].toByte() }
