package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol

/** Turns the bytes of one legacy session into samples. Values are never filled in, limited or carried over. */
class LegacyMeasurementSource(
    private val reader: LegacyReader,
    parameters: List<LegacyParameter>,
    private val synthetic: Boolean,
) : MeasurementSource {
    override val protocol: VehicleProtocol = VehicleProtocol.MANUFACTURER_KLINE

    private val byKey = parameters.associateBy { it.key }
    private val evidence = byKey.keys.associateWithTo(LinkedHashMap()) { SupportEvidence.DEFINITION_ONLY }

    init {
        require(byKey.keys.map { it.id }.toSet().size == parameters.size) { "duplicate parameter id" }
    }

    override fun catalog(): Map<ParameterKey, SupportEvidence> = evidence.toMap()

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        val wanted = keys.mapNotNull { byKey[it] }.flatMap { it.addresses }.distinct()
        val bytes = if (wanted.isEmpty()) emptyMap() else reader.read(wanted)
        return keys.map { MeasurementSample(it, reading(it, bytes), nowMs, synthetic) }
    }

    private fun reading(key: ParameterKey, bytes: Map<Int, LegacyByte>): Reading {
        val p = byKey[key] ?: return Reading.Missing(MissingReason.NOT_DEFINED, "not a parameter of this source")
        var raw = 0
        for (a in p.addresses) when (val b = bytes.getValue(a)) {
            is LegacyByte.Got -> raw = (raw shl 8) or b.raw
            is LegacyByte.Lost -> {
                if (b.missing.evidence == SupportEvidence.ECU_DECLARED_UNSUPPORTED) evidence[key] = b.missing.evidence
                return b.missing.copy(evidence = evidence.getValue(key))
            }
        }
        evidence[key] = SupportEvidence.OBSERVED_RESPONSE
        if (raw and p.invalidBits != 0) {
            return Reading.Missing(MissingReason.DECODE_FAILED, "marked invalid by the unit", SupportEvidence.OBSERVED_RESPONSE)
        }
        return Reading.Value(raw * p.scale + p.offset, p.addresses.map { (bytes.getValue(it) as LegacyByte.Got).raw.toByte() })
    }
}
