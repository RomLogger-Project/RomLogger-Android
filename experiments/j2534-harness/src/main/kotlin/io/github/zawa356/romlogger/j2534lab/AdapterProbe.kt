package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.kline.OpenPortKLineBackend
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory

/**
 * Defence in depth for the `adapter` mode: every host→adapter write must be, byte for byte,
 * one of the writes the product [io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession]
 * makes when it identifies the adapter and opens and closes the K-line channel (parser resync,
 * identify, pin 16 read, close-all, channel open, the five fixed K-line settings the product
 * sends since the vehicle check of 2026-12-22, pass-all filter, channel close). Anything else —
 * in particular `att` (a frame towards a vehicle), any other `ats` (configuration), a second command
 * appended to an allowed one, or trailing bytes — is not written at all (zero bytes reach
 * the adapter): the write fails (-1), which the product transport treats as a disconnect,
 * so the session stops and closes.
 *
 * The whole buffer is validated, not just its first line (PR #52 review P1-1):
 * - resync: exactly `\r\n\r\n` (what `OpenPortLink.resync()` writes);
 * - a plain command: exactly one allowed ASCII line followed by one CR LF, nothing after it;
 * - a K-line setting: exactly `ats3 7 1`, `ats3 10 1`, `ats3 12 0`, `ats3 32 0` or `ats3 22 0`
 *   (P1_MAX, P3_MIN, P4_MIN, DATA_BITS, PARITY with the product's values; the product sends
 *   them without a command number). Another parameter or value is refused;
 * - the filter command `atf3 1 0 1 <seq>`: its line, CR LF, then exactly the product's
 *   2-byte pass-all payload (mask 0x00, pattern 0x00), nothing else.
 * Command numbers must be in the product's range (256..65535, `OpenPortLink.FIRST_SEQ`).
 */
class S3CommandGuardIo(private val inner: UsbBulkIo) : UsbBulkIo {
    /** Commands written, without sequence numbers (e.g. "ati", "atr 16", "ato3"). */
    val sent = mutableListOf<String>()

    /** Writes that were refused (never written), as a short printable summary. Empty in a correct run. */
    val refused = mutableListOf<String>()

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        val verb = classify(bytes)
        if (verb == null) {
            refused += describe(bytes)
            return -1
        }
        sent += verb
        return inner.bulkOut(bytes, timeoutMs)
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = inner.bulkIn(buffer, timeoutMs)

    override fun close() = inner.close()

    companion object {
        /**
         * Command lines (without CR LF), as the product encodes them:
         * ati / atr 16 / ata / ato3 512 4800 0 (ISO9141, NO_CHECKSUM) / the five fixed
         * `ats3 <id> <value>` settings (no command number) / atf3 1 0 1 (pass-all) / atc3.
         * `<seq>` is checked separately.
         */
        val ALLOWED = Regex("^(ati|atr 16 ([1-9]\\d{2,4})|ata ([1-9]\\d{2,4})|ato3 512 4800 0 ([1-9]\\d{2,4})|ats3 (?:7 1|10 1|12 0|32 0|22 0)|atf3 1 0 1 ([1-9]\\d{2,4})|atc3 ([1-9]\\d{2,4}))$")

        /** Product resync write: two bare CR LF pairs. */
        private val RESYNC = byteArrayOf(CR, LF, CR, LF)

        /** Product pass-all filter payload after the `atf3` line: mask 0x00, pattern 0x00. */
        private val PASS_ALL_PAYLOAD = byteArrayOf(0x00, 0x00)

        /** Longest allowed write ("ato3 512 4800 0 65535\r\n" is 23 bytes). */
        const val MAX_WRITE = 32

        private const val MIN_SEQ = 256
        private const val MAX_SEQ = 0xFFFF

        /**
         * The verb to record for an allowed write ("resync", "ati", "atr 16", ...), or null
         * when [b] is not exactly one product write from the S3 set. Pure; no side effects.
         */
        fun classify(b: ByteArray): String? {
            if (b.isEmpty() || b.size > MAX_WRITE) return null
            if (b.contentEquals(RESYNC)) return "resync"
            // The line ends at the first CR, which must be followed by LF.
            val cr = b.indexOf(CR)
            if (cr <= 0 || cr + 1 >= b.size || b[cr + 1] != LF) return null
            for (i in 0 until cr) if (b[i] < 0x20 || b[i] > 0x7E) return null // also rejects a lone LF
            val line = String(b, 0, cr, Charsets.US_ASCII)
            val m = ALLOWED.matchEntire(line) ?: return null
            val seqText = m.groupValues.drop(2).firstOrNull { it.isNotEmpty() }
            if (seqText != null && seqText.toInt() !in MIN_SEQ..MAX_SEQ) return null
            val suffix = b.copyOfRange(cr + 2, b.size)
            val expected = if (line.startsWith("atf3 ")) PASS_ALL_PAYLOAD else ByteArray(0)
            if (!suffix.contentEquals(expected)) return null
            return if (line.startsWith("atr 16")) "atr 16" else line.substringBefore(' ')
        }

        private fun describe(b: ByteArray): String {
            val head = b.take(24).map { if (it in 0x20..0x7E) it.toInt().toChar() else '.' }.joinToString("")
            return "${b.size}B '$head'".take(40)
        }

        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
    }
}

