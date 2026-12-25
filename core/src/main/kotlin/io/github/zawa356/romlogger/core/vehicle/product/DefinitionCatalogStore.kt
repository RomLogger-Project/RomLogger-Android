package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.DefinitionLimits
import io.github.zawa356.romlogger.core.definitions.DefinitionParseException
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.util.Clock

/**
 * S6-B [ProductCatalogStore]: validates an owner-picked logger definition, persists it in the
 * app's private storage ([DefinitionFiles]) and restores it at process start.
 *
 * Import pipeline (any failure -> [ImportResult.Rejected], the previous active catalog and its
 * files stay untouched):
 * 1. size limit [MAX_DEFINITION_BYTES] (also enforced by the parser while reading);
 * 2. [LoggerDefinitionParser]: UTF-8 only, NUL bytes refused, ENTITY declarations and any
 *    DOCTYPE other than RomRaider's own (external reference or plain inline DTD) refused, external
 *    entities/DTD loading/XInclude disabled; conversions only through the safe
 *    [io.github.zawa356.romlogger.core.definitions.ConversionExpression] evaluator (no code
 *    execution from XML);
 * 3. the definition must contain SSM parameters and at least one standard item must map;
 * 4. persist: the raw bytes go to `catalog-<sha256>.xml`, then the small metadata file
 *    [META_FILE] (the commit point) is replaced atomically. A crash before the metadata write
 *    leaves the old metadata pointing at the old, intact XML;
 * 5. only then the in-memory active catalog is switched, and the old XML is removed.
 *
 * Restore: metadata -> XML -> sha256 must equal the recorded fingerprint -> parse -> build.
 * Anything corrupt or mismatching yields `active() == null`; nothing is deleted (the owner can
 * re-import, and the files stay for diagnosis).
 */
