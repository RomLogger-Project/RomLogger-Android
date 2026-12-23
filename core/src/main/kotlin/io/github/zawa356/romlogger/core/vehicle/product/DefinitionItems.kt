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
 * Every item of the definition besides the ones [ProductSsmVocabulary] gives a name of
 * their own: standard, ECU-specific and calculated parameters and switches, of the engine ECU and of
 * the transmission control unit. ID = "ecu." + the ID in
 * the definition ("P104" -> "ecu.P104"); name, unit and conversion come from the definition. An item
 * with several conversions has one unit, the first that can be evaluated, so that recorded values
 * never change their meaning.
 */
internal class DefinitionItems(private val definition: LoggerDefinition, resolutions: List<Resolution>) {
    class Item(val def: ParameterDef, val source: DefinedParameter, val problem: UnsupportedReason?, val addresses: Int?) {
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
            .filter { it.id !in named }
            .map { p ->
                val unit = p.conversions[conversionIndex(p)].units.trim().take(MAX_UNIT)
                // An ECU-specific item is tried with the addresses of any ECU: only the conversion is judged here.
                val b = bindRaw(listOf(p.id), null, p.ecuAddresses.keys.firstOrNull())
                Item(ParameterDef(PREFIX + p.id, ((if (p.inEngineEcu) "" else TCU) + p.name.trim()).take(MAX_NAME), unit, ChannelKind.ECU), p,
                    if (b.statuses.getValue(p.id).support == EcuParameterSupport.POSSIBLY_SUPPORTED) null else UnsupportedReason.CONVERSION_UNSUPPORTED,
                    b.addresses[p.id]?.byteLength)
            }
            .filter { it.def.parameterId.length <= MAX_ID && StandardParameters.byId(it.def.parameterId) == null }
            .associateBy { it.def.parameterId }
    }

    val all: Collection<Item> get() = byId.values
    fun find(id: String): Item? = byId[id]

    /** Keyed by definition ID. */
    fun bind(items: List<Item>, init: SsmInitResponse?): SsmDefinitionBinding {
        val b = bindRaw(items.map { it.source.id }, init, null)
        val wrong = items.filter { isForOtherEcu(it, init) }.map { it.source.id }.toSet()
        return if (wrong.isEmpty()) b else SsmDefinitionBinding(b.addresses - wrong,
            b.statuses.mapValues { (id, s) -> if (id in wrong) s.copy(support = EcuParameterSupport.DEFINITION_MISMATCH, detail = "conversion of another ECU generation") else s })
    }

    /**
     * The definition has the same address twice, once "(16-bit ECU)" and once "(32-bit ECU)", with one
     * capability bit for both; the wrong one shows a wrong value. The ECU-specific addresses of this ROM
     * tell which it is: the RAM of the 32-bit ones is at [RAM_32_BIT] and above. Unknown = both stay.
     */
    fun isForOtherEcu(i: Item, init: SsmInitResponse?): Boolean {
        val bits = GENERATION.find(i.source.name)?.groupValues?.get(1) ?: return false
        val rom = init?.romIdHex() ?: return false
        val top = definition.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM).flatMap { it.ecuAddresses[rom].orEmpty() }.maxOfOrNull { it.address } ?: return false
        return (bits == "32") != (top >= RAM_32_BIT)
    }

    private fun bindRaw(ids: List<String>, init: SsmInitResponse?, ecuId: String?): SsmDefinitionBinding =
        SsmDefinitionBinder.bind(definition, ids, init = init, ecuId = ecuId, calculated = true, conversionIndex = ::conversionIndex)

    private fun conversionIndex(p: DefinedParameter): Int =
        if (p.isCalculated) 0 else p.conversions.indexOfFirst { it.isEvaluable }.coerceAtLeast(0)

    companion object {
        const val PREFIX = "ecu."
        /** Some items of the transmission have the same name as one of the engine ECU. */
        private const val TCU = "TCU "
        private val GENERATION = Regex("""\((16|32)-bit ECU\)""")
        private const val RAM_32_BIT = 0xFF0000L
        /** Limits of the Server for an ID, a unit and a name. */
        private const val MAX_ID = 64
        private const val MAX_UNIT = 32
        private const val MAX_NAME = 256
    }
}
