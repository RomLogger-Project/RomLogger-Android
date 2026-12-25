package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/**
 * Mitsubishi MUT-II engine unit (OBD connector pin 7, pin 1 grounded) over a [link] running at
 * 15625 8N1. Request: one byte; answer: its echo on the shared line, then one value byte.
 *
 * The 5-baud start (address 0x00) needs control of the line level, which [ByteStreamLink] does
 * not have: the wiring does it and then calls [start]. Nothing is written until the unit's
 * start answer was seen.
 *
 * A wrong echo means that an unknown byte was on the line, and any byte is a complete request
 * here, so the session ends and writes nothing more. A new session needs a new 5-baud start.
 */
class MutSession(link: ByteStreamLink) : LegacyReader {
    private val line = LegacyLine(link)
    private var ended: String? = "session is not started"
    private var silent = 0

    /** Takes the answer to the 5-baud start. False when it was not the engine unit's. */
    fun start(): Boolean = try {
        var answer = line.read(START_ANSWER.size)
        // One stray byte before the answer is published (the end of the 5-baud pulse).
        if (answer.size == START_ANSWER.size && answer[0] != START_ANSWER[0]) answer = answer.drop(1) + line.read(1)
        val ok = answer == START_ANSWER && line.isQuiet()
        ended = if (ok) null else "no valid start answer"
        ok
    } catch (_: IOException) {
        ended = "link is closed"
        false
    }

    override fun read(addresses: List<Int>): Map<Int, LegacyByte> = addresses.distinct().associateWith { a ->
        val request = byteArrayOf(a.toByte())
        val refusal = if (a in 0..0xFF) MutAllowlist.check(request) else "not a byte"
        if (refusal != null) return@associateWith lost(MissingReason.REFUSED_BY_POLICY, refusal)
        ended?.let { return@associateWith lost(MissingReason.LINK_DOWN, it) }
        try {
            LegacyByte.Got(exchange(a, request)).also { silent = 0 }
        } catch (e: LegacyFailure) {
            if (e.reason == MissingReason.TIMEOUT && ++silent >= SILENCE_LIMIT) ended = "unit stopped answering"
            lost(e.reason, e.message!!)
        } catch (_: IOException) {
            ended = "link is closed"
            lost(MissingReason.LINK_DOWN, "link is closed")
        }
    }

    private fun exchange(expectedEcho: Int, request: ByteArray): Int {
        if (!line.isQuiet() && !line.drain()) {
            ended = "line is never quiet"
            throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "line is never quiet")
        }
        line.write(request, MutAllowlist.check(request))
        val echo = line.read(1).firstOrNull() ?: throw LegacyFailure(MissingReason.TIMEOUT, "no echo")
        if (echo != expectedEcho) {
            ended = "wrong echo"
            throw LegacyFailure(MissingReason.UNEXPECTED_RESPONSE, "wrong echo")
        }
        val value = line.read(1).firstOrNull() ?: throw LegacyFailure(MissingReason.TIMEOUT, "no value")
        if (!line.isQuiet()) throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "extra bytes after the value")
        return value
    }

    private companion object {
        val START_ANSWER = listOf(0x55, 0xEF, 0x85)
        const val SILENCE_LIMIT = 3
    }
}
