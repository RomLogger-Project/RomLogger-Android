package io.github.zawa356.romlogger.daily

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.KLineCapacity
import io.github.zawa356.romlogger.core.vehicle.product.KLineSetting
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticFaultMemory
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu

/** The only place the daily wiring touches S6-B's concrete classes (catalog store, synthetic ECU, K-line capacity). */
internal object DailyCatalogBridge {
    /** Size cap of an imported definition XML (the store checks it again). */
    const val MAX_IMPORT_BYTES = DefinitionCatalogStore.MAX_DEFINITION_BYTES

    fun catalogStore(files: DefinitionFiles, clock: Clock): ProductCatalogStore = DefinitionCatalogStore(files, clock)

    /** Bundled self-made SYNTHETIC definition (core resource). */
    fun syntheticDefinitionBytes(): ByteArray? = runCatching { SyntheticProductDefinition.bytes() }.getOrNull()

    /**
     * Transport to the in-process SYNTHETIC SSM ECU (data labelled SYNTHETIC by the caller), behind
     * the same read-only allowlist as the adapter path. The K-line time model makes the synthetic
     * poll rate realistic (each exchange sleeps its estimated wire time).
     */
    fun syntheticTransportFactory(clock: Clock): VehicleTransportFactory? {
        val inner = SyntheticSsmEcu.transportFactory(clock, KLineSetting(), faults = syntheticFaults) { ms -> if (ms > 0) Thread.sleep(ms) }
        return VehicleTransportFactory { AllowlistedSsmTransport(inner.open()) }
    }

    /** The codes of the synthetic ECU stay cleared until the app ends. */
    private val syntheticFaults = SyntheticFaultMemory()

    /** The same synthetic ECU with the ignition on and the engine stopped. */
    fun syntheticFaultTransport(clock: Clock): VehicleTransport =
        AllowlistedSsmTransport(SyntheticSsmEcu.transportFactory(clock, KLineSetting(), atRest = true, faults = syntheticFaults) { ms -> if (ms > 0) Thread.sleep(ms) }.open())

    /** Expected cycles per second of [ids] without a fixed rate. */
    fun fastestHz(binding: SsmDefinitionBinding, ids: List<String>, continuous: Boolean = false): Double =
        if (continuous) KLineCapacity.continuousHz(binding, ids) else KLineCapacity.fastestHz(binding, ids)

    /** The rate a link is judged against after a remote switch. */
    fun expectedHz(binding: SsmDefinitionBinding, ids: List<String>, targetHz: Double): Double = KLineCapacity.expectedHz(binding, ids, targetHz)

    /** Items that take turns when there is no fixed rate. */
    val slowParameters: Set<String> get() = KLineCapacity.SLOW_PARAMETERS

    /** K-line capacity refusal (Japanese, user facing) for [ids] at [targetHz], or null. */
    fun kLineRefusal(binding: SsmDefinitionBinding, ids: List<String>, targetHz: Double): String? =
        KLineCapacity.refusal(binding, ids, targetHz)
}
