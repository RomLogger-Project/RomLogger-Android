package io.github.zawa356.romlogger.variant

import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.vehicle.VehicleFeature

/**
 * S6: variant-supplied modules for the normal app UI (docs/progress/S6-contract.md).
 * This build (fieldTest) has no vehicle path in the normal UI: the meter/settings hide every vehicle section.
 */
object VariantModules {
    @Suppress("UNUSED_PARAMETER")
    fun vehicleFeature(graph: AppGraph): VehicleFeature? = null
}
