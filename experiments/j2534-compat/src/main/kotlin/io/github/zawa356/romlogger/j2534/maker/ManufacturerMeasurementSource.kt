package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist

/**
 * Manufacturer specific live data (services 0x21 / 0x22) as a [MeasurementSource]. Works on
 * any [Obd2Transport]; [transportFor] supplies one per control unit, addressed with
 * [ManufacturerEcu.canIds], and may return null when a unit cannot be reached. The transport
 * needs a [ManufacturerReadOnlyPolicy] of its own; the same policy is checked here first, so
 * a refused request never reaches the transport.
 *
 * Off by default: without [optIn] every sample is [MissingReason.REFUSED_BY_POLICY].
 *
 * Attribution. A positive answer echoes its identifier, so a late one for another identifier
 * is recognised and dropped. Two cases stay unattributable while an earlier request of the
 * last [lateAnswerWindowMs] is unanswered, and give [MissingReason.AMBIGUOUS_RESPONSE]:
 * a negative answer to the same service (it has no identifier), and a positive answer to the
 * very identifier that was asked before (it may be the older value). Answers that arrived in
 * between are read and dropped before the next request, which usually settles both.
 *
 * Refusals by the ECU that repeating cannot change (NRC 0x11/0x12/0x31 not supported, 0x33
 * security access, 0x7E/0x7F wrong session) are remembered and not requested again until
 * [resetSession]; this class never tries to lift them. Values outside the plausible range of
 * the definition are missing, not clamped.
 *
 * [synthetic] is set by whoever built the transports. Single-threaded use.
 */
