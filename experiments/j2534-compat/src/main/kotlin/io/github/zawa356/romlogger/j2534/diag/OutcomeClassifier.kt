package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmPollResult
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2Value
import io.github.zawa356.romlogger.j2534.ssm.SsmJ2534Poll

/** When a J2534 status was returned: the same code means different things while opening and in a session. */
enum class LinkPhase { OPENING, IN_SESSION }

/** What the ECU itself declared about one parameter in this session (e.g. OBD supported-PID bitmap). */
enum class EcuDeclaration { SUPPORTED, UNSUPPORTED, UNKNOWN }

/**
 * What an [Obd2RxProbe] saw on the receive side during one request. Lets "nothing arrived"
 * be told from "something arrived but was not the answer", which `Obd2Result.NoResponse`
 * alone cannot express.
 */
data class Obd2RxObservation(val payloads: Int, val responsePending: Int) {
    companion object { @JvmField val NONE = Obd2RxObservation(0, 0) }
}

/**
 * Counting decorator for an [Obd2Transport] (payload contents are not kept). Call [begin]
 * before a request and [observation] after it.
 */
class Obd2RxProbe(private val delegate: Obd2Transport) : Obd2Transport {
    private var payloads = 0
    private var pending = 0

    fun begin() { payloads = 0; pending = 0 }

    fun observation() = Obd2RxObservation(payloads, pending)

    override fun send(request: ByteArray, functional: Boolean) = delegate.send(request, functional)

    override fun receive(timeoutMs: Int): ByteArray? {
        val p = delegate.receive(timeoutMs) ?: return null
        payloads++
        if (p.size >= 3 && p[0] == 0x7F.toByte() && p[2] == 0x78.toByte()) pending++
        return p
    }
}

/**
 * Stateless mapping of the outcomes the research layer already produces (OBD-II client,
 * J2534 status codes, product SSM reader, SSM-over-J2534 client) onto the shared
 * measurement contract. One observation never proves "unsupported" unless the ECU said so:
 * silence maps to [MissingReason.TIMEOUT]; turning repeated silence into
 * [MissingReason.POSSIBLY_UNSUPPORTED] is [SupportTracker]'s job.
 *
 * Details are short fixed texts (no payload bytes, no identifiers).
 */
object OutcomeClassifier {

    /** NRCs by which the ECU itself says "I do not have this" (ISO 14229-1 / ISO 15031-5 numbering). */
    @JvmField val NRC_DECLARES_UNSUPPORTED: Set<Int> = setOf(0x11, 0x12, 0x31)

    // ---- J2534 status ---------------------------------------------------------------------

    /**
     * Reason for a failed J2534 call, or null for STATUS_NOERROR.
     * ERR_FAILED carries no cause; it is reported as an unusable link (adapter while
     * opening), which is the weakest statement that is still true for the caller.
     */
    @JvmStatic
    @JvmOverloads
    fun j2534Reason(status: Int, phase: LinkPhase = LinkPhase.IN_SESSION): MissingReason? = when (status) {
        J2534Status.STATUS_NOERROR -> null
        J2534Status.ERR_TIMEOUT, J2534Status.ERR_BUFFER_EMPTY -> MissingReason.TIMEOUT
        J2534Status.ERR_DEVICE_NOT_CONNECTED, J2534Status.ERR_FAILED ->
            if (phase == LinkPhase.OPENING) MissingReason.ADAPTER_ABSENT else MissingReason.LINK_DOWN
        J2534Status.ERR_INVALID_DEVICE_ID, J2534Status.ERR_DEVICE_IN_USE -> MissingReason.ADAPTER_ABSENT
        J2534Status.ERR_INVALID_CHANNEL_ID -> MissingReason.LINK_DOWN
        // The device layer answers a transmit refused by the read-only policy with ERR_INVALID_MSG.
        J2534Status.ERR_INVALID_MSG -> MissingReason.REFUSED_BY_POLICY
        // Frames were lost on the receive side: what is read next cannot be attributed safely.
        J2534Status.ERR_BUFFER_OVERFLOW -> MissingReason.AMBIGUOUS_RESPONSE
        // Everything else (not supported, invalid protocol/baud/flags/ioctl, limits…): nothing was read.
        else -> MissingReason.NOT_ATTEMPTED
    }

