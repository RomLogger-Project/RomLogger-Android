package io.github.zawa356.romlogger.variant

import io.github.zawa356.romlogger.AppGraph
import io.github.zawa356.romlogger.daily.DailyVehicleFeature
import io.github.zawa356.romlogger.vehicle.VehicleFeature

/**
 * S6: variant-supplied modules for the normal app UI (docs/progress/S6-contract.md).
 * The daily build supplies the read-only ECU path of the product candidate.
 */
object VariantModules {
    fun vehicleFeature(graph: AppGraph): VehicleFeature? = DailyVehicleFeature(graph)
}
