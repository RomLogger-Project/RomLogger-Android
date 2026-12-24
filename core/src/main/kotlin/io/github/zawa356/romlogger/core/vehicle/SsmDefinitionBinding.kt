package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.definitions.ConversionExpression
import io.github.zawa356.romlogger.core.definitions.DefinedConversion
import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol

/**
 * How far an ECU parameter is known to be readable (S4-A1). Being present in the
 * definition is never enough for [VERIFIED_READABLE]: that needs a successful read whose
 * observation is [Provenance.MEASURED]. Synthetic reads never promote a parameter.
 */
enum class EcuParameterSupport(val wire: String) {
    /** Read and decoded at least once from real hardware (MEASURED). */
    VERIFIED_READABLE("verified_readable"),
    /** Defined, bound to addresses, capability bit set or unknown; no measured read yet. */
    POSSIBLY_SUPPORTED("possibly_supported"),
    /** The ECU's init capability bit for the parameter is clear. */
    NOT_SUPPORTED("not_supported"),
    /** Reads failed (timeout, transport, bad/short response); support unknown. */
    COMMUNICATION_ERROR("communication_error"),
    /** In the definition but unusable: no address for this ECU, unsupported storage/conversion, decode failure. */
    DEFINITION_MISMATCH("definition_mismatch"),
    /** Not in the loaded definition (for this protocol). */
    NOT_IN_DEFINITION("not_in_definition"),
}

/** Classification of one parameter; [detail] never contains ROM/ECU IDs or values. */
data class EcuParameterStatus(
    val parameterId: String,
    val support: EcuParameterSupport,
    val detail: String,
    val unit: String? = null,
)

/** Result of [SsmDefinitionBinder.bind]: readable addresses plus a status for every requested ID. */
class SsmDefinitionBinding(
    /** Only parameters that may be polled (POSSIBLY_SUPPORTED); feed to [SsmEcuSource]. */
    val addresses: Map<String, SsmParameterAddress>,
    val statuses: Map<String, EcuParameterStatus>,
) {
    /** Applies one observation (see [SsmReadClassifier]) and returns the updated statuses. */
    fun afterObservation(o: RawObservation): SsmDefinitionBinding =
        SsmDefinitionBinding(addresses, statuses.mapValues { (_, s) -> SsmReadClassifier.update(s, o) })
}

/**
 * Turns parsed Logger Definition parameters into [SsmParameterAddress] (ID -> 24-bit
 * addresses, storage type, endian, primary conversion) without touching any hardware.
 *
 * Capability bit: RomRaider-style `ecubyteindex` counts bytes of the init response data
 * after the 0xFF response code (SSM ID 3 + ROM ID 5 + capability bytes), so index
 * [CAPABILITY_BYTE_INDEX_BASE] is the first capability byte; `ecubit` 0 = least significant
 * bit. Both are taken from public descriptions and are NOT verified on a real ECU.
 */
object SsmDefinitionBinder {
    const val PROTOCOL_SSM = "SSM"
    const val CAPABILITY_BYTE_INDEX_BASE = SsmProtocol.SSM_ID_LENGTH + SsmProtocol.ROM_ID_LENGTH

