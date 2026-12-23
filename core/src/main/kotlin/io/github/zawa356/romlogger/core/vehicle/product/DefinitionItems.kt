package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.product.ProductSsmVocabulary.Resolution
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse

/**
 * Every engine ECU item of the definition besides the ones [ProductSsmVocabulary] gives a name of
 * their own: standard, ECU-specific and calculated parameters and switches. ID = "ecu." + the ID in
 * the definition ("P104" -> "ecu.P104"); name, unit and conversion come from the definition. An item
 * with several conversions has one unit, the first that can be evaluated, so that recorded values
 * never change their meaning.
 */
internal class DefinitionItems(private val definition: LoggerDefinition, resolutions: List<Resolution>) {
    class Item(val def: ParameterDef, val source: DefinedParameter, val problem: UnsupportedReason?) {
        val kind: CatalogItemKind get() = when {
            source.kind == DefinedParameterKind.SWITCH -> CatalogItemKind.SWITCH
            source.isCalculated -> CatalogItemKind.CALCULATED
            source.kind == DefinedParameterKind.ECU_SPECIFIC -> CatalogItemKind.ECU_SPECIFIC
            else -> CatalogItemKind.STANDARD
        }
    }

    private val byId: Map<String, Item>

    init {
        val named = resolutions.flatMap { r ->
            when (r) {
                is Resolution.Standard -> listOf(r.parameter.id)
                is Resolution.EcuSpecific -> r.candidates.map { it.id }
                is Resolution.Unavailable -> emptyList()
            }
        }.toSet()
        byId = definition.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM)
            .filter { it.inEngineEcu && it.id !in named }
            .map { p ->
                val unit = p.conversions[conversionIndex(p)].units.trim().take(MAX_UNIT)
                // An ECU-specific item is tried with the addresses of any ECU: only the conversion is judged here.
                val status = bindRaw(listOf(p.id), null, p.ecuAddresses.keys.firstOrNull()).statuses.getValue(p.id)
                Item(ParameterDef(PREFIX + p.id, p.name.trim().take(MAX_NAME), unit, ChannelKind.ECU), p,
                    if (status.support == EcuParameterSupport.POSSIBLY_SUPPORTED) null else UnsupportedReason.CONVERSION_UNSUPPORTED)
            }
            .filter { it.def.parameterId.length <= MAX_ID && StandardParameters.byId(it.def.parameterId) == null }
            .associateBy { it.def.parameterId }
    }

    val all: Collection<Item> get() = byId.values
    fun find(id: String): Item? = byId[id]

    /** Keyed by definition ID. */
    fun bind(items: List<Item>, init: SsmInitResponse?): SsmDefinitionBinding = bindRaw(items.map { it.source.id }, init, null)

    private fun bindRaw(ids: List<String>, init: SsmInitResponse?, ecuId: String?): SsmDefinitionBinding =
        SsmDefinitionBinder.bind(definition, ids, init = init, ecuId = ecuId, calculated = true, conversionIndex = ::conversionIndex)

    private fun conversionIndex(p: DefinedParameter): Int =
        if (p.isCalculated) 0 else p.conversions.indexOfFirst { it.isEvaluable }.coerceAtLeast(0)

    companion object {
        const val PREFIX = "ecu."
        /** Limits of the Server for an ID, a unit and a name. */
        private const val MAX_ID = 64
        private const val MAX_UNIT = 32
        private const val MAX_NAME = 256
    }
}
