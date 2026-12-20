package io.github.zawa356.romlogger.usb

import android.hardware.usb.UsbDevice
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbDeviceDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbEndpointDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleLinkAssessment
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleLinkAssessor

/**
 * Transport-side helper (S2-A): copies the vendor/product ID and the interface/endpoint
 * layout of a [UsbDevice] into the JVM-testable core descriptor. It does not open the
 * device, claim interfaces or transfer data, and it never reads the serial number,
 * manufacturer or product strings (those need a connection on API 29+ and may identify
 * the owner's hardware).
 *
 * Intended use: the attach/permission code (S2-C) calls [assess] after permission to show
 * whether the adapter looks usable, and logs [UsbDeviceDescriptor.layoutSummary] for the
 * first hardware check (docs/research/s2-openport-adoption.md §8).
 */
object UsbDescriptorMapper {
    fun toDescriptor(device: UsbDevice): UsbDeviceDescriptor =
        UsbDeviceDescriptor(
            vendorId = device.vendorId,
            productId = device.productId,
            interfaces = (0 until device.interfaceCount).map { i ->
                val itf = device.getInterface(i)
                UsbInterfaceDescriptor(
                    id = itf.id,
                    interfaceClass = itf.interfaceClass,
                    interfaceSubclass = itf.interfaceSubclass,
                    endpoints = (0 until itf.endpointCount).map { e ->
                        val ep = itf.getEndpoint(e)
                        UsbEndpointDescriptor(ep.address, ep.type, ep.maxPacketSize)
                    },
                )
            },
        )

    fun assess(device: UsbDevice?, hasPermission: Boolean): VehicleLinkAssessment =
        VehicleLinkAssessor.assess(device?.let(::toDescriptor), hasPermission)
}
