package io.github.zawa356.romlogger.core.vehicle.adapter

/**
 * USB-side identification of a vehicle interface, kept free of Android types so it can
 * be tested on the JVM. The app maps `android.hardware.usb.UsbDevice` into
 * [UsbDeviceDescriptor] (vendor/product ID and interface/endpoint layout only; serial
 * numbers and names are never read).
 *
 * Detection only says *what kind of adapter this probably is*. It never opens the device
 * and never sends bytes; whether a transport for that kind exists is decided by
 * [VehicleAdapterRegistry].
 */
enum class VehicleAdapterKind {
    /** Synthetic SSM ECU in process (no USB). */
    MOCK,

    /** Tactrix OpenPort 2.0 (or a compatible clone) enumerating as CDC-ACM. */
    OPENPORT2,

    /** FTDI FT232R based KKL (K-Line) cable. */
    KKL_FTDI,

    /** Not a known vehicle interface. */
    UNKNOWN,
}

data class UsbEndpointDescriptor(
    /** bEndpointAddress including the direction bit (0x80 = IN). */
    val address: Int,
    /** bmAttributes transfer type: 0 control, 1 isochronous, 2 bulk, 3 interrupt. */
    val type: Int,
    val maxPacketSize: Int,
) {
    val isIn: Boolean get() = (address and DIR_IN) != 0
    val isBulk: Boolean get() = type == TYPE_BULK

    companion object {
        const val DIR_IN = 0x80
        const val TYPE_BULK = 2
        const val TYPE_INTERRUPT = 3
    }
}

data class UsbInterfaceDescriptor(
    val id: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val endpoints: List<UsbEndpointDescriptor>,
) {
    companion object {
        const val CLASS_CDC_COMM = 0x02
        const val CLASS_CDC_DATA = 0x0A
        const val CLASS_VENDOR_SPECIFIC = 0xFF
    }
}

data class UsbDeviceDescriptor(
    val vendorId: Int,
    val productId: Int,
    val interfaces: List<UsbInterfaceDescriptor>,
) {
    /** Identification string for logs: VID:PID only. */
    val key: String get() = "%04x:%04x".format(vendorId, productId)

    /** Layout summary that is safe to log (no serial, no names). */
    fun layoutSummary(): String = interfaces.joinToString(prefix = "$key [", postfix = "]") { itf ->
        val eps = itf.endpoints.joinToString(",") { e ->
            "%02x/%s/%d".format(e.address, typeName(e.type), e.maxPacketSize)
        }
        "if${itf.id} class=%02x sub=%02x eps=($eps)".format(itf.interfaceClass, itf.interfaceSubclass)
    }

    private fun typeName(t: Int) = when (t) { 0 -> "ctrl"; 1 -> "iso"; 2 -> "bulk"; 3 -> "intr"; else -> "?" }
}

/**
 * Known VID/PID pairs. Sources (public, not verified on the owner's clone yet):
 * OpenPort 2.0 0403:CC4D (several third-party sources agree). CC4B/CC4C are UNVERIFIED:
 * only third-party reverse-engineering notes list them (docs/research/s2-openport-adoption.md
 * §5.3). Every OPENPORT2 result is UNSUPPORTED, so a wrong match sends nothing.
 * FTDI FT232R 0403:6001 for KKL cables. Clones may differ; that is an open hardware check.
 */
object UsbAdapterCatalog {
    const val VID_FTDI = 0x0403
    val OPENPORT2_PIDS: Set<Int> = setOf(0xCC4B, 0xCC4C, 0xCC4D)
    const val PID_FT232R = 0x6001

    fun classify(vendorId: Int, productId: Int): VehicleAdapterKind = when {
        vendorId == VID_FTDI && productId in OPENPORT2_PIDS -> VehicleAdapterKind.OPENPORT2
        vendorId == VID_FTDI && productId == PID_FT232R -> VehicleAdapterKind.KKL_FTDI
        else -> VehicleAdapterKind.UNKNOWN
    }
}

