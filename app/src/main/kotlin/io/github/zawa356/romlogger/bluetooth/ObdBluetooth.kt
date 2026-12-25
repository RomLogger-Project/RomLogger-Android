package io.github.zawa356.romlogger.bluetooth

import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.j2534.stream.BleUartProfiles
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.obd.LinkGuard
import java.util.UUID

enum class BtRadio { CLASSIC, LE, DUAL, UNKNOWN }

enum class BtLinkKind { CLASSIC, BLE }

/** [address] and [name] stay on the device: never logged, stored records and the Server never see them. */
class BtDevice(val address: String, val name: String?, val radio: BtRadio, val paired: Boolean, val services: Set<UUID> = emptySet()) {
    /** Whether an unpaired device found by a scan is worth offering. */
    val looksLikeObd: Boolean
        get() = BleUartProfiles.matching(services) != null || name?.lowercase()?.let { n -> HINTS.any { it in n } } == true

    override fun toString(): String = "BtDevice($radio, paired=$paired)"

    companion object {
        /** Well-known Serial Port Profile. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        private val HINTS = listOf("veepeak", "obd", "elm327", "vgate", "icar", "vlink", "v-link", "viecar", "carista", "konnwei")
    }
}

/** What keeps Bluetooth from being used now. */
enum class BtProblem(private val japanese: String) {
    NO_BLUETOOTH("この端末では Bluetooth を使えません"),
    NO_PERMISSION("Bluetooth の使用が許可されていません"),
    OFF("Bluetooth がオフです"),
    ;

    val text: String get() = tr(japanese)
}

/** Without Android types, so that the vehicle path can be tested with a fake. */
interface ObdBluetooth {
    /** Asks for nothing and switches nothing on. */
    fun problem(): BtProblem?
    fun paired(): List<BtDevice>
    /** Blocks for at most [seconds]; the devices that look like an adapter. Throws IOException when it could not run. */
    fun scan(seconds: Int): List<BtDevice>
    /** Blocks (bounded). Never pairs. What a stop has to close is handed to [guard] first. Messages name no device. */
    fun open(address: String, kind: BtLinkKind, guard: LinkGuard): ByteStreamLink
}

object BtPolicy {
    /** Classic needs a paired device. [device] null = not among the paired ones. */
    fun linkKind(device: BtDevice?, choice: BluetoothLinkChoice): BtLinkKind = when (choice) {
        BluetoothLinkChoice.CLASSIC -> BtLinkKind.CLASSIC
        BluetoothLinkChoice.BLE -> BtLinkKind.BLE
        BluetoothLinkChoice.AUTO -> when {
            device == null || !device.paired -> BtLinkKind.BLE
            device.radio == BtRadio.CLASSIC || device.radio == BtRadio.DUAL -> BtLinkKind.CLASSIC
            device.radio == BtRadio.UNKNOWN && BtDevice.SPP_UUID in device.services -> BtLinkKind.CLASSIC
            else -> BtLinkKind.BLE
        }
    }

    /** Before Android 12 only a scan needs a runtime permission (location). */
    fun permissions(sdkInt: Int, scan: Boolean): List<String> = when {
        sdkInt >= 31 -> if (scan) listOf(CONNECT, SCAN) else listOf(CONNECT)
        scan -> listOf(FINE_LOCATION)
        else -> emptyList()
    }

    private const val CONNECT = "android.permission.BLUETOOTH_CONNECT"
    private const val SCAN = "android.permission.BLUETOOTH_SCAN"
    private const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
}
