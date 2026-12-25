package io.github.zawa356.romlogger.daily

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.j2534.product.ObdCatalog
import io.github.zawa356.romlogger.j2534.product.ObdProduct
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.vehicle.obd.ObdBackend

/** The only place of the app that creates OBD sessions. */
internal object ProductObdBackend : ObdBackend {
    override fun makerSets() = ObdProduct.makerSets()
    override fun catalog(makerSetId: String?) = ObdProduct.catalog(makerSetId)
    override fun ssmOverCan(definition: ProductCatalog?) = ObdProduct.ssmOverCan(definition)
    override fun elm327(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, openLink: () -> ByteStreamLink) =
        ObdProduct.elm327(catalog, authorization, openLink)
    override fun openPortCan(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo) =
        ObdProduct.openPortCan(catalog, authorization, clock, openUsb)
    override fun synthetic(catalog: ObdCatalog, atRest: Boolean) = ObdProduct.synthetic(catalog, atRest)
    override fun definitionSources() = ObdProduct.definitionSources()
    override fun identifyElm327(link: ByteStreamLink) = ObdProduct.identifyElm327(link)
}
