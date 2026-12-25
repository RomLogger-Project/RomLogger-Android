package io.github.zawa356.romlogger.j2534.stream

import java.util.UUID

/** What a [BleUartProfile] rests on. None of the profiles has been tried by this project. */
enum class ProfileCertainty {
    /** The adapter's manufacturer publishes the UUIDs and their roles. */
    VENDOR_DOCUMENTED,

    /** A third party reports having used it with the named adapter. */
    REPORTED_WORKING,

    /** Listed by third parties, without a successful exchange or with conflicting results. */
    REPORTED_ONLY,
}

/** A "serial port over GATT" service: [rx] carries adapter-to-host data, [tx] host-to-adapter. */
data class BleUartProfile(
    val id: String,
    val service: UUID,
    val rx: UUID,
    val tx: UUID,
    val certainty: ProfileCertainty,
    val reportedOn: String,
    val source: String,
)

/** The characteristics to use. [rolesFromProperties]: the table's roles did not fit this device and its properties decided. */
data class BleUartSelection(
    val profile: BleUartProfile,
    val rx: GattCharacteristicInfo,
    val tx: GattCharacteristicInfo,
    val rolesFromProperties: Boolean,
)

/**
 * Publicly reported UART-style services of ELM327-class BLE adapters
 * (docs/research/j2534-compat/links.md has the evidence). There is no standard profile for
 * this, so only known services are used; an unknown service is never written to.
 */
object BleUartProfiles {
    /** Bluetooth SIG base UUID with a 16-bit short form. */
    fun uuid16(short: Int): UUID {
        require(short in 0..0xFFFF) { "16-bit UUID" }
        return UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(short))
    }

    private val VGATE_CHARACTERISTIC: UUID = UUID.fromString("bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")

    private const val VGATE_SOURCE = "https://stackoverflow.com/questions/61427535"

    /** In order of preference when a device offers more than one. */
    @JvmField
    val ALL: List<BleUartProfile> = listOf(
        BleUartProfile("fff0", uuid16(0xFFF0), rx = uuid16(0xFFF1), tx = uuid16(0xFFF2),
            ProfileCertainty.VENDOR_DOCUMENTED, "OBDLink CX (vendor); Veepeak OBDCheck BLE+ (user report)",
            "https://support.obdlink.com/support/solutions/articles/43000746707-obdlink-cx-adapter-notes ; " +
                "https://github.com/rubenmuehlhans/esphome-obd2-ble"),
        BleUartProfile("vgate", UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2"),
            rx = VGATE_CHARACTERISTIC, tx = VGATE_CHARACTERISTIC,
            ProfileCertainty.REPORTED_WORKING, "Vgate iCar Pro BLE (generic BLE terminal)", VGATE_SOURCE),
        BleUartProfile("18f0", uuid16(0x18F0), rx = uuid16(0x2AF0), tx = uuid16(0x2AF1),
            ProfileCertainty.REPORTED_ONLY, "Vgate iCar Pro BLE (write accepted, no reply seen)", VGATE_SOURCE),
        BleUartProfile("ffe0", uuid16(0xFFE0), rx = uuid16(0xFFE1), tx = uuid16(0xFFE1),
            ProfileCertainty.REPORTED_ONLY, "HM-10 style modules; listed as a Veepeak variant",
            "https://github.com/rubenmuehlhans/esphome-obd2-ble"),
    )

    /** The profile whose service a scan record or service list mentions, or null. */
    fun matching(services: Collection<UUID>): BleUartProfile? = ALL.firstOrNull { it.service in services }

    /**
     * First profile of [profiles] that [services] can satisfy. Within a known service the
     * table's roles are checked against the characteristic properties. When they do not fit
     * (clones are reported to differ) the roles come from the properties, but only if exactly
     * one characteristic can notify and exactly one can be written.
     */
    fun select(services: List<GattServiceInfo>, profiles: List<BleUartProfile> = ALL): BleUartSelection? {
        for (p in profiles) for (s in services) {
            if (s.uuid != p.service) continue
            val rx = s.characteristics.firstOrNull { it.uuid == p.rx && it.canReceive }
            val tx = s.characteristics.firstOrNull { it.uuid == p.tx && it.canSend }
            if (rx != null && tx != null) return BleUartSelection(p, rx, tx, rolesFromProperties = false)
            val onlyRx = s.characteristics.singleOrNull { it.canReceive } ?: continue
            val onlyTx = s.characteristics.singleOrNull { it.canSend } ?: continue
            return BleUartSelection(p, onlyRx, onlyTx, rolesFromProperties = true)
        }
        return null
    }

    private val GattCharacteristicInfo.canReceive get() = canNotify || canIndicate
    private val GattCharacteristicInfo.canSend get() = canWrite || canWriteNoResponse
}
