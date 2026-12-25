package io.github.zawa356.romlogger.vehicle.obd

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.j2534.product.MakerSet
import io.github.zawa356.romlogger.j2534.product.ObdCatalog
import io.github.zawa356.romlogger.j2534.product.ObdSessionFactory
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink

/**
 * The entry points of `ObdProduct` (:j2534) as the app uses them. Implemented by the product source set
 * (src/product), like every path to a real vehicle; tests use a fake.
 */
interface ObdBackend {
    fun makerSets(): List<MakerSet>
    fun catalog(makerSetId: String?): ObdCatalog
    /** The set whose items come from the owner's logger definition ([MakerSet.fromDefinitionFile]). */
    fun ssmOverCan(definition: ProductCatalog?): ObdCatalog
    fun elm327(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, openLink: () -> ByteStreamLink): ObdSessionFactory
    fun openPortCan(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo): ObdSessionFactory
    /** [atRest]: the made-up car stands with its engine off. */
    fun synthetic(catalog: ObdCatalog, atRest: Boolean = false): ObdSessionFactory
    /** Sources and licences of the manufacturer definitions. */
    fun definitionSources(): String
    fun identifyElm327(link: ByteStreamLink): String
}
