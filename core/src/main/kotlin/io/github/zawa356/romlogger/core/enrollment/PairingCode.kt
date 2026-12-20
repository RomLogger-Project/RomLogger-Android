package io.github.zawa356.romlogger.core.enrollment

/**
 * Short one-time pairing code typed by the user (Server #101: 8 decimal digits, leading
 * zeros significant). The code is kept as a String end to end, never as a number.
 *
 * The code is a short-lived secret: callers must not persist it, log it, or put it into
 * a URL or an exception message. [toString] of [PairingCode] never prints the digits.
 */
class PairingCode private constructor(val digits: String) {
    override fun toString(): String = "PairingCode(****)"
    override fun equals(other: Any?): Boolean = other is PairingCode && other.digits == digits
    override fun hashCode(): Int = digits.hashCode()

    companion object {
        const val LENGTH = 8

        /**
         * Normalizes pasted / grouped input: full-width digits become ASCII, and spaces,
         * hyphens and similar separators are dropped. Returns null unless exactly [LENGTH]
         * digits remain and nothing else was typed.
         */
        fun parse(input: String): PairingCode? {
            if (input.length > 64) return null
            val sb = StringBuilder(LENGTH)
            for (ch in input) {
                when {
                    ch in '0'..'9' -> sb.append(ch)
                    ch in '０'..'９' -> sb.append('0' + (ch - '０'))
                    ch in SEPARATORS || ch.isWhitespace() -> Unit
                    else -> return null
                }
            }
            val s = sb.toString()
            return if (s.length == LENGTH) PairingCode(s) else null
        }

        private val SEPARATORS = setOf('-', '‐', '‑', '‒', '–', '—', '－', 'ー', '_', '.', '・', '/')
    }
}
