package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.measure.SupportEvidence

/** A decoded mode 01 value. [raw] are the data bytes after `41 <pid>`. */
class Obd2Value(val pid: Int, val name: String, val value: Double, val unit: String, val raw: ByteArray) {
    override fun toString(): String = "%s = %s %s".format(name, value, unit)
}

/**
 * Outcome of one read. The cases are kept apart on purpose: a value that could not be
 * read is never reported as 0.
 */
sealed class Obd2Result<out T> {
    data class Ok<T>(val value: T) : Obd2Result<T>()

    /** Known not to be available: not in the ECU's supported bitmap, or no client decoder. */
    data class Unsupported(val reason: String) : Obd2Result<Nothing>()

    /** Nothing matching arrived in time (the ECU may be off, or silently not support it). */
    data class NoResponse(val waitedMs: Int) : Obd2Result<Nothing>()

    /** `7F <service> <nrc>`. */
    data class Negative(val service: Int, val nrc: Int) : Obd2Result<Nothing>() {
        val nrcName: String get() = Obd2Pids.nrcName(nrc)
    }

    /** A response arrived but did not have the expected shape. */
    data class DecodeError(val reason: String, val raw: ByteArray) : Obd2Result<Nothing>()

    /** The transport failed (J2534 status). */
    data class TransportError(val status: Int, val message: String) : Obd2Result<Nothing>()

    /** The read-only policy refused to send the request. */
    data class Refused(val reason: String) : Obd2Result<Nothing>()

    val valueOrNull: T? get() = (this as? Ok<T>)?.value

    /** Re-types a non-[Ok] result (all other cases carry no value). */
    @Suppress("UNCHECKED_CAST")
    internal fun <R> failure(): Obd2Result<R> {
        check(this !is Ok<*>) { "failure() on Ok" }
        return this as Obd2Result<R>
    }
}

/**
 * Read-only generic OBD-II client (SAE J1979 services 01 and 09; 03 if the policy allows).
 * Talks to one ECU through an [Obd2Transport]. Single-threaded use.
 */