    @JvmStatic
    @JvmOverloads
    fun j2534Missing(status: Int, phase: LinkPhase = LinkPhase.IN_SESSION): Reading.Missing {
        val reason = requireNotNull(j2534Reason(status, phase)) { "STATUS_NOERROR is not a failure" }
        return Reading.Missing(reason, "J2534 ${J2534Status.name(status)} (${phase.name.lowercase()})")
    }

    // ---- OBD-II -----------------------------------------------------------------------------

    /** `7F <service> <nrc>`: only [NRC_DECLARES_UNSUPPORTED] is a statement about support. */
    @JvmStatic
    fun negativeResponse(nrc: Int): Reading.Missing =
        if (nrc in NRC_DECLARES_UNSUPPORTED) {
            Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, "ECU negative response 0x%02X".format(nrc), SupportEvidence.ECU_DECLARED_UNSUPPORTED)
        } else {
            Reading.Missing(MissingReason.NEGATIVE_RESPONSE, "ECU negative response 0x%02X (not a support statement)".format(nrc))
        }

    /**
     * Maps one `Obd2Client.readPid` outcome.
     *
     * @param declaration what the supported-PID bitmap said about this PID (the caller knows the set).
     * @param hasClientDecoder false when the client has no definition for the PID.
     * @param rx optional receive-side counts for the request (see [Obd2RxProbe]).
     */
    @JvmStatic
    @JvmOverloads
    fun obd2(
        result: Obd2Result<Obd2Value>,
        declaration: EcuDeclaration = EcuDeclaration.UNKNOWN,
        hasClientDecoder: Boolean = true,
        rx: Obd2RxObservation? = null,
    ): Reading {
        val known = when (declaration) {
            EcuDeclaration.SUPPORTED -> SupportEvidence.ECU_DECLARED_SUPPORTED
            EcuDeclaration.UNSUPPORTED -> SupportEvidence.ECU_DECLARED_UNSUPPORTED
            EcuDeclaration.UNKNOWN -> SupportEvidence.NO_EVIDENCE
        }
        return when (result) {
            is Obd2Result.Ok -> {
                val v = result.value
                if (v.value.isFinite()) Reading.Value(v.value, v.raw.toList(), SupportEvidence.OBSERVED_RESPONSE)
                else Reading.Missing(MissingReason.DECODE_FAILED, "decoded value is not finite", SupportEvidence.OBSERVED_RESPONSE)
            }
            // The client did not send a request. Why is decided from structured facts, not from its text.
            is Obd2Result.Unsupported -> when {
                !hasClientDecoder -> Reading.Missing(MissingReason.NOT_DEFINED, "no client definition for this parameter", known)
                declaration == EcuDeclaration.UNSUPPORTED ->
                    Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, "not in the ECU's supported bitmap", SupportEvidence.ECU_DECLARED_UNSUPPORTED)
                else -> Reading.Missing(MissingReason.NOT_ATTEMPTED, "client skipped the request; basis not known to the classifier", known)
            }
            is Obd2Result.NoResponse -> when {
                rx != null && rx.responsePending > 0 ->
                    Reading.Missing(MissingReason.NEGATIVE_RESPONSE, "response pending (0x78) without a final answer", known)
                rx != null && rx.payloads > 0 ->
                    Reading.Missing(MissingReason.UNEXPECTED_RESPONSE, "only responses that do not belong to the request arrived", known)
                else -> Reading.Missing(MissingReason.TIMEOUT, "no answer in time; not evidence of unsupported", known)
            }
            is Obd2Result.Negative -> negativeResponse(result.nrc).let {
                if (it.reason == MissingReason.NEGATIVE_RESPONSE) it.copy(evidence = known) else it
            }
            // A response with the right service/PID arrived, so the parameter exists; its data was unusable.
            is Obd2Result.DecodeError -> Reading.Missing(MissingReason.DECODE_FAILED, "matching response with unusable data", SupportEvidence.OBSERVED_RESPONSE)
            is Obd2Result.TransportError -> j2534Missing(result.status).copy(evidence = known)
            is Obd2Result.Refused -> Reading.Missing(MissingReason.REFUSED_BY_POLICY, "read-only policy refused the request", known)
        }
    }

    // ---- SSM ----------------------------------------------------------------------------------

    /**
     * Product SSM error kind → reason. LENGTH_MISMATCH covers both a broken frame and a valid
     * frame of the wrong size; it is reported as malformed (both share one product code).
     */
    @JvmStatic
    fun ssmError(kind: SsmErrorKind): MissingReason = when (kind) {
        SsmErrorKind.TIMEOUT -> MissingReason.TIMEOUT
        SsmErrorKind.TRANSPORT -> MissingReason.LINK_DOWN
        SsmErrorKind.CHECKSUM_MISMATCH, SsmErrorKind.LENGTH_MISMATCH, SsmErrorKind.GARBAGE -> MissingReason.MALFORMED_FRAME
        SsmErrorKind.BAD_DIRECTION, SsmErrorKind.UNEXPECTED_RESPONSE -> MissingReason.UNEXPECTED_RESPONSE
    }

    /**
     * A product / SSM-over-J2534 reason code → reading. The product code is coarser than the
     * contract ("ecu_no_response" = timeout or broken transport, "ecu_bad_response" = any
     * unusable answer) and is not linked to one request, so [cycleErrors] (the error kinds
     * of the same cycle) refine it only when they all agree; otherwise the weaker statement
     * is kept.
     */
    @JvmStatic
    fun ssmCode(code: String, cycleErrors: Collection<SsmErrorKind>): Reading.Missing {
        val reasons = cycleErrors.map { ssmError(it) }.toSet()
        return when (code) {
            SsmMissingReasons.NO_RESPONSE -> {
                val quiet = reasons.filter { it == MissingReason.TIMEOUT || it == MissingReason.LINK_DOWN }.toSet()
                if (quiet == setOf(MissingReason.LINK_DOWN)) Reading.Missing(MissingReason.LINK_DOWN, "transport failed during the cycle")
                else Reading.Missing(MissingReason.TIMEOUT, "no answer in time; not evidence of unsupported")
            }
            SsmMissingReasons.BAD_RESPONSE -> {
                val bad = reasons.filter { it == MissingReason.MALFORMED_FRAME || it == MissingReason.UNEXPECTED_RESPONSE }.toSet()
                when (bad.singleOrNull()) {
                    MissingReason.MALFORMED_FRAME -> Reading.Missing(MissingReason.MALFORMED_FRAME, "framing/checksum/length error")
                    MissingReason.UNEXPECTED_RESPONSE -> Reading.Missing(MissingReason.UNEXPECTED_RESPONSE, "well-formed answer that is not the expected one")
                    else -> Reading.Missing(MissingReason.AMBIGUOUS_RESPONSE, "unusable answer; kind not attributable to this request")
                }
            }
            SsmMissingReasons.DECODE_FAILED ->
                Reading.Missing(MissingReason.DECODE_FAILED, "answer arrived but could not be converted", SupportEvidence.OBSERVED_RESPONSE)
            SsmMissingReasons.NOT_DEFINED -> Reading.Missing(MissingReason.NOT_DEFINED, "not in the ECU definition")
            // Single-cycle heuristic of the SSM-over-J2534 client: recorded as silence, never as "unsupported".
            SSM_J2534_SILENT_ALONE -> Reading.Missing(MissingReason.TIMEOUT, "silent while other requests were answered; not evidence of unsupported")
            SSM_J2534_NOT_READ -> Reading.Missing(MissingReason.NOT_ATTEMPTED, "not requested after the link was lost in this cycle")
            else -> Reading.Missing(MissingReason.AMBIGUOUS_RESPONSE, "unrecognised reason code from the reader; value absent")
        }
    }

    /** One product `SsmReader.poll` cycle as samples, in [keys] order. Raw bytes are not exposed by the product reader. */
    @JvmStatic
    fun ssmProductCycle(result: SsmPollResult, keys: List<ParameterKey>, parameterIdOf: (ParameterKey) -> String, synthetic: Boolean): List<MeasurementSample> {
        val kinds = result.errors.map { it.kind }
        val values = result.values.associate { it.parameterId to it.value }
        val missing = result.missing.associate { it.parameterId to it.reason }
        return keys.map { key ->
            val id = parameterIdOf(key)
            MeasurementSample(key, ssmReading(values[id], missing[id], kinds), result.capturedAtMs, synthetic)
        }
    }

    /**
     * One `SsmOverJ2534.read` cycle as samples. That client reports errors as text; they are
     * matched leniently (unknown text refines nothing, so a changed wording only makes the
     * result less specific, never wrong).
     */
    @JvmStatic
    fun ssmJ2534Cycle(poll: SsmJ2534Poll, keys: List<ParameterKey>, parameterIdOf: (ParameterKey) -> String, synthetic: Boolean): List<MeasurementSample> {
        val kinds = poll.errors.mapNotNull { kindFromText(it) }
        return keys.map { key ->
            val v = poll.of(parameterIdOf(key))
            MeasurementSample(key, ssmReading(v?.value, v?.missingReason, kinds), poll.capturedAtMs, synthetic)
        }
    }

    private fun ssmReading(value: Double?, code: String?, kinds: List<SsmErrorKind>): Reading = when {
        value != null && value.isFinite() -> Reading.Value(value, emptyList(), SupportEvidence.OBSERVED_RESPONSE)
        value != null -> Reading.Missing(MissingReason.DECODE_FAILED, "decoded value is not finite", SupportEvidence.OBSERVED_RESPONSE)
        code != null -> ssmCode(code, kinds)
        else -> Reading.Missing(MissingReason.NOT_ATTEMPTED, "reader returned no entry for this parameter")
    }

    private fun kindFromText(error: String): SsmErrorKind? {
        val head = error.substringBefore(':').trim()
        SsmErrorKind.values().firstOrNull { it.name == head }?.let { return it }
        return when {
            "ERR_DEVICE_NOT_CONNECTED" in error || "ERR_INVALID_CHANNEL_ID" in error || error == "not open" -> SsmErrorKind.TRANSPORT
            "no response" in error -> SsmErrorKind.TIMEOUT
            else -> null
        }
    }

    /** All [keys] missing for one reason (e.g. the adapter could not be opened). */
    @JvmStatic
    fun allMissing(keys: List<ParameterKey>, missing: Reading.Missing, nowMs: Long, synthetic: Boolean): List<MeasurementSample> =
        keys.map { MeasurementSample(it, missing, nowMs, synthetic) }

    /** Reason codes of the SSM-over-J2534 client (kept as literals to stay decoupled from that file). */
    const val SSM_J2534_SILENT_ALONE = "ecu_unsupported_address"
    const val SSM_J2534_NOT_READ = "not_read_link_down"
}

