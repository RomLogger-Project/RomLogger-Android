package io.github.zawa356.romlogger.daily

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalogStore

/**
 * The only place the daily wiring touches S6-B's concrete classes (definition catalog store,
 * synthetic SSM ECU, K-line capacity). Everything else codes against ProductCatalogContract.
 */
internal object DailyCatalogBridge {
    /** Size cap of an imported definition XML (S6-B's store applies its own cap too). */
    const val MAX_IMPORT_BYTES = 8 * 1024 * 1024

    fun catalogStore(files: DefinitionFiles, clock: Clock): ProductCatalogStore =
        InterimCatalogStore(files, clock)

    /** Bundled self-made SYNTHETIC definition (core resource), or null when it is not bundled. */
    fun syntheticDefinitionBytes(): ByteArray? =
        DailyCatalogBridge::class.java.getResourceAsStream(SYNTHETIC_RESOURCE)?.use { it.readBytes() }

    /** Transport to the in-process SYNTHETIC SSM ECU; null when this build has none. */
    @Suppress("UNUSED_PARAMETER")
    fun syntheticTransportFactory(clock: Clock): VehicleTransportFactory? = null

    /** K-line capacity refusal (Japanese, user facing) for [binding] at [targetHz], or null. */
    fun kLineRefusal(binding: SsmDefinitionBinding, targetHz: Double): String? {
        val n = binding.addresses.size
        if (n > MAX_ECU_ITEMS) return "ECU 項目が多すぎます（$n > $MAX_ECU_ITEMS）"
        if (targetHz > MAX_HZ) return "取得周期が高すぎます（${targetHz} Hz > $MAX_HZ Hz）"
        return null
    }

    private const val MAX_ECU_ITEMS = 20
    private const val MAX_HZ = 20.0
    private const val SYNTHETIC_RESOURCE = "/io/github/zawa356/romlogger/core/vehicle/product/synthetic_product_definition.xml"
}
