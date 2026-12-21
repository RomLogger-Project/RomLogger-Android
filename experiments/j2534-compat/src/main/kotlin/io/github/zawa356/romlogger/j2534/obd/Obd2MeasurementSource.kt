package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol

/**
 * Generic OBD-II mode 01 as a [MeasurementSource] (Issue #50, J2-E): wraps one
 * [Obd2Client] and turns every read into a [MeasurementSample] with origin
 * [DataOrigin.STANDARD_OBD] and id "obd.01.XX".
 *
 * Support statements carry their basis: before [refreshSupport] succeeded every catalogue
 * entry is [SupportEvidence.NO_EVIDENCE]; afterwards the ECU's bitmap decides
 * (`ECU_DECLARED_SUPPORTED` / `ECU_DECLARED_UNSUPPORTED`). A PID the bitmap excludes is
 * not requested. Silence is reported as [MissingReason.TIMEOUT], never as "unsupported".
 *
 * [synthetic] is set by whoever built the transport: true for a virtual ECU. This class
 * cannot tell and never defaults it.
 */
class Obd2MeasurementSource(
    private val client: Obd2Client,
    private val synthetic: Boolean,
    override val protocol: VehicleProtocol = VehicleProtocol.OBD2_ISO15765,
) : MeasurementSource {

    init {
        require(protocol == VehicleProtocol.OBD2_ISO15765 || protocol == VehicleProtocol.OBD2_KLINE) { "not an OBD-II protocol: $protocol" }
    }

    /** Key of a mode 01 PID; a PID without a client decoder gets an empty unit and its hex name. */
    fun keyOf(pid: Int): ParameterKey {
        val def = Obd2Pids.ALL[pid]
        return ParameterKey(Obd2Pids.parameterId(pid), protocol, DataOrigin.STANDARD_OBD, def?.name ?: "PID 0x%02X".format(pid), def?.unit ?: "")
    }

    /** Reads the supported-PID bitmaps (0x00, 0x20, …). On failure the evidence stays as it was. */
    fun refreshSupport(): Obd2Result<Set<Int>> = client.supportedPids()

    /** Every PID this client can decode, with what the ECU has declared so far. */
    override fun catalog(): Map<ParameterKey, SupportEvidence> =
        Obd2Pids.ALL.keys.sorted().associate { keyOf(it) to client.supportEvidence(it) }

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> =
        keys.map { MeasurementSample(it, read(it), nowMs, synthetic) }

    private fun read(key: ParameterKey): Reading {
        val pid = Obd2Pids.pidOfParameterId(key.id)
        if (pid == null || key.protocol != protocol || key.origin != DataOrigin.STANDARD_OBD) {
            return Reading.Missing(MissingReason.NOT_DEFINED, "not a standard OBD mode 01 key of this source")
        }
        if (pid !in Obd2Pids.ALL) {
            // Never requested: the bitmap (if read) is the only thing known about it.
            return Reading.Missing(MissingReason.NOT_DEFINED, "no decoder for PID 0x%02X in this client".format(pid), client.supportEvidence(pid))
        }
        val declared = client.supportEvidence(pid)
        return obd2ResultToReading(client.readPid(pid), declared)
    }
}

/**
 * Minimal [Obd2Result] → [Reading] mapping of [Obd2MeasurementSource] ([declared] is the
 * bitmap evidence known before the read). Deliberately small: the richer classification
 * (link health, repeated silence, …) belongs to the diagnostics layer.
 */
internal fun obd2ResultToReading(result: Obd2Result<Obd2Value>, declared: SupportEvidence): Reading = when (result) {
    is Obd2Result.Ok -> Reading.Value(result.value.value, result.value.raw.toList(), SupportEvidence.OBSERVED_RESPONSE)
    is Obd2Result.Unsupported ->
        // readPid only returns this for a known decoder when the bitmap excludes the PID.
        if (declared == SupportEvidence.ECU_DECLARED_UNSUPPORTED) {
            Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, result.reason, SupportEvidence.ECU_DECLARED_UNSUPPORTED)
        } else {
            Reading.Missing(MissingReason.NOT_DEFINED, result.reason, declared)
        }
    // Silence proves nothing; a PID the bitmap announced stays "declared supported".
    is Obd2Result.NoResponse -> Reading.Missing(MissingReason.TIMEOUT, "no response within ${result.waitedMs} ms", declared)
    is Obd2Result.Negative -> when (result.nrc) {
        0x11, 0x12, 0x31 -> Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, "NRC 0x%02X %s".format(result.nrc, result.nrcName), SupportEvidence.ECU_DECLARED_UNSUPPORTED)
        else -> Reading.Missing(MissingReason.NEGATIVE_RESPONSE, "NRC 0x%02X %s".format(result.nrc, result.nrcName), declared)
    }
    is Obd2Result.DecodeError -> Reading.Missing(MissingReason.DECODE_FAILED, result.reason, declared)
    is Obd2Result.TransportError -> Reading.Missing(MissingReason.LINK_DOWN, "transport status 0x%02X".format(result.status), declared)
    is Obd2Result.Refused -> Reading.Missing(MissingReason.REFUSED_BY_POLICY, result.reason, declared)
}
