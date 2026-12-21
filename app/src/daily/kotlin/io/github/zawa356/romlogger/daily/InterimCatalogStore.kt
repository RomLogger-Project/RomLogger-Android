package io.github.zawa356.romlogger.daily

import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.field.FieldSsmVocabulary
import io.github.zawa356.romlogger.core.vehicle.product.CatalogItem
import io.github.zawa356.romlogger.core.vehicle.product.CatalogItemKind
import io.github.zawa356.romlogger.core.vehicle.product.CatalogSummary
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.UnsupportedReason
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse

/**
 * Interim [ProductCatalogStore] until S6-B's DefinitionCatalogStore is merged: standard
 * (non ECU-specific) items through the #63 [FieldSsmVocabulary] name/unit mapping. Replaced
 * in [DailyCatalogBridge.catalogStore]; kept tiny on purpose.
 */
internal class InterimCatalogStore(private val files: DefinitionFiles, private val clock: Clock) : ProductCatalogStore {
    @Volatile private var loaded = false
    @Volatile private var active: ProductCatalog? = null

    @Synchronized
    override fun active(): ProductCatalog? {
        if (!loaded) {
            loaded = true
            active = runCatching {
                val bytes = files.read(XML) ?: return@runCatching null
                val meta = files.read(META)?.toString(Charsets.UTF_8)?.split('\n')
                build(meta?.getOrNull(0) ?: "definition", bytes, meta?.getOrNull(1) == "synthetic", meta?.getOrNull(2)?.toLongOrNull() ?: 0L)
            }.getOrNull()
        }
        return active
    }

    @Synchronized
    override fun import(fileLabel: String, bytes: ByteArray, synthetic: Boolean): ImportResult {
        if (bytes.size > DailyCatalogBridge.MAX_IMPORT_BYTES) return ImportResult.Rejected("ファイルが大きすぎます")
        val cat = try { build(fileLabel, bytes, synthetic, clock.nowMs()) } catch (e: Exception) {
            return ImportResult.Rejected("定義ファイルを読めませんでした（${e.javaClass.simpleName}）")
        }
        if (cat.vocabularyIds.isEmpty()) return ImportResult.Rejected("読める SSM 項目がありません")
        try {
            files.writeAtomically(XML, bytes)
            files.writeAtomically(META, "${fileLabel.replace('\n', ' ')}\n${if (synthetic) "synthetic" else "owner"}\n${cat.summary.importedAtMs}".toByteArray())
        } catch (e: Exception) {
            return ImportResult.Rejected("保存できませんでした（${e.javaClass.simpleName}）")
        }
        loaded = true
        active = cat
        return ImportResult.Imported(cat)
    }

    @Synchronized
    override fun clear() {
        runCatching { files.delete(XML) }; runCatching { files.delete(META) }
        active = null
        loaded = true
    }

    private fun build(label: String, bytes: ByteArray, synthetic: Boolean, at: Long): InterimCatalog {
        val def = LoggerDefinitionParser().parse(bytes.inputStream())
        return InterimCatalog(def, FieldSsmVocabulary.map(def), label, synthetic, at)
    }

    private class InterimCatalog(
        override val definition: LoggerDefinition,
        private val mappings: List<FieldSsmVocabulary.Mapping>,
        label: String,
        synthetic: Boolean,
        at: Long,
    ) : ProductCatalog {
        val vocabularyIds: Set<String> = mappings.map { it.standard.parameterId }.toSet()
        override val summary = CatalogSummary(definition.fingerprint, definition.version, label, at,
            definition.parameters.size, mappings.size, definition.skippedParameters, synthetic)

        override fun items(): List<CatalogItem> = StandardParameters.ECU_ALL.map { p ->
            val ok = p.parameterId in vocabularyIds
            CatalogItem(p.parameterId, p.name, p.unit, CatalogItemKind.STANDARD, ok, if (ok) null else UnsupportedReason.NOT_IN_DEFINITION)
        }

        override fun vocabulary(): ParameterCatalog = object : ParameterCatalog {
            override fun find(parameterId: String): ParameterDef? =
                if (parameterId in vocabularyIds) StandardParameters.byId(parameterId) else null
        }

        override fun bind(standardIds: List<String>, init: SsmInitResponse?): SsmDefinitionBinding =
            FieldSsmVocabulary.bind(definition, mappings, standardIds)
    }

    private companion object {
        const val XML = "active_definition.xml"
        const val META = "active_definition.meta"
    }
}
