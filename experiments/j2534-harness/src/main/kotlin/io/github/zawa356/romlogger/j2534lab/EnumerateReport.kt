package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeProbe
import io.github.zawa356.romlogger.core.vehicle.adapter.BulkPipeSelector
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbAdapterCatalog
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbDeviceDescriptor
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind

/** One attached USB device as seen by UsbManager.deviceList (descriptor data only). */
data class EnumeratedDevice(val descriptor: UsbDeviceDescriptor, val hasPermission: Boolean)

/**
 * Builds the `enumerate` report from descriptors that the Android side copied out of
 * UsbManager.deviceList. Nothing here opens a device, requests permission or sends data.
 * Serial numbers, manufacturer/product strings and device paths are never part of the
 * input, so they cannot leak into the output ("serial" is always the literal "not_read").
 */
object EnumerateReport {
    const val OPENPORT_VID = 0x0403
    const val OPENPORT_PID = 0xCC4D

    fun lines(devices: List<EnumeratedDevice>): List<String> {
        val openports = devices.filter { it.descriptor.vendorId == OPENPORT_VID && it.descriptor.productId == OPENPORT_PID }
        val out = mutableListOf<String>()
        openports.forEachIndexed { i, d -> out += deviceJson(i, d) }
        out += Json.obj(
            "type" to "summary", "mode" to "enumerate",
            "result" to if (openports.isEmpty()) "NO_DEVICE" else "FOUND",
            "usb_devices_total" to devices.size,
            "openport_0403_cc4d" to openports.size,
            "with_permission" to openports.count { it.hasPermission },
            "actions" to "deviceList only: no requestPermission, no openDevice, no transfer",
        )
        return out
    }

    private fun deviceJson(index: Int, d: EnumeratedDevice): String {
        val desc = d.descriptor
        val pipe = when (val p = BulkPipeSelector.select(desc)) {
            is BulkPipeProbe.Found -> "if${p.selection.interfaceId} out=%02x in=%02x mps=%d".format(
                p.selection.outEndpoint.address, p.selection.inEndpoint.address, p.selection.maxPacketSize,
            )
            is BulkPipeProbe.Rejected -> "rejected: ${p.reason}"
        }
        return Json.write(linkedMapOf(
            "type" to "device", "mode" to "enumerate", "index" to index,
            "vid_pid" to desc.key,
            "kind" to UsbAdapterCatalog.classify(desc.vendorId, desc.productId).name,
            "has_permission" to d.hasPermission,
            "serial" to "not_read",
            "interfaces" to desc.interfaces.map { itf ->
                linkedMapOf(
                    "id" to itf.id,
                    "class" to "%02x".format(itf.interfaceClass),
                    "subclass" to "%02x".format(itf.interfaceSubclass),
                    "endpoints" to itf.endpoints.map { e ->
                        linkedMapOf("addr" to "%02x".format(e.address), "type" to e.type, "mps" to e.maxPacketSize)
                    },
                )
            },
            "layout" to desc.layoutSummary(),
            "bulk_pipe" to pipe,
            "openport2" to (UsbAdapterCatalog.classify(desc.vendorId, desc.productId) == VehicleAdapterKind.OPENPORT2),
        ))
    }
}
