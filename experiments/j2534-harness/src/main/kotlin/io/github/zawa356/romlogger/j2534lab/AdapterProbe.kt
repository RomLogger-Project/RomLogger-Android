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
 * Defence in depth for the `adapter` mode: every host→adapter write must be one of the
 * commands already verified on the bench in S3 (parser resync = bare CR LF pairs, identify,
 * pin 16 read, channel open with pass-all filter, channel close, close-all). Anything else — in particular `att` (a frame
 * towards a vehicle) or `ats` (configuration) — is not written: the write fails (-1), which
 * the product transport treats as a disconnect, so the session stops and closes.
 *
 * The OpenPort transport writes exactly one command per bulkOut; the ASCII line is the part
 * before the first CR LF (atf3 carries 2 binary mask/pattern bytes after it).
 */
class S3CommandGuardIo(private val inner: UsbBulkIo) : UsbBulkIo {
    /** Commands written, without sequence numbers (e.g. "ati", "atr 16", "ato3"). */
    val sent = mutableListOf<String>()

    /** Lines that were refused (never written). Empty in a correct run. */
    val refused = mutableListOf<String>()

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (isResync(bytes)) {
            sent += "resync"
            return inner.bulkOut(bytes, timeoutMs)
        }
        val line = asciiLine(bytes)
        if (line == null || !ALLOWED.matches(line)) {
            refused += (line ?: "<binary ${bytes.size} bytes>").take(32)
            return -1
        }
        sent += verb(line)
        return inner.bulkOut(bytes, timeoutMs)
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = inner.bulkIn(buffer, timeoutMs)

    override fun close() = inner.close()

    companion object {
        /** S3-verified set: ati / atr 16 / ata / ato3 (ISO9141 4800) / atf3 pass-all / atc3. */
        val ALLOWED = Regex("^(ati|atr 16 \\d+|ata \\d+|ato3 \\d+ 4800 0 \\d+|atf3 1 0 1 \\d+|atc3 \\d+)$")

        /** The product identify step first writes only CR LF pairs to end a half-parsed line. */
        private fun isResync(b: ByteArray): Boolean =
            b.isNotEmpty() && b.size <= 8 && b.size % 2 == 0 &&
                b.indices.all { b[it] == (if (it % 2 == 0) '\r' else '\n').code.toByte() }

        private fun asciiLine(b: ByteArray): String? {
            var end = -1
            for (i in 0 until b.size - 1) if (b[i] == '\r'.code.toByte() && b[i + 1] == '\n'.code.toByte()) { end = i; break }
            if (end <= 0 || end > 64) return null
            for (i in 0 until end) if (b[i] < 0x20 || b[i] > 0x7E) return null
            return String(b, 0, end, Charsets.US_ASCII)
        }

        private fun verb(line: String): String = when {
            line.startsWith("atr 16") -> "atr 16"
            else -> line.substringBefore(' ')
        }
    }
}

/**
 * The guarded `adapter` mode, independent of Android (the Activity hands in hasPermission and
 * a factory that opens the USB pipe). Sequence, stopping at the first failure but always
 * closing: PassThruOpen (identify: ati, atr 16, ata) → READ_VBATT → PassThruReadVersion →
 * PassThruConnect ISO9141 4800 NO_CHECKSUM (the product pin 16 ≤ 3000 mV guard decides
 * whether `ato3`/`atf3` are sent) → PassThruDisconnect (atc3, ata) → PassThruClose.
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
        ))
    }

    fun run(): Result {
        if (!hasPermission) {
            return Result(BLOCKED_NO_PERMISSION, emptyList(), null, null, false, null, false, emptyList(), emptyList(),
                "this app has no USB permission for 0403:cc4d; not requested (see harness.md)")
        }
        val guards = mutableListOf<S3CommandGuardIo>()
        val backend = OpenPortKLineBackend(UsbBulkIoFactory { S3CommandGuardIo(ioFactory.open()).also { guards += it } }, clock)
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
        )
    }

    companion object {
        const val BLOCKED_NO_PERMISSION = "BLOCKED_NO_PERMISSION"
    }
}