    /**
     * Binds [parameterIds] (definition IDs) of [protocolId]. [ecuId] selects addresses of
     * ECU-specific parameters; when null it comes from [init] (ROM ID hex). [init] also
     * supplies capability bits; without it support bits are unknown (POSSIBLY_SUPPORTED).
     */
    fun bind(
        definition: LoggerDefinition,
        parameterIds: List<String>,
        init: SsmInitResponse? = null,
        ecuId: String? = null,
        protocolId: String = PROTOCOL_SSM,
        /**
         * S4-B: conversion to use per definition ID, by unit (e.g. "C" for a parameter whose
         * definition lists C and F). Null = the primary (first) conversion. A requested unit
         * the definition does not offer is a DEFINITION_MISMATCH (never a silently wrong unit).
         */
        preferredUnit: (String) -> String? = { null },
        /** Bind calculated (`depends`) parameters too, by reading what they are calculated from. */
        calculated: Boolean = false,
        /** Which conversion to use when [preferredUnit] names none. */
        conversionIndex: (DefinedParameter) -> Int = { 0 },
    ): SsmDefinitionBinding {
        val effectiveEcuId = ecuId ?: init?.romIdHex()
        val addresses = LinkedHashMap<String, SsmParameterAddress>()
        val statuses = LinkedHashMap<String, EcuParameterStatus>()
        for (id in parameterIds.distinct()) {
            val p = definition.find(protocolId, id)
            if (p == null) {
                statuses[id] = EcuParameterStatus(id, EcuParameterSupport.NOT_IN_DEFINITION, "not in definition protocol $protocolId")
                continue
            }
            val want = preferredUnit(id)
            val convIndex = if (want == null) conversionIndex(p) else p.conversions.indexOfFirst { unitsMatch(it.units, want) }
            val unit = if (convIndex >= 0) p.conversions.getOrNull(convIndex)?.units ?: p.primaryUnit else p.primaryUnit
            fun status(s: EcuParameterSupport, d: String) = EcuParameterStatus(id, s, d, unit)
            if (convIndex < 0) { statuses[id] = status(EcuParameterSupport.DEFINITION_MISMATCH, "no conversion in unit $want"); continue }
            val bound = when (val r = if (calculated && p.isCalculated) calculatedAddress(definition, protocolId, p, effectiveEcuId, convIndex)
                else toAddress(p, effectiveEcuId, convIndex)) {
                is Bound.Mismatch -> { statuses[id] = status(EcuParameterSupport.DEFINITION_MISMATCH, r.detail); continue }
                is Bound.Ok -> r.address
            }
            if (bound.module == SsmModule.TRANSMISSION && init != null && init.transmission == null) {
                statuses[id] = status(EcuParameterSupport.COMMUNICATION_ERROR, "the transmission control unit did not answer")
                continue
            }
            when (if (p.isCalculated) capabilityOfAll(definition, protocolId, p, init) else capability(p, init)) {
                false -> statuses[id] = status(EcuParameterSupport.NOT_SUPPORTED, "ECU capability bit clear")
                true -> { addresses[id] = bound; statuses[id] = status(EcuParameterSupport.POSSIBLY_SUPPORTED, "capability bit set; not read yet") }
                null -> { addresses[id] = bound; statuses[id] = status(EcuParameterSupport.POSSIBLY_SUPPORTED, "capability unknown; not read yet") }
            }
        }
        return SsmDefinitionBinding(addresses, statuses)
    }

    private sealed interface Bound {
        class Ok(val address: SsmParameterAddress) : Bound
        class Mismatch(val detail: String) : Bound
    }

    private fun capability(p: DefinedParameter, init: SsmInitResponse?): Boolean? {
        val idx = p.ecuByteIndex ?: return null
        val bit = p.ecuBit ?: return null
        if (init == null) return null
        if (idx < CAPABILITY_BYTE_INDEX_BASE) return null
        val unit = if (p.inEngineEcu) init else init.transmission ?: return null
        // A bit beyond the answer belongs to newer ECUs: this one does not know the item (RomRaider judges the same).
        return unit.capabilityBit(idx - CAPABILITY_BYTE_INDEX_BASE, bit) ?: if (unit.capabilities.isEmpty()) null else false
    }

    /** A calculated value needs everything it is calculated from: false when one is unsupported, null when one is unknown. */
    private fun capabilityOfAll(def: LoggerDefinition, protocolId: String, p: DefinedParameter, init: SsmInitResponse?, depth: Int = 0): Boolean? {
        val all = p.dependsOn.map { id ->
            val d = def.find(protocolId, id)
            when {
                d == null || depth > MAX_CALCULATION_DEPTH -> null
                d.isCalculated -> capabilityOfAll(def, protocolId, d, init, depth + 1)
                else -> capability(d, init)
            }
        }
        return if (false in all) false else if (null in all) null else true
    }

