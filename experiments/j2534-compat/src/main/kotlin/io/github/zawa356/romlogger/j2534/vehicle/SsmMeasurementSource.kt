package io.github.zawa356.romlogger.j2534.vehicle

import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.ssm.SsmJ2534MissingReasons
import io.github.zawa356.romlogger.j2534.ssm.SsmOverJ2534

/** One SSM parameter with the static facts the SSM address type does not carry. */
class SsmMeasurementParameter(val address: SsmParameterAddress, val name: String, val unit: String) {
    val key = ParameterKey("ssm." + address.parameterId, VehicleProtocol.SSM2_KLINE, DataOrigin.MANUFACTURER_SPECIFIC, name, unit)
}

/**
 * Prototype bridge (J2-E): Subaru SSM2 over the public [SsmOverJ2534] API as a
 * [MeasurementSource], so that SSM and generic OBD-II yield the same [MeasurementSample]
 * shape. A thin adapter — it adds no request of its own; everything sent is what
 * [SsmOverJ2534.read] sends under the product SSM allowlist.
 *
 * Limits, stated rather than hidden:
 * - [SsmOverJ2534] reports missing values as product reason strings, so the mapping is
 *   coarse: a bad response is always [MissingReason.MALFORMED_FRAME], and the client's
 *   "unsupported address" heuristic (silence for one parameter only, in a single cycle)
 *   becomes plain [MissingReason.TIMEOUT] — never "declared unsupported"; whether repeated
 *   silence means "possibly unsupported" is decided by the diagnostics `SupportTracker`.
 * - Raw bytes are not exposed by that API, so [Reading.Value.raw] is empty.
 * - The capability bits of the SSM init response are not consulted: evidence is
 *   [SupportEvidence.DEFINITION_ONLY] until a value was observed.
 */
class SsmMeasurementSource(
    private val ssm: SsmOverJ2534,
    parameters: List<SsmMeasurementParameter>,
    private val synthetic: Boolean,
) : MeasurementSource {
    override val protocol: VehicleProtocol = VehicleProtocol.SSM2_KLINE

    private val byKey = parameters.associateBy { it.key }
    private val observed = mutableSetOf<ParameterKey>()

    init {
        require(byKey.size == parameters.size) { "duplicate SSM parameter id" }
    }

    private fun evidence(key: ParameterKey) =
        if (key in observed) SupportEvidence.OBSERVED_RESPONSE else SupportEvidence.DEFINITION_ONLY

    override fun catalog(): Map<ParameterKey, SupportEvidence> = byKey.keys.associateWith { evidence(it) }

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        val known = keys.filter { it in byKey }.distinct()
        val readings = HashMap<ParameterKey, Reading>()
        if (!ssm.isOpen) {
            known.forEach { readings[it] = Reading.Missing(MissingReason.LINK_DOWN, "SSM session is not open", evidence(it)) }
        } else if (known.isNotEmpty()) {
            val poll = ssm.read(known.map { byKey.getValue(it).address })
            for (key in known) {
                val v = poll.of(byKey.getValue(key).address.parameterId)
                readings[key] = when {
                    v == null -> Reading.Missing(MissingReason.NOT_ATTEMPTED, "no result returned", evidence(key))
                    v.value != null -> {
                        observed += key
                        Reading.Value(v.value, emptyList(), SupportEvidence.OBSERVED_RESPONSE)
                    }
                    else -> Reading.Missing(ssmReason(v.missingReason), v.missingReason ?: "", evidence(key))
                }
            }
        }
        return keys.map {
            val r = readings[it] ?: Reading.Missing(MissingReason.NOT_DEFINED, "not an SSM parameter of this source")
            MeasurementSample(it, r, nowMs, synthetic)
        }
    }

    private fun ssmReason(code: String?): MissingReason = when (code) {
        SsmMissingReasons.NO_RESPONSE -> MissingReason.TIMEOUT
        SsmMissingReasons.BAD_RESPONSE -> MissingReason.MALFORMED_FRAME
        SsmMissingReasons.DECODE_FAILED -> MissingReason.DECODE_FAILED
        SsmMissingReasons.NOT_DEFINED -> MissingReason.NOT_DEFINED
        // One cycle of silence is only silence; repeated-silence judgement is SupportTracker's job.
        SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS -> MissingReason.TIMEOUT
        SsmJ2534MissingReasons.NOT_READ -> MissingReason.NOT_ATTEMPTED
        // J2-A (PR #52 P1-2): the exchange could not be attributed safely.
        SsmJ2534MissingReasons.SYNC_UNCERTAIN -> MissingReason.AMBIGUOUS_RESPONSE
        // An unknown reason string must not be turned into a more specific claim.
        else -> MissingReason.AMBIGUOUS_RESPONSE
    }
}