/** The bulk pipe a future transport would claim. */
data class BulkPipeSelection(
    val interfaceId: Int,
    val inEndpoint: UsbEndpointDescriptor,
    val outEndpoint: UsbEndpointDescriptor,
) {
    val maxPacketSize: Int get() = minOf(inEndpoint.maxPacketSize, outEndpoint.maxPacketSize)
}

sealed interface BulkPipeProbe {
    data class Found(val selection: BulkPipeSelection) : BulkPipeProbe
    data class Rejected(val reason: String) : BulkPipeProbe
}

/**
 * Picks the data interface with exactly one bulk IN and one bulk OUT endpoint.
 * For CDC-ACM devices (OpenPort 2.0 per public notes: CDC comm IF with an interrupt IN,
 * plus a CDC data IF with 64-byte bulk IN/OUT) a CDC data class interface is preferred.
 * Several equally good candidates are rejected instead of guessed.
 */
object BulkPipeSelector {
    fun select(device: UsbDeviceDescriptor): BulkPipeProbe {
        if (device.interfaces.isEmpty()) return BulkPipeProbe.Rejected("no interfaces")
        val candidates = device.interfaces.mapNotNull { itf ->
            val bulkIn = itf.endpoints.filter { it.isBulk && it.isIn }
            val bulkOut = itf.endpoints.filter { it.isBulk && !it.isIn }
            if (bulkIn.size == 1 && bulkOut.size == 1) itf to BulkPipeSelection(itf.id, bulkIn[0], bulkOut[0]) else null
        }
        if (candidates.isEmpty()) return BulkPipeProbe.Rejected("no interface with exactly one bulk IN and one bulk OUT endpoint")
        val cdcData = candidates.filter { it.first.interfaceClass == UsbInterfaceDescriptor.CLASS_CDC_DATA }
        val pick = when {
            cdcData.size == 1 -> cdcData[0]
            cdcData.isEmpty() && candidates.size == 1 -> candidates[0]
            else -> return BulkPipeProbe.Rejected("ambiguous: ${candidates.size} bulk interface candidates")
        }
        val sel = pick.second
        if (sel.maxPacketSize <= 0) return BulkPipeProbe.Rejected("invalid max packet size")
        return BulkPipeProbe.Found(sel)
    }
}

/** What the app can tell the user about the vehicle interface, before any traffic. */
sealed interface VehicleLinkAssessment {
    data object NoDevice : VehicleLinkAssessment
    data class UnknownDevice(val deviceKey: String) : VehicleLinkAssessment
    data class PermissionRequired(val kind: VehicleAdapterKind) : VehicleLinkAssessment
    data class NoUsablePipe(val kind: VehicleAdapterKind, val reason: String) : VehicleLinkAssessment

    /** Known adapter with a usable bulk pipe, but no accepted transport: UNSUPPORTED. */
    data class TransportUnsupported(val kind: VehicleAdapterKind, val pipe: BulkPipeSelection) : VehicleLinkAssessment
}

/**
 * Pure decision from the attach/permission facts (gathered by the app's USB attach code)
 * to an assessment. Interface layout can only be read after permission, so a missing
 * permission is reported before the pipe check. No state "ready" exists yet because no
 * USB transport is accepted in Sprint 2.
 */
object VehicleLinkAssessor {
    fun assess(device: UsbDeviceDescriptor?, hasPermission: Boolean): VehicleLinkAssessment {
        if (device == null) return VehicleLinkAssessment.NoDevice
        val kind = UsbAdapterCatalog.classify(device.vendorId, device.productId)
        if (kind == VehicleAdapterKind.UNKNOWN) return VehicleLinkAssessment.UnknownDevice(device.key)
        if (!hasPermission) return VehicleLinkAssessment.PermissionRequired(kind)
        return when (val p = BulkPipeSelector.select(device)) {
            is BulkPipeProbe.Rejected -> VehicleLinkAssessment.NoUsablePipe(kind, p.reason)
            is BulkPipeProbe.Found -> VehicleLinkAssessment.TransportUnsupported(kind, p.selection)
        }
    }
}