    /**
     * A calculated parameter as one read: the addresses of everything it refers to, one after the other,
     * and a decode that converts each part and evaluates the expression.
     */
    private fun calculatedAddress(def: LoggerDefinition, protocolId: String, p: DefinedParameter, ecuId: String?, convIndex: Int, depth: Int = 0): Bound {
        if (depth > MAX_CALCULATION_DEPTH) return Bound.Mismatch("calculated from itself")
        val conv = p.conversions.getOrNull(convIndex) ?: return Bound.Mismatch("no conversion")
        val expr = try { ConversionExpression.parseCalculated(conv.expressionText, p.dependsOn) }
            catch (e: IllegalArgumentException) { return Bound.Mismatch("calculation not evaluable") }
        val parts = expr.references.map { ref ->
            val d = def.find(protocolId, ref.id) ?: return Bound.Mismatch("calculated from an item that is not in the definition")
            val i = if (ref.unit == null) 0 else d.conversions.indexOfFirst { it.units == ref.unit }
            if (i < 0) return Bound.Mismatch("calculated from a unit that is not in the definition")
            when (val b = if (d.isCalculated) calculatedAddress(def, protocolId, d, ecuId, i, depth + 1) else toAddress(d, ecuId, i)) {
                is Bound.Mismatch -> return b
                is Bound.Ok -> b.address
            }
        }
        val module = parts.map { it.module }.distinct().singleOrNull() ?: return Bound.Mismatch("calculated from items of different control units")
        val addresses = parts.flatMap { it.addresses }
        if (addresses.size > MAX_BYTES) return Bound.Mismatch("parameter wider than $MAX_BYTES bytes")
        val decode: (ByteArray) -> Double? = { b ->
            var at = 0
            val values = parts.map { part -> part.decode(b.copyOfRange(at, at + part.byteLength)).also { at += part.byteLength } }
            if (values.any { it == null }) null
            else try { expr.evaluateCalculated(values.map { it!! }).takeIf { it.isFinite() } } catch (e: RuntimeException) { null }
        }
        return Bound.Ok(SsmParameterAddress(p.id, addresses, addresses.size, decode, module))
    }

    /** Unit names compared loosely: case, spaces, degree sign and "deg" prefix ignored. */
    fun unitsMatch(a: String, b: String): Boolean {
        // A blank unit never matches anything (an unlabeled conversion is not assumed to be degrees).
        if (a.isBlank() || b.isBlank()) return false
        fun n(x: String) = x.lowercase().replace("°", "").replace(" ", "").removePrefix("degrees").removePrefix("deg")
        return n(a) == n(b)
    }

    private fun toAddress(p: DefinedParameter, ecuId: String?, convIndex: Int = 0): Bound {
        if (p.isCalculated) return Bound.Mismatch("calculated parameter (depends) is not read directly")
        val defined = when (p.kind) {
            DefinedParameterKind.STANDARD, DefinedParameterKind.SWITCH -> p.addresses
            DefinedParameterKind.ECU_SPECIFIC -> {
                if (ecuId == null) return Bound.Mismatch("ECU-specific parameter but ECU ID unknown")
                p.addressesFor(ecuId).ifEmpty { return Bound.Mismatch("no address for this ECU ID") }
            }
        }
        if (defined.isEmpty()) return Bound.Mismatch("no address")
        val bytes = ArrayList<Int>()
        for (a in defined) for (i in 0 until a.length) {
            val addr = a.address + i
            if (addr > SsmProtocol.MAX_ADDRESS) return Bound.Mismatch("address beyond 24-bit SSM range")
            bytes += addr.toInt()
        }
        if (bytes.size !in 1..MAX_BYTES) return Bound.Mismatch("parameter wider than $MAX_BYTES bytes")
        val conv = p.conversions.getOrNull(convIndex) ?: return Bound.Mismatch("no conversion")
        val expr = conv.expression ?: return Bound.Mismatch("primary conversion not evaluable")
        val little = when (conv.endian?.lowercase()) {
            null, "big" -> false
            "little" -> true
            else -> return Bound.Mismatch("unknown endian")
        }
        val bit = p.switchBit
        val type = storageTypeOf(p, conv)
        val raw = (if (bit != null) { b: ByteArray -> ((b[0].toInt() shr bit) and 1).toDouble() } else rawReader(type, bytes.size)) ?: return Bound.Mismatch("storage type does not match byte length")
        val decode: (ByteArray) -> Double? = { b ->
            val ordered = if (little) b.reversedArray() else b
            try { expr.evaluate(raw(ordered)).takeIf { it.isFinite() } } catch (e: RuntimeException) { null }
        }
        return Bound.Ok(SsmParameterAddress(p.id, bytes, bytes.size, decode, if (p.inEngineEcu) SsmModule.ENGINE else SsmModule.TRANSMISSION,
            lowByte = if (bit != null || bytes.size != 4 || type?.lowercase() != "float") null else if (little) 0 else 3))
    }