class ManufacturerMeasurementSource @JvmOverloads constructor(
    val definition: ManufacturerDefinition,
    private val synthetic: Boolean,
    private val optIn: ReviewedAllowlist = ReviewedAllowlist.NONE,
    /** P2: how long to wait for a first response. */
    private val responseTimeoutMs: Int = 100,
    /** P2*: extended wait after a `7F xx 78` response-pending. */
    private val pendingTimeoutMs: Int = 5_000,
    /** Response-pending notices accepted for one request. */
    private val maxPending: Int = 3,
    private val lateAnswerWindowMs: Int = 2_000,
    private val nanoTime: () -> Long = System::nanoTime,
    private val transportFor: (ManufacturerEcu) -> Obd2Transport?,
) : MeasurementSource {

    init {
        require(synthetic || !definition.synthetic) { "a synthetic definition cannot be read from a vehicle" }
    }

    override val protocol: VehicleProtocol = VehicleProtocol.MANUFACTURER_ISO15765

    private val policy = ManufacturerReadOnlyPolicy(definition, optIn)
    private val byKey = definition.parameters.associateBy { it.key }
    private val observed = mutableSetOf<RecordRef>()

    /** Final refusals of this session: not requested again. */
    private val settled = HashMap<RecordRef, Reading.Missing>()
    private val links = HashMap<ManufacturerEcu, Link>()

    /** State of the conversation with one control unit. */
    private class Link(val transport: Obd2Transport?) {
        /** Requests without a usable answer → time until which a late one is considered possible. */
        val unanswered = HashMap<RecordRef, Long>()
        var drainBeforeNext = false

        /** The unit rejected a request with several identifiers; ask one at a time from now on. */
        var singlesOnly = false
    }

    private sealed interface Outcome {
        class Answer(val payload: ByteArray) : Outcome
        class Negative(val nrc: Int) : Outcome
        class Failed(val reason: MissingReason, val detail: String) : Outcome
    }

    /** Keys of the definition in file order. */
    val keys: List<ParameterKey> get() = definition.parameters.map { it.key }

    override fun catalog(): Map<ParameterKey, SupportEvidence> = byKey.entries.associate { (k, p) -> k to evidence(p.record) }

    /** Forgets everything learned about the ECUs (new session, other vehicle, ignition cycle). */
    fun resetSession() {
        observed.clear()
        settled.clear()
        links.clear()
    }

    private fun evidence(record: RecordRef): SupportEvidence = when {
        record in observed -> SupportEvidence.OBSERVED_RESPONSE
        else -> settled[record]?.evidence ?: SupportEvidence.DEFINITION_ONLY
    }

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        val readings = HashMap<ParameterKey, Reading>()
        val wanted = LinkedHashMap<RecordRef, MutableList<ManufacturerParameter>>()
        for (key in keys.distinct()) {
            val p = byKey[key]
            when {
                p == null -> readings[key] = Reading.Missing(MissingReason.NOT_DEFINED, "not a parameter of definition '${definition.id}'")
                p.id !in optIn.parameterIds ->
                    readings[key] = Reading.Missing(MissingReason.REFUSED_BY_POLICY, "manufacturer read without opt-in", evidence(p.record))
                p.record in settled -> readings[key] = settled.getValue(p.record)
                else -> wanted.getOrPut(p.record) { mutableListOf() } += p
            }
        }
        for ((ecu, records) in wanted.keys.groupBy { it.ecu }) {
            for (request in plan(ecu, records)) {
                for ((record, reading) in read(ecu, request)) {
                    for (p in wanted.getValue(record)) readings[p.key] = reading(p)
                }
            }
        }
        return keys.map { MeasurementSample(it, readings.getValue(it), nowMs, synthetic) }
    }

    /** Requests for [records]: together only where the definition says so and every length is known. */
    private fun plan(ecu: ManufacturerEcu, records: List<RecordRef>): List<List<RecordRef>> {
        if (ecu.maxIdentifiers <= 1 || links[ecu]?.singlesOnly == true) return records.map { listOf(it) }
        val (batchable, single) = records.partition { it.service == ReadService.DATA_ID && exactLength(it) != null }
        return batchable.chunked(ecu.maxIdentifiers) + single.map { listOf(it) }
    }

    private fun exactLength(record: RecordRef): Int? =
        definition.parameters.first { it.record == record }.decoder.let { if (it.exactLength) it.dataLength else null }

    /** One request; the result maps every record to a function that yields the reading of a field. */
    private fun read(ecu: ManufacturerEcu, records: List<RecordRef>): Map<RecordRef, (ManufacturerParameter) -> Reading> {
        fun all(reading: (RecordRef) -> Reading) = records.associateWith { r -> { _: ManufacturerParameter -> reading(r) } }

        val service = records.first().service
        val request = byteArrayOf(service.sid.toByte()) + records.flatMap { it.identifierBytes() }.toByteArray()
        policy.checkPayload(ecu, request)?.let { why -> return all { Reading.Missing(MissingReason.REFUSED_BY_POLICY, why, evidence(it)) } }
        val link = links.getOrPut(ecu) { Link(transportFor(ecu)) }
        val transport = link.transport
            ?: return all { Reading.Missing(MissingReason.NOT_ATTEMPTED, "no transport for control unit '${ecu.name}'", evidence(it)) }

        return when (val outcome = exchange(transport, link, request, records)) {
            is Outcome.Failed -> all { Reading.Missing(outcome.reason, outcome.detail, evidence(it)) }
            is Outcome.Negative ->
                if (records.size > 1 && outcome.nrc in BATCH_REJECTED) {
                    // Says nothing about the single identifiers: ask them one by one, now and later.
                    link.singlesOnly = true
                    records.map { read(ecu, listOf(it)) }.reduce { a, b -> a + b }
                } else {
                    all { negative(it, outcome.nrc) }
                }
            is Outcome.Answer -> {
                val data = split(records, outcome.payload)
                    ?: return all { Reading.Missing(MissingReason.DECODE_FAILED, "answer does not have the layout of the requested identifiers", evidence(it)) }
                observed += data.keys
                records.associateWith { r ->
                    { p: ManufacturerParameter ->
                        data[r]?.let { decode(p, it) }
                            // ISO 14229-1 lets the ECU leave out identifiers it does not support; that is a hint, not a statement.
                            ?: Reading.Missing(MissingReason.POSSIBLY_UNSUPPORTED, "left out of the answer to a combined request", evidence(r))
                    }
                }
            }
        }
    }

    private fun RecordRef.identifierBytes(): List<Byte> =
        (service.identifierBytes - 1 downTo 0).map { (identifier ushr (8 * it)).toByte() }

    private fun negative(record: RecordRef, nrc: Int): Reading.Missing {
        val text = "NRC 0x%02X %s".format(nrc, nrcName(nrc))
        val reading = when (nrc) {
            in NOT_SUPPORTED -> Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, "$text; not requested again", SupportEvidence.ECU_DECLARED_UNSUPPORTED)
            in LOCKED -> Reading.Missing(MissingReason.NEGATIVE_RESPONSE, "$text; not requested again", evidence(record))
            else -> return Reading.Missing(MissingReason.NEGATIVE_RESPONSE, text, evidence(record))
        }
        if (nrc in NOT_SUPPORTED) observed -= record
        settled[record] = reading
        return reading
    }

    private fun decode(p: ManufacturerParameter, record: ByteArray): Reading {
        if (!p.decoder.isPresent(record)) {
            // Not remembered: other fields of the same record are still worth asking for.
            return Reading.Missing(
                MissingReason.NOT_SUPPORTED_BY_ECU, "the record flags this field as not fitted", SupportEvidence.ECU_DECLARED_UNSUPPORTED,
            )
        }
        val value = p.decoder.decode(record)
            ?: return Reading.Missing(
                MissingReason.DECODE_FAILED,
                "record has ${record.size} bytes, definition says ${if (p.decoder.exactLength) "exactly" else "at least"} ${p.decoder.dataLength}",
                SupportEvidence.OBSERVED_RESPONSE,
            )
        if (value !in p.plausible) {
            return Reading.Missing(
                MissingReason.DECODE_FAILED,
                "decoded value outside the plausible range ${p.plausible.start}..${p.plausible.endInclusive} ${p.key.unit}",
                SupportEvidence.OBSERVED_RESPONSE,
            )
        }
        return Reading.Value(value, record.slice(p.decoder.byteOffset until p.decoder.byteOffset + p.decoder.byteCount))
    }

    /** Data bytes per record of a positive answer, or null when the layout does not add up. */
    private fun split(records: List<RecordRef>, payload: ByteArray): Map<RecordRef, ByteArray>? {
        val idBytes = records.first().service.identifierBytes
        if (records.size == 1) return mapOf(records.single() to payload.copyOfRange(1 + idBytes, payload.size))
        val out = HashMap<RecordRef, ByteArray>()
        var at = 1
        while (at < payload.size) {
            if (at + idBytes > payload.size) return null
            val id = identifierAt(payload, at, idBytes)
            val record = records.firstOrNull { it.identifier == id && it !in out } ?: return null
            val end = at + idBytes + (exactLength(record) ?: return null)
            if (end > payload.size) return null
            out[record] = payload.copyOfRange(at + idBytes, end)
            at = end
        }
        return out
    }

    private fun identifierAt(b: ByteArray, at: Int, count: Int): Int =
        (0 until count).fold(0) { acc, i -> (acc shl 8) or (b[at + i].toInt() and 0xFF) }

    /** Sends [request] and waits for the answer that belongs to it. */
    private fun exchange(transport: Obd2Transport, link: Link, request: ByteArray, records: List<RecordRef>): Outcome {
        val service = records.first().service
        var sent = false
        try {
            settleEarlierRequests(transport, link)
            val negativeMayBeOld = link.unanswered.keys.any { it.service == service }
            transport.send(request, functional = false)
            sent = true
            var deadline = nanoTime() + responseTimeoutMs * NANOS_PER_MS
            var waited = responseTimeoutMs
            var pending = 0
            var stray: MissingReason? = null
            while (true) {
                val left = ((deadline - nanoTime()) / NANOS_PER_MS).toInt()
                val resp = if (left <= 0) null else transport.receive(left)
                if (resp == null) {
                    remember(link, records)
                    return Outcome.Failed(stray ?: MissingReason.TIMEOUT, "no matching response within $waited ms")
                }
                val sid = if (resp.isEmpty()) -1 else resp[0].toInt() and 0xFF
                when {
                    sid == 0x7F && resp.size == 3 && (resp[1].toInt() and 0xFF) == service.sid -> {
                        val nrc = resp[2].toInt() and 0xFF
                        if (nrc == 0x78) {
                            if (++pending > maxPending) {
                                remember(link, records)
                                return Outcome.Failed(MissingReason.TIMEOUT, "still pending after $maxPending notices")
                            }
                            deadline = nanoTime() + pendingTimeoutMs * NANOS_PER_MS
                            waited += pendingTimeoutMs
                        } else if (negativeMayBeOld) {
                            link.unanswered.keys.removeAll { it.service == service }
                            link.drainBeforeNext = true
                            return Outcome.Failed(MissingReason.AMBIGUOUS_RESPONSE, "negative response after an unanswered request; not attributable")
                        } else {
                            return Outcome.Negative(nrc)
                        }
                    }
                    sid == service.positiveSid && resp.size > service.identifierBytes -> {
                        val id = identifierAt(resp, 1, service.identifierBytes)
                        val record = records.firstOrNull { it.identifier == id }
                        if (record != null) {
                            if (records.any { it in link.unanswered }) {
                                link.unanswered.keys.removeAll(records.toSet())
                                link.drainBeforeNext = true
                                return Outcome.Failed(MissingReason.AMBIGUOUS_RESPONSE, "may be the late answer to the previous request of this identifier")
                            }
                            return Outcome.Answer(resp)
                        }
                        // A late answer to an earlier request is expected and dropped; anything else is a stray.
                        if (!answered(link, service, id)) stray = stray ?: MissingReason.UNEXPECTED_RESPONSE
                    }
                    sid == -1 || sid == 0x7F && resp.size != 3 || sid == service.positiveSid -> stray = MissingReason.MALFORMED_FRAME
                    else -> stray = stray ?: MissingReason.UNEXPECTED_RESPONSE
                }
            }
        } catch (e: Obd2TransportException) {
            if (sent) remember(link, records)
            // The transport's own policy refuses with ERR_INVALID_MSG before anything is sent.
            return if (!sent && e.status == J2534Status.ERR_INVALID_MSG) Outcome.Failed(MissingReason.REFUSED_BY_POLICY, "refused by the transport")
            else Outcome.Failed(MissingReason.LINK_DOWN, "transport status 0x%02X".format(e.status))
        }
    }

    private fun remember(link: Link, records: List<RecordRef>) {
        val until = nanoTime() + lateAnswerWindowMs * NANOS_PER_MS
        records.forEach { link.unanswered[it] = until }
    }

    /** Marks the earlier request for [id] as answered; false when there was none. */
    private fun answered(link: Link, service: ReadService, id: Int): Boolean =
        link.unanswered.keys.removeAll { it.service == service && it.identifier == id }

    /** Drops what arrived since the last request and forgets requests too old to be answered. */
    private fun settleEarlierRequests(transport: Obd2Transport, link: Link) {
        if (link.unanswered.isNotEmpty() || link.drainBeforeNext) {
            link.drainBeforeNext = false
            for (i in 0 until MAX_DRAINED) {
                val old = transport.receive(DRAIN_MS) ?: break
                val service = old.firstOrNull()?.let { b -> ReadService.entries.firstOrNull { it.positiveSid == (b.toInt() and 0xFF) } }
                if (service != null && old.size > service.identifierBytes) {
                    answered(link, service, identifierAt(old, 1, service.identifierBytes))
                } else if (old.size == 3 && old[0] == 0x7F.toByte() && old[2] != 0x78.toByte()) {
                    // Attributable only when a single request of that service is open.
                    link.unanswered.keys.filter { it.service.sid == (old[1].toInt() and 0xFF) }.singleOrNull()?.let { link.unanswered.remove(it) }
                }
            }
        }
        val now = nanoTime()
        link.unanswered.values.removeAll { it - now <= 0 }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L

        /** Above 1 ms because the transports round the remaining time down. */
        const val DRAIN_MS = 3
        const val MAX_DRAINED = 32

        val NOT_SUPPORTED = setOf(0x11, 0x12, 0x31)
        val LOCKED = setOf(0x33, 0x7E, 0x7F)

        /** Answers that can mean "not several identifiers at once" (also 0x13 length, 0x14 answer too long). */
        val BATCH_REJECTED = setOf(0x11, 0x12, 0x13, 0x14, 0x31)

        fun nrcName(nrc: Int): String = when (nrc) {
            0x14 -> "responseTooLong"
            0x33 -> "securityAccessDenied"
            0x7E -> "subFunctionNotSupportedInActiveSession"
            0x7F -> "serviceNotSupportedInActiveSession"
            else -> Obd2Pids.nrcName(nrc)
        }
    }
}