/**
 * Marks values that cannot be attributed to their request. Defence in depth at the
 * classification layer only: it sends nothing, flushes nothing and does not recover
 * synchronisation (that is the transport client's job).
 *
 * Model: after a request whose answer was not consumed (timeout, unusable frame, error),
 * that answer may still arrive. Until the layer below confirms that buffered and in-flight
 * bytes are gone, a later answer that does not identify its own request (an SSM read
 * response carries no address) may be the old one, and consuming it shifts every following
 * answer by one. Such values are replaced by [MissingReason.AMBIGUOUS_RESPONSE].
 * Self-identifying answers (OBD echoes the PID) are let through.
 */
class AttributionGuard {
    var tainted: Boolean = false
        private set

    /** A request was sent and its answer was not consumed. */
    fun noteUnansweredRequest() { tainted = true }

    /** Call only when the flush is known to be effective (e.g. reconnect, or a verified drain). */
    fun noteResynchronised() { tainted = false }

    fun admit(reading: Reading, selfIdentifying: Boolean): Reading =
        if (tainted && !selfIdentifying && reading is Reading.Value) {
            Reading.Missing(MissingReason.AMBIGUOUS_RESPONSE, "answer after an unanswered request without confirmed flush; value discarded")
        } else {
            reading
        }
}