class DefinitionCatalogStore(
    private val files: DefinitionFiles,
    private val clock: Clock,
    private val parser: LoggerDefinitionParser = LoggerDefinitionParser(DefinitionLimits(maxBytes = MAX_DEFINITION_BYTES)),
) : ProductCatalogStore {
    private val lock = Any()
    private var loaded = false
    private var current: ProductCatalog? = null

    /** Why the last restore produced no catalog (diagnostics, no file content). Null when fine or nothing stored. */
    @Volatile
    var restoreProblem: String? = null
        private set

    override fun active(): ProductCatalog? = synchronized(lock) {
        if (!loaded) {
            current = restore()
            loaded = true
        }
        current
    }

    override fun import(fileLabel: String, bytes: ByteArray, synthetic: Boolean): ImportResult = synchronized(lock) {
        active() // make sure the previous state is known before replacing it
        val label = sanitizeLabel(fileLabel)
        val catalog = when (val v = validate(bytes, label, clock.nowMs(), synthetic || isBundledSynthetic(bytes))) {
            is Validated.Bad -> return ImportResult.Rejected(v.reason)
            is Validated.Ok -> v.catalog
        }
        val fp = catalog.summary.fingerprint
        val oldFp = current?.summary?.fingerprint
        val xmlName = xmlName(fp)
        try {
            files.writeAtomically(xmlName, bytes)
            files.writeAtomically(META_FILE, Meta(fp, label, catalog.summary.importedAtMs, catalog.summary.synthetic).encode())
        } catch (e: Exception) {
            // The metadata still points at the old XML; remove only the new, uncommitted XML.
            if (fp != oldFp) runCatching { files.delete(xmlName) }
            return ImportResult.Rejected(tr("定義の保存に失敗しました（旧定義を維持）: {0}", e.javaClass.simpleName), storageFailed = true)
        }
        current = catalog
        restoreProblem = null
        if (oldFp != null && oldFp != fp) runCatching { files.delete(xmlName(oldFp)) }
        ImportResult.Imported(catalog)
    }

    override fun clear() = synchronized(lock) {
        val fp = current?.summary?.fingerprint ?: Meta.decode(files.read(META_FILE))?.fingerprint
        files.delete(META_FILE)
        if (fp != null) runCatching { files.delete(xmlName(fp)) }
        current = null
        loaded = true
        restoreProblem = null
    }

    private fun restore(): ProductCatalog? {
        val metaBytes = try { files.read(META_FILE) } catch (e: Exception) { restoreProblem = "metadata unreadable"; return null }
            ?: return null
        val meta = Meta.decode(metaBytes) ?: run { restoreProblem = "metadata corrupt"; return null }
        val xml = try { files.read(xmlName(meta.fingerprint)) } catch (e: Exception) { null }
            ?: run { restoreProblem = "definition file missing"; return null }
        if (LoggerDefinitionParser.sha256Hex(xml) != meta.fingerprint) { restoreProblem = "fingerprint mismatch"; return null }
        return when (val v = validate(xml, meta.label, meta.importedAtMs, meta.synthetic)) {
            is Validated.Ok -> v.catalog
            is Validated.Bad -> { restoreProblem = "stored definition no longer valid"; null }
        }
    }

    private sealed interface Validated {
        class Ok(val catalog: DefinitionProductCatalog) : Validated
        class Bad(val reason: String) : Validated
    }

    private fun validate(bytes: ByteArray, label: String, importedAtMs: Long, synthetic: Boolean): Validated {
        if (bytes.isEmpty()) return Validated.Bad(tr("定義ファイルが空です"))
        if (bytes.size > MAX_DEFINITION_BYTES) {
            return Validated.Bad(tr("定義ファイルが大きすぎます（上限 {0} MiB）", MAX_DEFINITION_BYTES / (1024 * 1024)))
        }
        val def = try {
            parser.parse(bytes.inputStream())
        } catch (e: DefinitionParseException) {
            return Validated.Bad(japaneseReason(e.message ?: ""))
        } catch (e: RuntimeException) {
            return Validated.Bad(tr("定義ファイルを読み込めません（{0}）", e.javaClass.simpleName))
        }
        if (def.parametersOf(io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder.PROTOCOL_SSM).isEmpty()) {
            return Validated.Bad(tr("SSM の項目が定義にありません"))
        }
        val catalog = DefinitionProductCatalog.build(def, label, importedAtMs, synthetic)
        if (catalog.summary.mappedParameters == 0) return Validated.Bad(tr("読み取れる ECU 項目が定義にありません"))
        return Validated.Ok(catalog)
    }

    private fun isBundledSynthetic(bytes: ByteArray): Boolean =
        runCatching { LoggerDefinitionParser.sha256Hex(bytes) == SyntheticProductDefinition.fingerprint() }.getOrDefault(false)

    /** Metadata (commit point). Small `key=value` text; label is display-only. */
    internal data class Meta(val fingerprint: String, val label: String, val importedAtMs: Long, val synthetic: Boolean) {
        fun encode(): ByteArray = buildString {
            append("meta_version=1\n")
            append("fingerprint=").append(fingerprint).append('\n')
            append("label=").append(label).append('\n')
            append("imported_at_ms=").append(importedAtMs).append('\n')
            append("synthetic=").append(synthetic).append('\n')
        }.toByteArray(Charsets.UTF_8)

        companion object {
            fun decode(bytes: ByteArray?): Meta? {
                if (bytes == null || bytes.size > 4096) return null
                val map = String(bytes, Charsets.UTF_8).lines().filter { it.isNotEmpty() }.mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
                }.toMap()
                if (map["meta_version"] != "1") return null
                val fp = map["fingerprint"]?.takeIf { FP_RE.matches(it) } ?: return null
                val at = map["imported_at_ms"]?.toLongOrNull() ?: return null
                val syn = when (map["synthetic"]) { "true" -> true; "false" -> false; else -> return null }
                return Meta(fp, map["label"] ?: "", at, syn)
            }
        }
    }

    companion object {
        /** Explicit import limit (RomRaider definitions are ~2-3 MiB). */
        const val MAX_DEFINITION_BYTES: Int = 8 * 1024 * 1024
        const val META_FILE = "active_catalog.meta"
        private val FP_RE = Regex("^[0-9a-f]{64}$")

        fun xmlName(fingerprint: String) = "catalog-$fingerprint.xml"

        internal fun sanitizeLabel(label: String): String =
            label.filter { !it.isISOControl() }.trim().take(128).ifEmpty { "definition.xml" }

        /** Maps parser messages (English, stable) to user-facing Japanese categories. */
        internal fun japaneseReason(msg: String): String {
            val m = msg.lowercase()
            val category = when {
                "larger than" in m -> tr("定義ファイルが大きすぎます")
                "entity declarations" in m || "external entities" in m -> tr("ENTITY 宣言・外部実体は許可されていません")
                "doctype" in m -> tr("DOCTYPE は RomRaider 形式の単純な宣言以外許可されていません")
                "utf-8" in m || "encoding" in m -> tr("UTF-8 の定義ファイルのみ対応しています")
                "empty" in m -> tr("定義ファイルが空です")
                "root element" in m || "no <protocol>" in m -> tr("RomRaider ロガー定義（<logger>）の形式ではありません")
                "more than" in m || "too many" in m -> tr("定義の項目数が上限を超えています")
                else -> tr("XML の構文が不正です")
            }
            return tr("{0}（{1}）", category, msg.take(120))
        }
    }
}
