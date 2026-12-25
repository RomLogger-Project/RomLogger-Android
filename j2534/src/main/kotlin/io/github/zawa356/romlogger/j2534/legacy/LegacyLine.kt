package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink

/** One raw byte of a control unit, or why there is none. */
sealed interface LegacyByte {
    data class Got(val raw: Int) : LegacyByte
    data class Lost(val missing: Reading.Missing) : LegacyByte
}

/** Reads single bytes by protocol address (register, request byte). Exactly one result per distinct address. */
interface LegacyReader {
    fun read(addresses: List<Int>): Map<Int, LegacyByte>
}

internal fun lost(reason: MissingReason, detail: String, evidence: SupportEvidence = SupportEvidence.DEFINITION_ONLY) =
    LegacyByte.Lost(Reading.Missing(reason, detail, evidence))

/** An exchange failed; carried up to the session, which decides how to continue. */
internal class LegacyFailure(val reason: MissingReason, detail: String) : Exception(detail)

/** Exact-count reads and guarded writes on a [ByteStreamLink]. */
internal class LegacyLine(private val link: ByteStreamLink) {
    /** The only way to write. [refusal] is the allowlist's answer for exactly these [bytes]. */
    fun write(bytes: ByteArray, refusal: String?) {
        check(refusal == null) { "refused before writing: $refusal" }
        link.write(bytes)
    }

    /** Up to [count] bytes; fewer when they did not all arrive within [timeoutMs]. */
    fun read(count: Int, timeoutMs: Int = REPLY_MS): List<Int> {
        val out = ArrayList<Int>(count)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (out.size < count) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) break
            val buffer = ByteArray(count - out.size)
            val n = link.read(buffer, left.toInt())
            if (n == 0) break
            out += buffer.copyOf(n).unsigned()
        }
        return out
    }

    /** Nothing arrives for [QUIET_MS]. A byte that does arrive is discarded. */
    fun isQuiet(): Boolean = link.read(ByteArray(1), QUIET_MS) == 0

    /** Discards everything until the line is quiet; false when it never is. */
    fun drain(): Boolean {
        val deadline = System.nanoTime() + DRAIN_LIMIT_MS * 1_000_000L
        val buffer = ByteArray(64)
        while (System.nanoTime() < deadline) if (link.read(buffer, DRAIN_QUIET_MS) == 0) return true
        return false
    }

    companion object {
        // Our choices, to be tuned on a real adapter; no source states limits.
        const val REPLY_MS = 500
        const val QUIET_MS = 20
        const val DRAIN_QUIET_MS = 100
        const val DRAIN_LIMIT_MS = 1000
    }
}
