package io.github.zawa356.romlogger.core.vehicle.field

import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding

/**
 * S4-B/S5: maps the product's standard ECU vocabulary (StandardParameters, the IDs the Server
 * catalog and remote plans use) onto the owner's RomRaider logger definition.
 *
 * Matching is by the definition's parameter NAME and a conversion in the standard UNIT, among
 * SSM STANDARD (non ECU-specific, non calculated) parameters only. A standard ID is mapped only
 * when exactly one definition parameter matches; otherwise it is unavailable (never guessed).
 * The field screen shows every mapping ("ecu.engine_speed ← P8 Engine Speed [rpm]") so the
 * owner sees what will be read. No definition content is stored or uploaded.
 */
object FieldSsmVocabulary {
    data class Mapping(val standard: ParameterDef, val definitionId: String, val definitionName: String, val unit: String)

    /** Name patterns per standard ID (case-insensitive, whole name). ECU-specific-only items are absent. */
    private val NAME_PATTERNS: Map<String, Regex> = mapOf(
        StandardParameters.ENGINE_SPEED.parameterId to Regex("""engine speed"""),
        StandardParameters.COOLANT_TEMP.parameterId to Regex("""coolant temp(erature)?"""),
        StandardParameters.VEHICLE_SPEED.parameterId to Regex("""vehicle speed"""),
        StandardParameters.THROTTLE.parameterId to Regex("""throttle (opening )?angle"""),
        StandardParameters.INTAKE_AIR_TEMP.parameterId to Regex("""intake air temp(erature)?"""),
        StandardParameters.MAF.parameterId to Regex("""mass air ?flow"""),
        StandardParameters.BATTERY_VOLTAGE.parameterId to Regex("""battery voltage"""),
        StandardParameters.IGNITION_TIMING.parameterId to Regex("""ignition (total )?timing"""),
        StandardParameters.BOOST.parameterId to Regex("""manifold relative pressure"""),
    ).mapValues { Regex("^" + it.value.pattern + "$", RegexOption.IGNORE_CASE) }

    fun map(definition: LoggerDefinition): List<Mapping> {
        val candidates = definition.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM)
            .filter { it.kind == DefinedParameterKind.STANDARD && !it.isCalculated && it.addresses.isNotEmpty() }
        return StandardParameters.ECU_ALL.mapNotNull { std ->
            val re = NAME_PATTERNS[std.parameterId] ?: return@mapNotNull null
            val hits = candidates.filter { p -> re.matches(p.name.trim()) && hasUnit(p, std.unit) }
            hits.singleOrNull()?.let { Mapping(std, it.id, it.name.trim(), std.unit) }
        }
    }

    private fun hasUnit(p: DefinedParameter, unit: String) = p.conversions.any { SsmDefinitionBinder.unitsMatch(it.units, unit) }

    /**
     * Binds [standardIds] through [mappings] and re-keys addresses and statuses to the standard
     * IDs, so observations, records and remote plans all use the standard vocabulary.
     */
    fun bind(definition: LoggerDefinition, mappings: List<Mapping>, standardIds: List<String>): SsmDefinitionBinding {
        val byStd = mappings.associateBy { it.standard.parameterId }
        val defIds = standardIds.mapNotNull { byStd[it]?.definitionId }
        val unitByDef = mappings.associate { it.definitionId to it.unit }
        val b = SsmDefinitionBinder.bind(definition, defIds, preferredUnit = { unitByDef[it] })
        val stdByDef = mappings.associate { it.definitionId to it.standard.parameterId }
        val addresses = b.addresses.entries.associate { (defId, a) ->
            val std = stdByDef.getValue(defId)
            std to io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress(std, a.addresses, a.byteLength, a.decode)
        }
        val statuses = b.statuses.entries.associate { (defId, st) -> stdByDef.getValue(defId).let { std -> std to st.copy(parameterId = std) } } +
            standardIds.filter { it !in byStd }.associateWith {
                io.github.zawa356.romlogger.core.vehicle.EcuParameterStatus(it,
                    io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.NOT_IN_DEFINITION, "no unique match in the loaded definition")
            }
        return SsmDefinitionBinding(addresses, statuses)
    }

    /**
     * Field profile check before any link is touched (first start and every remote switch):
     * every requested ID must be bound (no partial application), 1..[FieldVehicleLimits.MAX_PARAMETERS]
     * IDs, and the requested rate must be exactly [FieldVehicleLimits.TARGET_HZ] (the rate the
     * field source really polls, so plan, stored revision and acquisition never disagree).
     * Returns a refusal reason, or null when the profile can be read as requested.
     */
    fun profileRefusal(binding: SsmDefinitionBinding, ids: List<String>, targetHz: Double): String? {
        if (ids.isEmpty() || ids.distinct().size != ids.size || ids.size > FieldVehicleLimits.MAX_PARAMETERS) {
            return "select 1..${FieldVehicleLimits.MAX_PARAMETERS} distinct ECU parameters"
        }
        val unbound = ids.filter { it !in binding.addresses }
        if (unbound.isNotEmpty()) {
            return "not readable from the loaded definition: " + unbound.joinToString { id -> "$id=${binding.statuses[id]?.support?.wire ?: "unknown"}" }
        }
        if (targetHz != FieldVehicleLimits.TARGET_HZ) return "field session reads at ${FieldVehicleLimits.TARGET_HZ} Hz only (requested $targetHz Hz)"
        return null
    }
}
