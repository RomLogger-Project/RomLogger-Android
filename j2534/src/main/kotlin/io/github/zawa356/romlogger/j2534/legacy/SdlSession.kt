package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/**
 * Suzuki SDL (OBD connector pin 9) over a [link] running at 7812 8N1. Request and answer are
 * `header length data… checksum`; length counts the whole frame, and the frame sums to 0 mod
 * 256. All addresses go into one request, whose echo precedes the answer on the shared line.
 */
class SdlSession(link: ByteStreamLink) : LegacyReader {
    private val line = LegacyLine(link)
    private var linkDown = false

    override fun read(addresses: List<Int>): Map<Int, LegacyByte> {
        val (allowed, refused) = addresses.distinct().partition { it in SdlAllowlist.ADDRESSES }
        val out: Map<Int, LegacyByte> = when {
            allowed.isEmpty() -> emptyMap()
            linkDown -> allowed.associateWith { lost(MissingReason.LINK_DOWN, "link is closed") }
            else -> try {
                allowed.zip(exchange(allowed).map { LegacyByte.Got(it) }).toMap()
            } catch (e: LegacyFailure) {
                allowed.associateWith { lost(e.reason, e.message!!) }
            } catch (_: IOException) {
                linkDown = true
                allowed.associateWith { lost(MissingReason.LINK_DOWN, "link is closed") }
            }
        }
        return out + refused.associateWith { lost(MissingReason.REFUSED_BY_POLICY, "address is not in the allowlist") }
    }

    private fun exchange(addresses: List<Int>): List<Int> {
        if (!line.isQuiet() && !line.drain()) throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "line is never quiet")
        val request = sdlFrame(SdlAllowlist.READ, addresses)
        line.write(bytesOf(request), SdlAllowlist.check(bytesOf(request)))
        val echo = line.read(request.size)
        if (echo.isEmpty()) throw LegacyFailure(MissingReason.TIMEOUT, "no echo")
        if (echo != request) throw LegacyFailure(MissingReason.UNEXPECTED_RESPONSE, "wrong echo")
        val answer = line.read(request.size) // one value byte per address byte
        if (answer.isEmpty()) throw LegacyFailure(MissingReason.TIMEOUT, "no answer")
        if (answer[0] != SdlAllowlist.READ) throw LegacyFailure(MissingReason.UNEXPECTED_RESPONSE, "answer to another request")
        if (answer.size != request.size || answer[1] != request.size || answer.sum() and 0xFF != 0) {
            throw LegacyFailure(MissingReason.MALFORMED_FRAME, "wrong length or checksum")
        }
        if (!line.isQuiet()) throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "extra bytes after the answer")
        return answer.subList(2, answer.size - 1)
    }
}

internal fun sdlFrame(header: Int, data: List<Int>): List<Int> {
    val body = listOf(header, data.size + 3) + data
    return body + (-body.sum() and 0xFF)
}
