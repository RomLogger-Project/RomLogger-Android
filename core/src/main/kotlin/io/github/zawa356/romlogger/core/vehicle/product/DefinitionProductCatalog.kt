package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.vehicle.EcuParameterStatus
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.product.ProductSsmVocabulary.Resolution
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse

/**
 * S6-B [ProductCatalog] over a parsed, validated [LoggerDefinition] (see [ProductSsmVocabulary]).
 * Immutable; build with [DefinitionProductCatalog.build] or through [DefinitionCatalogStore].
 *
 * Product IDs are the standard vocabulary plus "ecu." + definition ID for all other items
 * ([DefinitionItems]). Bound addresses are keyed by them, and statuses/details never contain ROM IDs.
 */
class DefinitionProductCatalog private constructor(
    override val definition: LoggerDefinition,
    override val summary: CatalogSummary,
    private val resolutions: List<Resolution>,
) : ProductCatalog {
    private val extra = DefinitionItems(definition, resolutions)
    private val byStd: Map<String, Resolution> = resolutions.associateBy { it.standard.parameterId }

    /** Items before any ECU init (ECU-specific items: ECU_ID_MISMATCH "ECU 未接続"). */
    override fun items(): List<CatalogItem> = items(null)

    /**
     * Items for a connected ECU: ECU-specific items resolved by the init ROM ID and every
     * bindable item checked against the init capability bits (clear -> NOT_SUPPORTED_BY_ECU).
     * An item that stands in for a standard one on this ECU is not listed a second time.
     */
    override fun items(init: SsmInitResponse?): List<CatalogItem> {
        val standIns = if (init == null) emptySet() else standIns(init).values.toSet()
        val others = extra.all.filter { it.def.parameterId !in standIns }
        val statuses = if (init == null) null else extra.bind(others, init).statuses
        return resolutions.map { r -> item(r, init) } + others.map { extraItem(it, statuses?.getValue(it.source.id)?.support, init) }
    }

    override fun standIns(init: SsmInitResponse): Map<String, String> = resolutions.mapNotNull { r ->
        val id = (pick(r, init) as? Pick.Use)?.let { DefinitionItems.PREFIX + it.parameter.id }
        if (id == null || extra.find(id) == null) null else r.standard.parameterId to id
    }.toMap()

    private fun extraItem(i: DefinitionItems.Item, support: EcuParameterSupport?, init: SsmInitResponse?): CatalogItem {
        val problem = i.problem ?: when {
            support == null -> UnsupportedReason.ECU_ID_MISMATCH.takeIf { i.kind == CatalogItemKind.ECU_SPECIFIC }
            support == EcuParameterSupport.POSSIBLY_SUPPORTED -> null
            support == EcuParameterSupport.NOT_SUPPORTED -> UnsupportedReason.NOT_SUPPORTED_BY_ECU
            support == EcuParameterSupport.COMMUNICATION_ERROR -> UnsupportedReason.TRANSMISSION_NOT_SEEN
            else -> UnsupportedReason.ECU_ID_MISMATCH
        }
        val detail = when {
            problem == UnsupportedReason.TRANSMISSION_NOT_SEEN -> tr("変速機のコンピューターの応答を確認できていません")
            problem == UnsupportedReason.ECU_ID_MISMATCH && extra.isForOtherEcu(i, init) -> tr("別の世代の ECU 用の換算です（この ECU では誤った値になります）")
            else -> detailOf(problem, support)
        }
        return CatalogItem(i.def.parameterId, i.def.name, i.def.unit, i.kind, problem == null, problem, detail,
            transmission = !i.source.inEngineEcu, addresses = i.addresses)
    }

    private fun detailOf(problem: UnsupportedReason?, support: EcuParameterSupport?): String = when (problem) {
            null -> tr("定義上は読取可能（実 ECU 未確認）")
            UnsupportedReason.NOT_SUPPORTED_BY_ECU -> tr("ECU の対応ビットが未設定です")
            UnsupportedReason.ECU_ID_MISMATCH -> if (support == null) tr("ECU 固有項目: ECU 未接続（接続後に ROM ID で判定）") else tr("接続中の ECU 用のアドレスが定義にありません")
            else -> tr("変換・格納型を安全に評価できません")
    }

    override fun gauge(parameterId: String): GaugeHint? {
        val p = extra.find(parameterId)?.source ?: return null
        val c = p.conversions.firstOrNull { it.isEvaluable } ?: p.conversions.first()
        return GaugeHint(c.gaugeMin, c.gaugeMax, (c.format?.substringAfter('.', "") ?: "").length.coerceAtMost(4))
    }

    /**
     * Items that can be selected: STANDARD items and ECU-specific items with at least one
     * candidate (whether the connected ECU has an address is decided by [bind]; an unbound
     * item is then reported missing with its reason, never read from a guessed address).
     */
    override fun vocabulary(): ParameterCatalog = Vocabulary

    private val vocabularyIds: Set<String> = resolutions.filter { it !is Resolution.Unavailable }.map { it.standard.parameterId }.toSet()

    private val Vocabulary = object : ParameterCatalog {
        override fun find(parameterId: String): ParameterDef? =
            if (parameterId in vocabularyIds) byStd[parameterId]?.standard
            else extra.find(parameterId)?.takeIf { it.problem == null }?.def
    }

    override fun bind(standardIds: List<String>, init: SsmInitResponse?): SsmDefinitionBinding {
        val ids = standardIds.distinct()
        val chosen = LinkedHashMap<String, DefinedParameter>() // std -> definition parameter
        val statuses = LinkedHashMap<String, EcuParameterStatus>()
        val others = ids.mapNotNull { extra.find(it) }
        val addresses = LinkedHashMap<String, SsmParameterAddress>()
        if (others.isNotEmpty()) {
            val b = extra.bind(others, init)
            for (i in others) {
                val id = i.def.parameterId
                statuses[id] = b.statuses.getValue(i.source.id).copy(parameterId = id, unit = i.def.unit)
                b.addresses[i.source.id]?.let { a -> addresses[id] = SsmParameterAddress(id, a.addresses, a.byteLength, a.decode, a.module, a.lowByte) }
            }
        }
        for (id in ids) {
            if (id in statuses) continue
            val r = byStd[id]
            if (r == null) {
                statuses[id] = EcuParameterStatus(id, EcuParameterSupport.NOT_IN_DEFINITION, "not a product ECU parameter")
                continue
            }
            when (val pick = pick(r, init)) {
                is Pick.Use -> chosen[id] = pick.parameter
                is Pick.No -> statuses[id] = EcuParameterStatus(id, supportOf(pick.reason), pick.wireDetail, r.standard.unit)
            }
        }
        val stdByDef = chosen.entries.associate { (std, p) -> p.id to std }
        val unitByDef = chosen.entries.associate { (std, p) -> p.id to byStd.getValue(std).standard.unit }
        val b = SsmDefinitionBinder.bind(definition, chosen.values.map { it.id }, init = init, preferredUnit = { unitByDef[it] })
        for ((defId, a) in b.addresses) {
            val std = stdByDef.getValue(defId)
            addresses[std] = SsmParameterAddress(std, a.addresses, a.byteLength, a.decode, a.module, a.lowByte)
        }
        for ((defId, st) in b.statuses) {
            val std = stdByDef.getValue(defId)
            statuses[std] = st.copy(parameterId = std)
        }
        // Keep the caller's order for statuses.
        val ordered = LinkedHashMap<String, EcuParameterStatus>()
        for (id in ids) ordered[id] = statuses.getValue(id)
        val orderedAddresses = LinkedHashMap<String, SsmParameterAddress>()
        for (id in ids) addresses[id]?.let { orderedAddresses[id] = it }
        return SsmDefinitionBinding(orderedAddresses, ordered)
    }

    private sealed interface Pick {
        class Use(val parameter: DefinedParameter) : Pick
        class No(val reason: UnsupportedReason, val detail: String, val wireDetail: String) : Pick
    }

    private fun pick(r: Resolution, init: SsmInitResponse?): Pick = when (r) {
        is Resolution.Standard -> pickStandard(r, init)
        is Resolution.Unavailable -> Pick.No(r.reason, r.detail, wireDetailOf(r.reason))
        is Resolution.EcuSpecific -> {
            if (init == null) {
                Pick.No(UnsupportedReason.ECU_ID_MISMATCH, tr("ECU 固有項目: ECU 未接続（接続後に ROM ID で判定）"),
                    "ECU-specific parameter but ECU not initialised")
            } else {
                pickByRomId(r.candidates, init)
                    ?: Pick.No(UnsupportedReason.ECU_ID_MISMATCH, tr("接続中の ECU 用のアドレスが定義にありません"),
                        "no address for this ECU ID")
            }
        }
    }

    /**
     * The standard parameter, unless the ECU reports it as unsupported and the definition has an
     * ECU-specific one for this ROM ID (the 1-byte IAM of older ECUs vs. the 4-byte one).
     */
    private fun pickStandard(r: Resolution.Standard, init: SsmInitResponse?): Pick {
        val standard = Pick.Use(r.parameter)
        if (init == null || r.fallback.isEmpty()) return standard
        val support = SsmDefinitionBinder.bind(definition, listOf(r.parameter.id), init = init, preferredUnit = { r.standard.unit })
            .statuses.getValue(r.parameter.id).support
        if (support != EcuParameterSupport.NOT_SUPPORTED) return standard
        return pickByRomId(r.fallback, init) ?: standard
    }

    /** The only candidate with an address for this ROM ID; null = none. More than one is never guessed. */
    private fun pickByRomId(candidates: List<DefinedParameter>, init: SsmInitResponse): Pick? {
        val rom = init.romIdHex()
        val matches = candidates.filter { it.addressesFor(rom).isNotEmpty() }
        return when (matches.size) {
            0 -> null
            1 -> Pick.Use(matches.single())
            else -> Pick.No(UnsupportedReason.AMBIGUOUS, tr("接続中の ECU 用の候補が {0} 件あり、推測しません", matches.size),
                "ambiguous: ${matches.size} ECU-specific candidates")
        }
    }

    private fun item(r: Resolution, init: SsmInitResponse?): CatalogItem {
        val std = r.standard
        fun unavailable(reason: UnsupportedReason, detail: String, kind: CatalogItemKind, name: String = std.name) =
            CatalogItem(std.parameterId, name, std.unit, kind, available = false, unsupported = reason, detail = detail)
        val pick = pick(r, init)
        val ecuSpecific = r is Resolution.EcuSpecific || (pick is Pick.Use && pick.parameter.kind == DefinedParameterKind.ECU_SPECIFIC)
        val kind = if (ecuSpecific) CatalogItemKind.ECU_SPECIFIC else CatalogItemKind.STANDARD
        return when (pick) {
            is Pick.No -> unavailable(pick.reason, pick.detail, kind, nameOf(r))
            is Pick.Use -> {
                val name = pick.parameter.name.trim()
                if (init == null && r is Resolution.Standard) {
                    CatalogItem(std.parameterId, name, std.unit, kind, available = true, detail = tr("定義上は読取可能（実 ECU 未確認）"))
                } else {
                    val st = bind(listOf(std.parameterId), init).statuses.getValue(std.parameterId)
                    when (st.support) {
                        EcuParameterSupport.NOT_SUPPORTED ->
                            unavailable(UnsupportedReason.NOT_SUPPORTED_BY_ECU, tr("ECU の対応ビットが未設定です"), kind, name)
                        EcuParameterSupport.POSSIBLY_SUPPORTED ->
                            CatalogItem(std.parameterId, name, std.unit, kind, available = true, detail = tr("定義上は読取可能（実 ECU 未確認）"))
                        else -> unavailable(UnsupportedReason.CONVERSION_UNSUPPORTED, tr("変換・格納型を安全に評価できません"), kind, name)
                    }
                }
            }
        }
    }

    private fun nameOf(r: Resolution): String = when (r) {
        is Resolution.Standard -> r.parameter.name.trim()
        is Resolution.EcuSpecific -> ProductSsmVocabulary.baseName(r.candidates.first().name)
        is Resolution.Unavailable -> r.standard.name
    }

    companion object {
        fun build(definition: LoggerDefinition, fileLabel: String, importedAtMs: Long, synthetic: Boolean): DefinitionProductCatalog {
            val res = ProductSsmVocabulary.resolve(definition)
            val extra = DefinitionItems(definition, res).all
            val summary = CatalogSummary(
                fingerprint = definition.fingerprint,
                version = definition.version,
                fileLabel = fileLabel,
                importedAtMs = importedAtMs,
                totalParameters = definition.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM).size,
                mappedParameters = res.count { it !is Resolution.Unavailable } + extra.count { it.problem == null },
                skippedEntries = definition.protocols.firstOrNull { it.id == SsmDefinitionBinder.PROTOCOL_SSM }?.skipped ?: 0,
                synthetic = synthetic,
            )
            return DefinitionProductCatalog(definition, summary, res)
        }

        private fun supportOf(reason: UnsupportedReason): EcuParameterSupport = when (reason) {
            UnsupportedReason.NOT_IN_DEFINITION -> EcuParameterSupport.NOT_IN_DEFINITION
            UnsupportedReason.NOT_SUPPORTED_BY_ECU -> EcuParameterSupport.NOT_SUPPORTED
            UnsupportedReason.TRANSMISSION_NOT_SEEN -> EcuParameterSupport.COMMUNICATION_ERROR
            UnsupportedReason.CONVERSION_UNSUPPORTED, UnsupportedReason.ECU_ID_MISMATCH, UnsupportedReason.AMBIGUOUS ->
                EcuParameterSupport.DEFINITION_MISMATCH
        }

        private fun wireDetailOf(reason: UnsupportedReason): String = when (reason) {
            UnsupportedReason.NOT_IN_DEFINITION -> "no unique match in the loaded definition"
            UnsupportedReason.CONVERSION_UNSUPPORTED -> "conversion or storage type not supported"
            UnsupportedReason.ECU_ID_MISMATCH -> "no address for this ECU ID"
            UnsupportedReason.NOT_SUPPORTED_BY_ECU -> "ECU capability bit clear"
            UnsupportedReason.TRANSMISSION_NOT_SEEN -> "the transmission control unit did not answer"
            UnsupportedReason.AMBIGUOUS -> "ambiguous: more than one definition parameter matches"
        }
    }
}
