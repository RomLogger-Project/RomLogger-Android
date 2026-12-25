package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/**
 * Nissan Consult (14-pin connector, 9600 8N1) over an open [link]. One [read] is: select each
 * register, start, take one frame, stop.
 *
 * There is no checksum, so every byte we send is confirmed by its echo before the next one is
 * written. A lost 0x5A could otherwise turn the following register number into a command.
 * START is written only after the init answer and all echoes were right; after anything
 * unexpected the next read initialises again. A corrupted value byte cannot be detected.
 */
class ConsultSession(link: ByteStreamLink) : LegacyReader {
    private val line = LegacyLine(link)
    private var ready = false
    private var linkDown = false
    private val rejections = HashMap<Int, Int>()

    private class Rejected(val register: Int) : Exception()

    override fun read(addresses: List<Int>): Map<Int, LegacyByte> {
        val out = LinkedHashMap<Int, LegacyByte>()
        for (a in addresses) if (a !in ConsultAllowlist.REGISTERS) out[a] = lost(MissingReason.REFUSED_BY_POLICY, "register is not in the allowlist")
        for ((r, n) in rejections) if (r in addresses && n >= REJECTIONS_TO_BELIEVE) out[r] = rejected(n)
        var open = addresses.distinct().filter { it !in out }
        while (open.isNotEmpty()) {
            try {
                if (linkDown) throw LegacyFailure(MissingReason.LINK_DOWN, "link is closed")
                open.zip(exchange(open)).forEach { (r, v) -> out[r] = LegacyByte.Got(v); rejections.remove(r) }
                open = emptyList()
            } catch (e: Rejected) {
                // The others are asked again without it.
                ready = false
                out[e.register] = rejected(rejections.merge(e.register, 1, Int::plus)!!)
                open = open - e.register
            } catch (e: LegacyFailure) {
                ready = false
                open.forEach { out[it] = lost(e.reason, e.message!!) }
                open = emptyList()
            } catch (_: IOException) {
                linkDown = true
            }
        }
        return out
    }

    /** One rejection may be a glitch (reported on a real car); only a repeated one is believed. */
    private fun rejected(times: Int) =
        if (times < REJECTIONS_TO_BELIEVE) lost(MissingReason.NEGATIVE_RESPONSE, "register rejected once")
        else lost(MissingReason.NOT_SUPPORTED_BY_ECU, "register rejected repeatedly", SupportEvidence.ECU_DECLARED_UNSUPPORTED)

    private fun command(bytes: List<Int>) = bytesOf(bytes).let { line.write(it, ConsultAllowlist.check(it, afterSelect = false)) }

    private fun initialise() {
        repeat(INIT_ATTEMPTS) {
            // Ends a stream left over from an earlier session; an idle unit ignores or rejects it.
            command(listOf(ConsultAllowlist.STOP))
            if (!line.drain()) throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "unit does not stop sending")
            command(ConsultAllowlist.INIT)
            var answer = line.read(1)
            var zeros = 0
            while (answer == listOf(0x00) && zeros++ < 2) answer = line.read(1) // seen before the answer on a real car
            if (answer == listOf(INIT_OK) && line.isQuiet()) {
                ready = true
                return
            }
        }
        throw LegacyFailure(MissingReason.TIMEOUT, "no valid answer to the initialisation")
    }

    private fun exchange(registers: List<Int>): List<Int> {
        if (!ready || !line.isQuiet()) initialise()
        for (r in registers) {
            command(listOf(ConsultAllowlist.SELECT))
            confirm(ConsultAllowlist.SELECT xor 0xFF, "command")
            val argument = bytesOf(listOf(r))
            line.write(argument, ConsultAllowlist.check(argument, afterSelect = true))
            if (confirm(r, "register", REJECTED) == REJECTED) throw Rejected(r)
        }
        if (!line.isQuiet()) throw LegacyFailure(MissingReason.AMBIGUOUS_RESPONSE, "extra bytes after the echo")
        command(listOf(ConsultAllowlist.START))
        header(registers.size)
        val data = line.read(registers.size)
        if (data.size < registers.size) throw LegacyFailure(MissingReason.MALFORMED_FRAME, "frame cut short")
        // A lost or extra byte inside the frame shows only in where the next one starts.
        header(registers.size)
        ready = stop(registers.size)
        return data
    }

    private fun confirm(expected: Int, what: String, orElse: Int = expected): Int {
        val got = line.read(1).firstOrNull() ?: throw LegacyFailure(MissingReason.TIMEOUT, "no echo of the $what")
        if (got != expected && got != orElse) throw LegacyFailure(MissingReason.UNEXPECTED_RESPONSE, "wrong echo of the $what")
        return got
    }

    private fun header(length: Int) {
        val h = line.read(2)
        if (h.isEmpty()) throw LegacyFailure(MissingReason.TIMEOUT, "no data frame")
        if (h != listOf(FRAME, length)) throw LegacyFailure(MissingReason.MALFORMED_FRAME, "not the start of the expected frame")
    }

    /** Called with the header of a frame just read. False when the end was not seen cleanly: the next read initialises. */
    private fun stop(length: Int): Boolean {
        command(listOf(ConsultAllowlist.STOP))
        repeat(FRAMES_IN_FLIGHT) {
            if (line.read(length).size < length) return false
            when (line.read(1).firstOrNull()) {
                STOPPED, REJECTED -> return true // both occur as the acknowledgement on a real car
                FRAME -> if (line.read(1) != listOf(length)) return false
                else -> return false
            }
        }
        return false
    }

    private companion object {
        const val INIT_OK = 0x10
        const val FRAME = 0xFF
        const val STOPPED = 0xCF
        const val REJECTED = 0xFE
        const val INIT_ATTEMPTS = 2
        const val REJECTIONS_TO_BELIEVE = 2
        const val FRAMES_IN_FLIGHT = 64
    }
}