class Obd2Client @JvmOverloads constructor(
    private val transport: Obd2Transport,
    private val policy: Obd2ReadOnlyPolicy = Obd2ReadOnlyPolicy(),
    /** P2 (CAN): how long to wait for a first response. */
    private val responseTimeoutMs: Int = 100,
    /** P2* : extended wait after a `7F xx 78` response-pending. */
    private val pendingTimeoutMs: Int = 5_000,
    /** Send requests to the functional id (0x7DF) instead of the physical one. */
    private val functional: Boolean = false,
) {
    private var supportedCache: Set<Int>? = null

    /** Walks the 0x00/0x20/0x40… bitmaps. Result is cached for [readPid]. */
    fun supportedPids(): Obd2Result<Set<Int>> {
        val all = sortedSetOf<Int>()
        var base = 0x00
        while (true) {
            val r = exchange(byteArrayOf(0x01, base.toByte())) { it.size >= 2 && it[0] == 0x41.toByte() && (it[1].toInt() and 0xFF) == base }
            if (r !is Obd2Result.Ok) return r.failure()
            val resp = r.value
            if (resp.size < 6) return Obd2Result.DecodeError("bitmap for PID 0x%02X needs 4 bytes".format(base), resp)
            val set = Obd2Pids.decodeBitmap(base, resp.copyOfRange(2, 6))
            all += set
            val next = base + 0x20
            if (next > 0xE0 || next !in set) break
            base = next
        }
        supportedCache = all
        return Obd2Result.Ok(all)
    }

    /** The bitmap set of the last successful [supportedPids], or null when none was read yet. */
    val supportedPidsOrNull: Set<Int>? get() = supportedCache

    /**
     * What this session knows about the ECU supporting mode 01 [pid]: the bitmap bit when a
     * bitmap was read ([SupportEvidence.ECU_DECLARED_SUPPORTED] / `ECU_DECLARED_UNSUPPORTED`),
     * otherwise [SupportEvidence.NO_EVIDENCE]. Silence or a missing client decoder never
     * counts as "unsupported" here.
     */
    fun supportEvidence(pid: Int): SupportEvidence {
        val known = supportedCache ?: return SupportEvidence.NO_EVIDENCE
        return if (pid in known) SupportEvidence.ECU_DECLARED_SUPPORTED else SupportEvidence.ECU_DECLARED_UNSUPPORTED
    }

    /** Reads one mode 01 PID from [Obd2Pids.ALL]. */
    fun readPid(pid: Int): Obd2Result<Obd2Value> {
        val def = Obd2Pids.ALL[pid] ?: return Obd2Result.Unsupported("no decoder for PID 0x%02X in this client".format(pid))
        supportedCache?.let { if (pid !in it) return Obd2Result.Unsupported("PID 0x%02X not in the ECU's supported bitmap".format(pid)) }
        val r = exchange(byteArrayOf(0x01, pid.toByte())) { it.size >= 2 && it[0] == 0x41.toByte() && (it[1].toInt() and 0xFF) == pid }
        if (r !is Obd2Result.Ok) return r.failure()
        val resp = r.value
        if (resp.size < 2 + def.length) {
            return Obd2Result.DecodeError("PID 0x%02X needs %d data bytes, got %d".format(pid, def.length, resp.size - 2), resp)
        }
        val data = resp.copyOfRange(2, 2 + def.length)
        return Obd2Result.Ok(Obd2Value(pid, def.name, def.decode(data), def.unit, data))
    }

    /** Mode 09 InfoType 02. Validates 17 VIN characters (no I/O/Q); does not check the check digit. */
    fun readVin(): Obd2Result<String> {
        val r = exchange(byteArrayOf(0x09, 0x02)) { it.size >= 2 && it[0] == 0x49.toByte() && it[1] == 0x02.toByte() }
        if (r !is Obd2Result.Ok) return r.failure()
        val resp = r.value
        if (resp.size < 3) return Obd2Result.DecodeError("VIN response too short", resp)
        // Byte 2 is the number of data items (1); some ECUs pad the VIN with leading 0x00.
        val chars = resp.copyOfRange(3, resp.size).dropWhile { it == 0.toByte() }.toByteArray()
        val vin = String(chars, Charsets.US_ASCII)
        if (vin.length != 17 || !VIN_CHARS.matches(vin)) return Obd2Result.DecodeError("not a 17-character VIN: '$vin'", resp)
        return Obd2Result.Ok(vin)
    }

    /** Mode 03 (needs a policy with allowReadDtc). Returns codes like "P0123". */
    fun readStoredDtcs(): Obd2Result<List<String>> {
        val r = exchange(byteArrayOf(0x03)) { it.isNotEmpty() && it[0] == 0x43.toByte() }
        if (r !is Obd2Result.Ok) return r.failure()
        val resp = r.value
        if (resp.size < 2) return Obd2Result.DecodeError("mode 03 response too short", resp)
        val n = resp[1].toInt() and 0xFF
        if (resp.size < 2 + n * 2) return Obd2Result.DecodeError("announced $n DTCs, got ${(resp.size - 2) / 2}", resp)
        return Obd2Result.Ok((0 until n).map { Obd2Pids.formatDtc(resp[2 + it * 2].toInt() and 0xFF, resp[3 + it * 2].toInt() and 0xFF) })
    }

    /** Sends [request] and waits for the response that [matches], handling NRC 0x78. */
    private fun exchange(request: ByteArray, matches: (ByteArray) -> Boolean): Obd2Result<ByteArray> {
        policy.checkPayload(request)?.let { return Obd2Result.Refused(it) }
        val sid = request[0]
        try {
            transport.send(request, functional)
            var deadline = System.nanoTime() + responseTimeoutMs * 1_000_000L
            var waited = responseTimeoutMs
            while (true) {
                val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                if (left <= 0) return Obd2Result.NoResponse(waited)
                val resp = transport.receive(left) ?: return Obd2Result.NoResponse(waited)
                if (resp.size >= 3 && resp[0] == 0x7F.toByte() && resp[1] == sid) {
                    val nrc = resp[2].toInt() and 0xFF
                    if (nrc == 0x78) {
                        deadline = System.nanoTime() + pendingTimeoutMs * 1_000_000L
                        waited += pendingTimeoutMs
                        continue
                    }
                    return Obd2Result.Negative(sid.toInt() and 0xFF, nrc)
                }
                if (matches(resp)) return Obd2Result.Ok(resp)
                // Unrelated response (e.g. late answer to an earlier request): skip it.
            }
        } catch (e: Obd2TransportException) {
            if (e.status == io.github.zawa356.romlogger.j2534.api.J2534Status.ERR_INVALID_MSG && policy.checkPayload(request) != null) {
                return Obd2Result.Refused(e.message ?: "refused")
            }
            return Obd2Result.TransportError(e.status, e.message ?: "transport error")
        }
    }

    private companion object {
        val VIN_CHARS = Regex("[A-HJ-NPR-Z0-9]{17}")
    }
}