/**
 * The guarded `adapter` mode, independent of Android (the Activity hands in hasPermission and
 * a factory that opens the USB pipe). Sequence, stopping at the first failure but always
 * closing: PassThruOpen (identify: ati, atr 16, ata) → READ_VBATT → PassThruReadVersion →
 * PassThruConnect ISO9141 4800 NO_CHECKSUM (the product pin 16 ≤ 3000 mV guard decides
 * whether `ato3`/`ats3`/`atf3` are sent) → PassThruDisconnect (atc3, ata) → PassThruClose.
 * PassThruWriteMsgs is never called: no frame towards a vehicle.
 */
class AdapterProbe(private val hasPermission: Boolean, private val ioFactory: UsbBulkIoFactory, private val clock: Clock) {

    data class Step(val call: String, val status: Int, val detail: String = "") {
        fun toMap() = linkedMapOf("call" to call, "status" to S.name(status), "detail" to detail)
    }

    data class Result(
        val result: String,
        val steps: List<Step>,
        val firmware: String?,
        val pin16Millivolts: Int?,
        val channelOpened: Boolean,
        val closeAcks: String?,
        val closeConfirmed: Boolean,
        val sentCommands: List<String>,
        val refusedCommands: List<String>,
        val lastError: String?,
        /** Harness-side reason when opening the USB pipe failed (stage + message), else null. */
        val openFailure: String? = null,
    ) {
        fun toJson(): String = Json.write(linkedMapOf(
            "type" to "summary", "mode" to "adapter", "result" to result,
            "firmware" to firmware, "pin16_mV" to pin16Millivolts,
            "channel_opened" to channelOpened,
            "close" to closeAcks, "close_confirmed" to closeConfirmed,
            "sent" to sentCommands, "refused_by_guard" to refusedCommands,
            "write_msgs_called" to false,
            "steps" to steps.map { it.toMap() },
            "last_error" to lastError,
            "open_failure" to openFailure,
        ))
    }

    fun run(): Result {
        if (!hasPermission) {
            return Result(BLOCKED_NO_PERMISSION, emptyList(), null, null, false, null, false, emptyList(), emptyList(),
                "this app has no USB permission for 0403:cc4d; not requested (see harness.md)")
        }
        val guards = mutableListOf<S3CommandGuardIo>()
        var openFailure: String? = null
        // The backend reports only the exception class; keep the harness-side reason (which stage).
        val opening = UsbBulkIoFactory {
            val io = try { ioFactory.open() } catch (e: java.io.IOException) {
                openFailure = "${e.javaClass.simpleName}: ${e.message}"; throw e
            }
            S3CommandGuardIo(io).also { guards += it }
        }
        val backend = OpenPortKLineBackend(opening, clock)
        val api = PassThruDevice(BackendFactory { backend }, clock)
        val steps = mutableListOf<Step>()
        var firmware: String? = null
        var mv: Int? = null
        var channelOpened = false
        var stopped: String? = null

        val dev = IntArray(1)
        var st = api.passThruOpen(null, dev)
        steps += Step("PassThruOpen", st, if (st != S.STATUS_NOERROR) api.passThruGetLastError() else "")
        if (st == S.STATUS_NOERROR) {
            val out = IntArray(1)
            st = api.passThruIoctl(dev[0], J2534Ioctl.READ_VBATT, null, out)
            if (st == S.STATUS_NOERROR) mv = out[0]
            steps += Step("PassThruIoctl(READ_VBATT)", st, if (st == S.STATUS_NOERROR) "${out[0]} mV" else api.passThruGetLastError())

            val v = PassThruVersion()
            st = api.passThruReadVersion(dev[0], v)
            if (st == S.STATUS_NOERROR) firmware = v.firmwareVersion
            steps += Step("PassThruReadVersion", st, if (st == S.STATUS_NOERROR) "fw='${v.firmwareVersion}' api=${v.apiVersion}" else api.passThruGetLastError())

            val ch = IntArray(1)
            st = api.passThruConnect(dev[0], J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, 4800, ch)
            steps += Step("PassThruConnect(ISO9141,4800)", st, if (st != S.STATUS_NOERROR) api.passThruGetLastError() else "K-line channel open (no frame sent)")
            if (st == S.STATUS_NOERROR) {
                channelOpened = true
                st = api.passThruDisconnect(ch[0])
                steps += Step("PassThruDisconnect", st)
            } else {
                stopped = api.passThruGetLastError()
            }
            st = api.passThruClose(dev[0])
            steps += Step("PassThruClose", st)
        } else {
            stopped = api.passThruGetLastError()
        }
        backend.close() // idempotent; makes sure the USB pipe is released

        val report = backend.lastCloseReport
        val refused = guards.flatMap { it.refused }
        val allOk = steps.all { it.status == S.STATUS_NOERROR } && refused.isEmpty() && report?.confirmed == true
        val result = when {
            allOk -> "PASS"
            refused.isNotEmpty() -> "STOPPED_GUARD"
            else -> "STOPPED"
        }
        return Result(
            result = result, steps = steps, firmware = firmware, pin16Millivolts = mv,
            channelOpened = channelOpened, closeAcks = report?.summary(), closeConfirmed = report?.confirmed == true,
            sentCommands = guards.flatMap { it.sent }, refusedCommands = refused,
            lastError = stopped ?: backend.lastFailure,
            openFailure = openFailure,
        )
    }

    companion object {
        const val BLOCKED_NO_PERMISSION = "BLOCKED_NO_PERMISSION"
    }
}
