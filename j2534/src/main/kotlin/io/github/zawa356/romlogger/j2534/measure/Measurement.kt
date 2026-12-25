package io.github.zawa356.romlogger.j2534.measure

/**
 * Shared measurement contract of the J2534 sprint 2 research (Issue #50, J2-D/E/F).
 *
 * One record shape for every vehicle protocol (Subaru SSM2, generic OBD-II, later others),
 * so that a logger can treat them alike without losing where a value came from or why it
 * is missing. Research layer only: the product `:core` model and the Server wire are not
 * changed; [MissingReason.productCode] only shows how a reason would map onto the
 * product's existing missing-reason strings.
 *
 * Rules every producer follows:
 * - a value that was not read is a [Reading.Missing], never 0 and never an older value;
 * - [SupportEvidence] says what the "supported / not supported" statement rests on;
 * - [DataOrigin] and [synthetic] are never dropped on the way up.
 */

/** Vehicle protocol family a parameter is read with. */
enum class VehicleProtocol {
    SSM2_KLINE,
    OBD2_ISO15765,
    OBD2_KLINE,

    /** SAE J1850 PWM or VPW, American cars until about 2007. */
    OBD2_J1850,

    /** Manufacturer specific read services (UDS 0x22, KWP 0x21…) over ISO-TP. */
    MANUFACTURER_ISO15765,

    /** The same kind of services over K-Line (ISO 14230). */
    MANUFACTURER_KLINE,

    /** Broadcasts of heavy vehicles, listened to only. */
    J1939,
    SYNTHETIC_OTHER,
}

/** Where a parameter definition comes from. */
enum class DataOrigin {
    /** Legislated generic OBD-II (SAE J1979 / ISO 15031-5) parameter. */
    STANDARD_OBD,

    /** Manufacturer specific definition (SSM address, enhanced PID/DID…). */
    MANUFACTURER_SPECIFIC,

    /** Made-up definition that exists only for synthetic fixtures. */
    SYNTHETIC_FIXTURE,
}

/**
 * How far a parameter *definition* (identifier, length, formula, unit) can be trusted. This is
 * about the definition, not about one reading: a [Reading.Value] decoded with a [PREDICTED]
 * definition is still a guess, and must be shown as such.
 */
enum class DefinitionConfidence {
    /** Published standard (SAE J1979 / ISO 15031-5). */
    STANDARD,

    /** Compared with a reference on a real vehicle of the stated kind. */
    VEHICLE_VERIFIED,

    /** Stated by a public source for the stated vehicles; never tried by this project. */
    PUBLISHED_UNVERIFIED,

    /** Extended by us from related vehicles or partial sources; may be wrong altogether. */
    PREDICTED,

    /** Made-up definition of a synthetic fixture. */
    SYNTHETIC;

    companion object {
        /** The most a definition of [origin] can claim when nothing else is stated. */
        fun defaultFor(origin: DataOrigin): DefinitionConfidence = when (origin) {
            DataOrigin.STANDARD_OBD -> STANDARD
            DataOrigin.MANUFACTURER_SPECIFIC -> PUBLISHED_UNVERIFIED
            DataOrigin.SYNTHETIC_FIXTURE -> SYNTHETIC
        }
    }
}

/** What a statement about "the ECU supports this parameter" rests on. */
enum class SupportEvidence {
    /** The ECU said so in this session (OBD supported-PID bitmap, SSM capability bits…). */
    ECU_DECLARED_SUPPORTED,

    /** The ECU said it does not support it (bitmap bit clear, negative response "not supported"). */
    ECU_DECLARED_UNSUPPORTED,

    /** A user/vehicle definition lists it; the ECU has not confirmed it. */
    DEFINITION_ONLY,

    /** A matching positive response was seen in this session. */
    OBSERVED_RESPONSE,

    /** Nothing but silence so far: support is unknown, not "unsupported". */
    NO_EVIDENCE,
}

/**
 * Why a value is missing. Ordered from "nothing to talk to" to "answer was unusable".
 * [productCode] is the closest existing product reason string (`SsmMissingReasons`), or
 * null when the product has no equivalent today (a design gap listed in the docs).
 */
enum class MissingReason(val productCode: String?) {
    ADAPTER_ABSENT(null),
    LINK_DOWN(null),

    /** No answer in time. Alone this is NOT evidence that the parameter is unsupported. */
    TIMEOUT("ecu_no_response"),

    /** Framing/checksum/length error of the received bytes. */
    MALFORMED_FRAME("ecu_bad_response"),

    /** A well-formed answer that does not belong to the request (other id/service/address). */
    UNEXPECTED_RESPONSE("ecu_bad_response"),

    /** The exchange could not be attributed safely (stale/late frame risk); value discarded. */
    AMBIGUOUS_RESPONSE("ecu_bad_response"),

    /** ECU answered negatively (e.g. OBD/UDS NRC); see the reading's detail. */
    NEGATIVE_RESPONSE(null),

    /** The ECU declared the parameter unsupported ([SupportEvidence.ECU_DECLARED_UNSUPPORTED]). */
    NOT_SUPPORTED_BY_ECU(null),

    /** Repeated silence with a healthy link: possibly unsupported, not proven. */
    POSSIBLY_UNSUPPORTED("ecu_no_response"),

    /** No definition/decoder for this parameter on the client side. */
    NOT_DEFINED("not_in_ecu_definition"),

    /** Bytes arrived but could not be converted (length, range, reserved value). */
    DECODE_FAILED("decode_failed"),

    /** The read-only safety policy refused to send the request. */
    REFUSED_BY_POLICY(null),

    /** Not attempted in this cycle (e.g. waiting for resynchronisation). */
    NOT_ATTEMPTED(null),
}

/** Stable identity and static facts of one loggable parameter. */
data class ParameterKey(
    /** Logger-wide id, e.g. "obd.01.0C" or "ssm.0x000008". Never reused across protocols. */
    val id: String,
    val protocol: VehicleProtocol,
    val origin: DataOrigin,
    val name: String,
    val unit: String,
    /** Travels with every sample, so that an unverified definition is never shown as a confirmed one. */
    val confidence: DefinitionConfidence = DefinitionConfidence.defaultFor(origin),
)

/** Result of trying to read one parameter once. */
sealed class Reading {
    abstract val evidence: SupportEvidence

    data class Value(
        val value: Double,
        /** Raw bytes the value was decoded from (copy). */
        val raw: List<Byte>,
        override val evidence: SupportEvidence = SupportEvidence.OBSERVED_RESPONSE,
    ) : Reading()

    data class Missing(
        val reason: MissingReason,
        /** Short, safe explanation (no identifiers, no payload dumps of real vehicles). */
        val detail: String = "",
        override val evidence: SupportEvidence = SupportEvidence.NO_EVIDENCE,
    ) : Reading()
}

/** One reading of one parameter, ready to be turned into a logger record. */
data class MeasurementSample(
    val key: ParameterKey,
    val reading: Reading,
    val capturedAtMs: Long,
    /** True when the bytes came from a virtual ECU / fixture, not a vehicle. */
    val synthetic: Boolean,
) {
    val valueOrNull: Double? get() = (reading as? Reading.Value)?.value
    val missingReasonOrNull: MissingReason? get() = (reading as? Reading.Missing)?.reason
}

/**
 * A source of samples for one vehicle protocol. Implementations poll synchronously and
 * return exactly one sample per requested key, in order.
 */
interface MeasurementSource {
    val protocol: VehicleProtocol

    /** Parameters this source can try to read, with the evidence known so far. */
    fun catalog(): Map<ParameterKey, SupportEvidence>

    fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample>
}
