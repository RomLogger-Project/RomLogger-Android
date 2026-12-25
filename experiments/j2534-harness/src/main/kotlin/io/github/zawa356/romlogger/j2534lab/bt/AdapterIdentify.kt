package io.github.zawa356.romlogger.j2534lab.bt

import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.util.concurrent.TimeUnit

/**
 * Asks an ELM327-class adapter who it is. The only bytes this ever writes are `ATI` and
 * `AT@1`, which the adapter answers itself; nothing is sent to a vehicle. `AT@2` (a device
 * identifier) is left out on purpose.
 */
object AdapterIdentify {
    val COMMANDS: List<String> = listOf("ATI", "AT@1")

    private const val PROMPT = '>'
    private const val MAX_REPLY = 256

    /** [text] is masked for the log; [complete] = the prompt arrived in time. */
    data class Reply(val command: String, val text: String, val complete: Boolean, val bytes: Int)

    data class Result(val replies: List<Reply>) {
        /** Version from an "ELM327 vX.Y" banner. A claim of the adapter, not proof of a genuine chip. */
        val elmVersion: String? =
            replies.firstNotNullOfOrNull { Regex("ELM327 v([0-9]+\\.[0-9]+[a-z]?)", RegexOption.IGNORE_CASE).find(it.text)?.groupValues?.get(1) }
        val identified: Boolean get() = elmVersion != null || replies.any { it.complete && it.text.isNotEmpty() && it.text != "?" }
    }

    /** Stops after the first command without a complete answer: a late reply would be taken for the next one. */
    fun run(link: ByteStreamLink, replyTimeoutMs: Int = 3_000): Result {
        val replies = mutableListOf<Reply>()
        for (c in COMMANDS) {
            link.write("$c\r".toByteArray(Charsets.US_ASCII))
            val r = readReply(link, c, replyTimeoutMs)
            replies += r
            if (!r.complete) break
        }
        return Result(replies)
    }

    private fun readReply(link: ByteStreamLink, command: String, timeoutMs: Int): Reply {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val raw = StringBuilder()
        val buf = ByteArray(64)
        while (raw.length < MAX_REPLY) {
            val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
            if (left <= 0) break
            val n = link.read(buf, left.toInt())
            raw.append(String(buf, 0, n, Charsets.ISO_8859_1))
            if (PROMPT in raw) break
        }
        return Reply(command, clean(raw.toString().substringBefore(PROMPT), command), PROMPT in raw, raw.length)
    }

    /** Drops the echo, joins lines, keeps printable ASCII and masks anything shaped like an address or serial number. */
    internal fun clean(raw: String, command: String): String = raw.split('\r', '\n')
        .map { line -> line.filter { it in ' '..'~' }.trim() }
        .filter { it.isNotEmpty() && !it.equals(command, ignoreCase = true) }
        .joinToString(" | ")
        .replace(Regex("[0-9A-Fa-f]{2}([:-][0-9A-Fa-f]{2}){3,}"), "#")
        .replace(Regex("[0-9A-Za-z]*[0-9]{5,}[0-9A-Za-z]*"), "#")
        .replace(Regex("\\b(?=[0-9A-Fa-f]*[0-9])[0-9A-Fa-f]{8,}\\b"), "#")
        .take(80)
}