    /**
     * The public definition leaves the type out of one conversion of a float item (target boost in kPa)
     * but names it in all others: the bytes are the same, so is the type.
     */
    private fun storageTypeOf(p: DefinedParameter, conv: DefinedConversion): String? =
        conv.storageType ?: p.conversions.mapNotNull { it.storageType?.lowercase() }.distinct().singleOrNull()

    /** Raw numeric value of big-endian bytes for [storageType], or null if it does not fit [size]. */
    private fun rawReader(storageType: String?, size: Int): ((ByteArray) -> Double)? {
        fun unsigned(b: ByteArray): Long = b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xFF) }
        return when (storageType?.lowercase()) {
            // Two or more bytes FF are how an unused memory cell reads (seen on the owner's car), not a value.
            null -> if (size <= 4) { b -> if (size > 1 && b.all { it == UNUSED }) Double.NaN else unsigned(b).toDouble() } else null
            "uint8" -> if (size == 1) { b -> unsigned(b).toDouble() } else null
            "uint16" -> if (size == 2) { b -> unsigned(b).toDouble() } else null
            "uint32" -> if (size == 4) { b -> unsigned(b).toDouble() } else null
            "int8" -> if (size == 1) { b -> b[0].toDouble() } else null
            "int16" -> if (size == 2) { b -> unsigned(b).toShort().toDouble() } else null
            "int32" -> if (size == 4) { b -> unsigned(b).toInt().toDouble() } else null
            // Public definitions declare some one-byte items as float: one byte can only be a plain number.
            "float" -> when (size) {
                4 -> { b -> Float.fromBits(unsigned(b).toInt()).toDouble() }
                1 -> { b -> unsigned(b).toDouble() }
                else -> null
            }
            else -> null
        }
    }

    private const val UNUSED = 0xFF.toByte()
    private const val MAX_BYTES = 8
    private const val MAX_CALCULATION_DEPTH = 4
}

/**
 * Updates a status from one ECU observation. Only polled statuses move
 * (POSSIBLY_SUPPORTED / COMMUNICATION_ERROR / VERIFIED_READABLE); definition and
 * capability verdicts stay. A missing value is never read as "not supported".
 */
object SsmReadClassifier {
    fun update(s: EcuParameterStatus, o: RawObservation): EcuParameterStatus {
        if (o.channel != ChannelKind.ECU) return s
        if (s.support !in POLLED) return s
        val id = s.parameterId
        if (o.values.any { it.parameterId == id }) {
            return when {
                o.provenance == Provenance.MEASURED ->
                    s.copy(support = EcuParameterSupport.VERIFIED_READABLE, detail = "read from ECU")
                s.support == EcuParameterSupport.VERIFIED_READABLE -> s
                else -> s.copy(support = EcuParameterSupport.POSSIBLY_SUPPORTED, detail = "read only from a synthetic source")
            }
        }
        val miss = o.missing.firstOrNull { it.parameterId == id } ?: return s
        if (s.support == EcuParameterSupport.VERIFIED_READABLE) return s
        return when (miss.reason) {
            SsmMissingReasons.NO_RESPONSE, SsmMissingReasons.BAD_RESPONSE ->
                s.copy(support = EcuParameterSupport.COMMUNICATION_ERROR, detail = miss.reason)
            SsmMissingReasons.DECODE_FAILED ->
                s.copy(support = EcuParameterSupport.DEFINITION_MISMATCH, detail = "read but conversion failed")
            else -> s
        }
    }

    private val POLLED = setOf(
        EcuParameterSupport.POSSIBLY_SUPPORTED,
        EcuParameterSupport.COMMUNICATION_ERROR,
        EcuParameterSupport.VERIFIED_READABLE,
    )
}
