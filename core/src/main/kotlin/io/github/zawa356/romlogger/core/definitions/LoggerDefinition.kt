package io.github.zawa356.romlogger.core.definitions

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef

/**
 * Parsed logger definition (RomRaider logger-definition style XML).
 *
 * Only the read-only measurement vocabulary is kept: parameter IDs, names, addresses,
 * storage hints and conversions. Nothing here can issue ECU commands.
 *
 * @property fingerprint lowercase hex SHA-256 of the raw definition bytes.
 */
data class LoggerDefinition(
    val fingerprint: String,
    val version: String?,
    val protocols: List<DefinedProtocol>,
    val parameters: List<DefinedParameter>,
    /** Entries skipped because they could not be read (the rest of the definition stays usable). */
    val skippedParameters: Int = 0,
    val faultCodes: List<DefinedFaultCode> = emptyList(),
) {
    private val byKey = parameters.associateBy { it.protocolId to it.id }

    fun parametersOf(protocolId: String): List<DefinedParameter> = parameters.filter { it.protocolId == protocolId }

    fun find(protocolId: String, parameterId: String): DefinedParameter? = byKey[protocolId to parameterId]

    /** Catalog view over one protocol (ECU channel parameter definitions). */
    fun catalog(protocolId: String): ParameterCatalog = DefinitionCatalog(this, protocolId)
}

/**
 * `<dtcode>`: a trouble code that is one bit (0 = least significant) of the byte at [currentAddress] (present
 * now) and of the byte at [storedAddress] (remembered). [name] is the code and its description, e.g. "P0335 CRANKSHAFT ...".
 */
data class DefinedFaultCode(val protocolId: String, val name: String, val currentAddress: Long, val storedAddress: Long, val bit: Int)

/** [skipped]: entries of this protocol that could not be read. */
data class DefinedProtocol(val id: String, val parameterCount: Int, val skipped: Int = 0)

enum class DefinedParameterKind {
    /** `<parameter>`: same address for every ECU of the protocol (or a calculated parameter). */
    STANDARD,
    /** `<ecuparam>`: address depends on the ECU ID. */
    ECU_SPECIFIC,
    /** `<switch>`: one bit of one byte, at the same address for every ECU of the protocol. */
    SWITCH,
}

/** One memory address read by a parameter. [length] is in bytes (default 1). */
data class DefinedAddress(val address: Long, val length: Int = 1)

/**
 * One unit/conversion choice. [expression] is null when [expressionText] uses syntax that the
 * safe evaluator does not support (for example references to other parameters); such a
 * conversion is kept for display but must not be evaluated.
 */
data class DefinedConversion(
    val units: String,
    val expressionText: String,
    val expression: ConversionExpression?,
    val format: String?,
    val storageType: String?,
    val endian: String?,
    /** `gauge_min` / `gauge_max`: the scale the definition suggests for a gauge. */
    val gaugeMin: Double? = null,
    val gaugeMax: Double? = null,
) {
    val isEvaluable: Boolean get() = expression != null
}

data class DefinedParameter(
    val id: String,
    val protocolId: String,
    val kind: DefinedParameterKind,
    val name: String,
    val description: String?,
    /** Fixed addresses ([DefinedParameterKind.STANDARD]); empty for calculated parameters. */
    val addresses: List<DefinedAddress>,
    /** ECU ID -> addresses ([DefinedParameterKind.ECU_SPECIFIC]). */
    val ecuAddresses: Map<String, List<DefinedAddress>>,
    /** Parameter IDs referenced via `<depends><ref parameter=.../>`. */
    val dependsOn: List<String>,
    val conversions: List<DefinedConversion>,
    /**
     * Optional `ecubyteindex` / `ecubit` attributes: which bit of the SSM init response says
     * the ECU supports this parameter. Both null when the definition does not say.
     */
    val ecuByteIndex: Int? = null,
    val ecuBit: Int? = null,
    /** Bit (0 = least significant) of the byte at [addresses] that a [DefinedParameterKind.SWITCH] shows. */
    val switchBit: Int? = null,
    /** False for an item of the transmission control unit (`target="2"`): the address means something else in the engine ECU. */
    val inEngineEcu: Boolean = true,
) {
    val units: List<String> get() = conversions.map { it.units }
    val primaryUnit: String get() = conversions.firstOrNull()?.units ?: ""
    val isCalculated: Boolean get() = dependsOn.isNotEmpty()

    /** Addresses for [ecuId]; fixed addresses for STANDARD parameters. */
    fun addressesFor(ecuId: String): List<DefinedAddress> =
        if (kind != DefinedParameterKind.ECU_SPECIFIC) addresses else ecuAddresses[ecuId].orEmpty()

    fun toParameterDef(): ParameterDef = ParameterDef(id, name, primaryUnit, ChannelKind.ECU)
}

/** Parameter vocabulary that profiles are validated against. */
interface ParameterCatalog {
    fun find(parameterId: String): ParameterDef?
}

private class DefinitionCatalog(private val def: LoggerDefinition, private val protocolId: String) : ParameterCatalog {
    override fun find(parameterId: String): ParameterDef? = def.find(protocolId, parameterId)?.toParameterDef()
}

/** Catalog of [io.github.zawa356.romlogger.core.model.StandardParameters] (mock/preset vocabulary). */
object StandardParameterCatalog : ParameterCatalog {
    override fun find(parameterId: String): ParameterDef? =
        io.github.zawa356.romlogger.core.model.StandardParameters.byId(parameterId)
}
