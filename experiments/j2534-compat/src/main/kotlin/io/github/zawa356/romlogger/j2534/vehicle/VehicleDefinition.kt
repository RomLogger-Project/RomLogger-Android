package io.github.zawa356.romlogger.j2534.vehicle

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids

/**
 * Minimal contract for maker/model parameter definitions (Issue #50, J2-E). Data only: a
 * definition describes what could be read and how to convert it; it never sends anything.
 * Whether a parameter may be requested at all is decided by [VehicleDefinitions.sendRefusal]
 * and, on the wire, by the protocol's read-only transmit policy — both must agree.
 *
 * Nothing here describes a real vehicle. Real maker/model definitions need their own
 * sourced, licence-checked and safety-reviewed data (docs/research/j2534-compat/extending.md).
 */

/** What a definition expects the "is it supported" statement to rest on at run time. */
enum class SupportBasis {
    /** OBD-II supported-PID bitmap (mode 01 PID 0x00/0x20/…). */
    ECU_BITMAP,

    /** Protocol specific capability bits of the ECU (e.g. the SSM init response). */
    ECU_CAPABILITY_BITS,

    /** Only the definition says so; the ECU cannot be asked. */
    DEFINITION_ONLY,
}

/** How raw bytes become a value. A reference, so that definitions stay plain data. */
sealed interface DecoderRef {
    /** Number of data bytes the decoder consumes; -1 when the reference does not resolve. */
    val dataLength: Int

    /** The standard mode 01 decoder of [pid] in [Obd2Pids.ALL]. */
    data class StandardObdPid(val pid: Int) : DecoderRef {
        override val dataLength: Int get() = Obd2Pids.ALL[pid]?.length ?: -1
    }

    /** Big-endian integer of [dataLength] bytes (1..4), then `raw * scale + offset`. */
    data class Linear(
        override val dataLength: Int,
        val scale: Double,
        val offset: Double = 0.0,
        val signed: Boolean = false,
    ) : DecoderRef {
        /** Null when [bytes] has the wrong length (a short answer is never padded). */
        fun decode(bytes: ByteArray): Double? {
            if (dataLength !in 1..4 || bytes.size != dataLength) return null
            var raw = 0L
            for (b in bytes) raw = (raw shl 8) or (b.toLong() and 0xFF)
            if (signed && raw and (1L shl (dataLength * 8 - 1)) != 0L) raw -= 1L shl (dataLength * 8)
            return raw * scale + offset
        }
    }
}

/** One loggable parameter of a definition. */
data class ParameterDefinition(
    /** Logger-wide id ("obd.01.0C", "ssm.rpm", …); unique within a definition. */
    val id: String,
    val protocol: VehicleProtocol,
    val origin: DataOrigin,
    /** Protocol level identifier: OBD PID, DID or memory address. */
    val address: Long,
    val name: String,
    val unit: String,
    /** Number of data bytes of one answer. */
    val dataLength: Int,
    val decoder: DecoderRef,
    val supportBasis: SupportBasis,
    /** Where the definition comes from (document, version, licence). Required unless standard OBD. */
    val source: String = "",
    val confidence: DefinitionConfidence = DefinitionConfidence.defaultFor(origin),
) {
    fun key(): ParameterKey = ParameterKey(id, protocol, origin, name, unit, confidence)

    /** Evidence before anything was exchanged with the ECU. */
    fun initialEvidence(): SupportEvidence =
        if (supportBasis == SupportBasis.DEFINITION_ONLY) SupportEvidence.DEFINITION_ONLY else SupportEvidence.NO_EVIDENCE
}

/** A named set of parameters for one maker/model/ECU family. */
data class VehicleDefinition(
    val name: String,
    /** True when this definition exists only for synthetic fixtures. */
    val synthetic: Boolean,
    val parameters: List<ParameterDefinition>,
)

/**
 * Manufacturer specific parameter ids that passed a human safety + licence review.
 * Empty by default: without a review nothing manufacturer specific is sendable.
 */
class ReviewedAllowlist(val parameterIds: Set<String>, val reviewReference: String) {
    init {
        require(parameterIds.isEmpty() || reviewReference.isNotBlank()) { "an allowlist entry needs a review reference" }
    }

    companion object {
        val NONE = ReviewedAllowlist(emptySet(), "")
    }
}

object VehicleDefinitions {
    private val ID = Regex("[a-z0-9]+(\\.[A-Za-z0-9_]+)+")

    /** The generic OBD-II mode 01 catalogue as a definition (all entries standard, bitmap based). */
    fun standardObd(protocol: VehicleProtocol = VehicleProtocol.OBD2_ISO15765): VehicleDefinition = VehicleDefinition(
        name = "Generic OBD-II mode 01 (SAE J1979 / ISO 15031-5)",
        synthetic = false,
        parameters = Obd2Pids.ALL.values.sortedBy { it.pid }.map {
            ParameterDefinition(
                it.parameterId, protocol, DataOrigin.STANDARD_OBD, it.pid.toLong(), it.name, it.unit, it.length,
                DecoderRef.StandardObdPid(it.pid), SupportBasis.ECU_BITMAP,
            )
        },
    )

