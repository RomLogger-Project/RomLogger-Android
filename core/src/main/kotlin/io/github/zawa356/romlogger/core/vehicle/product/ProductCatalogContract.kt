package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse

/**
 * S6 shared contract between S6-B (definition catalog, implements these) and S6-C (wiring,
 * consumes them). See docs/progress/S6-contract.md. Product parameter IDs are the standard
 * vocabulary (StandardParameters ecu.*) for the 12 items the presets use and "ecu." + definition ID
 * for every other item ([DefinitionItems]); addresses never leave the catalog.
 */

/** Byte storage of the app's private catalog directory (Android: filesDir/definitions; tests: memory). */
interface DefinitionFiles {
    fun read(name: String): ByteArray?
    /** Replaces [name] atomically (temp file + rename); throws on failure, the old content stays. */
    fun writeAtomically(name: String, bytes: ByteArray)
    fun delete(name: String)
}

/** Why a standard ECU item cannot be read with the active catalog (shown to the user). */
enum class UnsupportedReason {
    /** No unique definition parameter with the item's name and unit. */
    NOT_IN_DEFINITION,
    /** Found, but the conversion/storage type is not supported by the safe evaluator. */
    CONVERSION_UNSUPPORTED,
    /** ECU-specific item and the connected ECU ID is unknown or has no address in the definition. */
    ECU_ID_MISMATCH,
    /** ECU init capability bit is clear. */
    NOT_SUPPORTED_BY_ECU,
    /** More than one definition parameter matches; never guessed. */
    AMBIGUOUS,
    /** Item of the transmission control unit, which did not answer or was not asked yet. */
    TRANSMISSION_NOT_SEEN,
}

enum class CatalogItemKind { STANDARD, ECU_SPECIFIC, CALCULATED, SWITCH }

/** One ECU item offered by the catalog. [available] false = listed with [unsupported]. */
data class CatalogItem(
    val parameterId: String,
    val name: String,
    val unit: String,
    val kind: CatalogItemKind,
    val available: Boolean,
    val unsupported: UnsupportedReason? = null,
    val detail: String? = null,
    /** Read from the transmission control unit, not from the engine ECU. */
    val transmission: Boolean = false,
    /** Addresses to read: each costs time in every cycle. Null = decided by the ECU. */
    val addresses: Int? = null,
)

data class GaugeHint(val min: Double?, val max: Double?, val decimals: Int)

data class CatalogSummary(
    /** sha256 hex of the raw XML bytes. */
    val fingerprint: String,
    val version: String?,
    /** File name the owner picked (display only), or "synthetic". */
    val fileLabel: String,
    val importedAtMs: Long,
    val totalParameters: Int,
    val mappedParameters: Int,
    val skippedEntries: Int,
    val synthetic: Boolean,
)

/** Active, validated catalog (in memory; rebuilt from [DefinitionFiles] at process start). */
interface ProductCatalog {
    val summary: CatalogSummary
    val definition: LoggerDefinition

    /** Every engine ECU item with its availability for this definition (before any ECU init). */
    fun items(): List<CatalogItem>

    /** Like [items], judged for the connected ECU: its ROM ID and capability bits decide what is available. */
    fun items(init: SsmInitResponse?): List<CatalogItem>

    /**
     * Named item -> the other item of [items] that this ECU is asked for in its place ("ecu.iam" ->
     * "ecu.E31"). [items] of the connected ECU leaves the second one out, although it can be read.
     */
    fun standIns(init: SsmInitResponse): Map<String, String>

    /** Scale the definition suggests for a gauge and the decimals of its display format; null for an unknown item. */
    fun gauge(parameterId: String): GaugeHint?

    /** Profile/remote-plan vocabulary: only items that can be bound. */
    fun vocabulary(): ParameterCatalog

    /**
     * Binds [standardIds]. [init] (null before the first ECU init) selects ECU-specific
     * addresses by its ROM ID and supplies capability bits. Addresses and statuses are keyed
     * by the standard IDs. Unbound IDs get a status with the reason, never an address.
     */
    fun bind(standardIds: List<String>, init: SsmInitResponse?): SsmDefinitionBinding
}

/** Result of an import: the new catalog is active only on [Imported]; otherwise the old one stays. */
sealed interface ImportResult {
    data class Imported(val catalog: ProductCatalog) : ImportResult
    /** [reason] user-facing Japanese text (size, syntax, DOCTYPE/external entity, no SSM items...). */
    data class Rejected(
        val reason: String,
        /** The definition is fine, but could not be stored (e.g. storage full): worth trying again. */
        val storageFailed: Boolean = false,
    ) : ImportResult
}

/** Persists and restores the active catalog (S6-B implements: DefinitionCatalogStore). */
interface ProductCatalogStore {
    /** Active catalog or null. Loads from storage on first call; a corrupt file yields null + the old one is not deleted. */
    fun active(): ProductCatalog?
    fun import(fileLabel: String, bytes: ByteArray, synthetic: Boolean = false): ImportResult
    fun clear()
}