    /** Returns every contract violation of [def]; empty means valid. */
    fun validate(def: VehicleDefinition): List<String> {
        val errors = mutableListOf<String>()
        if (def.name.isBlank()) errors += "definition name is blank"
        if (def.parameters.isEmpty()) errors += "definition has no parameters"
        def.parameters.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach { errors += "duplicate parameter id '$it'" }
        def.parameters.groupBy { it.protocol to it.address }.filterValues { it.size > 1 }.keys.forEach {
            errors += "duplicate address 0x%X for %s".format(it.second, it.first)
        }
        for (p in def.parameters) {
            fun err(msg: String) { errors += "${p.id}: $msg" }
            if (!ID.matches(p.id)) err("id must look like 'prefix.name'")
            if (p.name.isBlank()) err("name is blank")
            if (p.unit.isBlank()) err("unit is blank (write the unit, e.g. 'ratio' or 'count' for plain numbers)")
            if (p.address < 0) err("address is negative")
            if (p.dataLength !in 1..8) err("data length ${p.dataLength} outside 1..8")
            if (p.decoder.dataLength != p.dataLength) err("decoder consumes ${p.decoder.dataLength} bytes but data length is ${p.dataLength}")
            val d = p.decoder
            if (d is DecoderRef.Linear) {
                if (d.dataLength !in 1..4) err("linear decoder handles 1..4 bytes")
                if (!d.scale.isFinite() || d.scale == 0.0 || !d.offset.isFinite()) err("linear decoder needs a finite non-zero scale and a finite offset")
            }
            val obdProtocol = p.protocol == VehicleProtocol.OBD2_ISO15765 || p.protocol == VehicleProtocol.OBD2_KLINE
            when (p.origin) {
                DataOrigin.STANDARD_OBD -> {
                    val pidDef = (d as? DecoderRef.StandardObdPid)?.let { Obd2Pids.ALL[it.pid] }
                    when {
                        !obdProtocol -> err("standard OBD parameter on non-OBD protocol ${p.protocol}")
                        pidDef == null -> err("standard OBD parameter must reference a decoder of the standard catalogue")
                        p.id != pidDef.parameterId || p.address != pidDef.pid.toLong() -> err("standard OBD id/address must be ${pidDef.parameterId}")
                        p.unit != pidDef.unit -> err("unit '${p.unit}' differs from the standard decoder's '${pidDef.unit}'")
                        p.supportBasis != SupportBasis.ECU_BITMAP -> err("standard OBD support is decided by the ECU bitmap")
                    }
                }
                DataOrigin.MANUFACTURER_SPECIFIC -> {
                    if (p.source.isBlank()) err("manufacturer specific parameter must name its source")
                    if (d is DecoderRef.StandardObdPid) err("manufacturer specific parameter cannot use a standard OBD decoder")
                    if (p.id.startsWith("obd.01.")) err("the 'obd.01.' id space is reserved for standard PIDs")
                }
                DataOrigin.SYNTHETIC_FIXTURE -> {
                    if (!def.synthetic) err("synthetic fixture parameter in a non-synthetic definition")
                    if (p.id.startsWith("obd.01.")) err("the 'obd.01.' id space is reserved for standard PIDs")
                }
            }
            if (p.protocol == VehicleProtocol.SYNTHETIC_OTHER && !def.synthetic) err("SYNTHETIC_OTHER protocol in a non-synthetic definition")
        }
        return errors
    }

    /**
     * Why [parameter] must not be requested, or null when requesting it is acceptable.
     * Default-deny for everything that is not a standard OBD PID:
     * - standard OBD: acceptable (the request still has to pass `Obd2ReadOnlyPolicy`);
     * - manufacturer specific: refused unless [allowlist] names the id;
     * - synthetic fixture: only inside a synthetic definition (virtual ECU).
     * An invalid definition is refused as a whole.
     */
    fun sendRefusal(def: VehicleDefinition, parameter: ParameterDefinition, allowlist: ReviewedAllowlist = ReviewedAllowlist.NONE): String? {
        if (parameter !in def.parameters) return "parameter ${parameter.id} is not part of definition '${def.name}'"
        if (validate(def).isNotEmpty()) return "definition '${def.name}' is not valid"
        return when (parameter.origin) {
            DataOrigin.STANDARD_OBD -> null
            DataOrigin.MANUFACTURER_SPECIFIC ->
                if (parameter.id in allowlist.parameterIds) null
                else "manufacturer specific parameter ${parameter.id} is not in a reviewed allowlist"
            DataOrigin.SYNTHETIC_FIXTURE ->
                if (def.synthetic) null else "synthetic fixture parameter outside a synthetic definition"
        }
    }
}
