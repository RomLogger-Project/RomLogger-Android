package io.github.zawa356.romlogger.j2534lab.bt

import io.github.zawa356.romlogger.j2534.stream.BleUartProfiles
import io.github.zawa356.romlogger.j2534.stream.GattServiceInfo
import io.github.zawa356.romlogger.j2534lab.Json
import java.security.MessageDigest
import java.util.UUID

/** Radio type as reported by the platform. */
enum class BtType { CLASSIC, LE, DUAL, UNKNOWN }

/** How to talk to a device. */
enum class BtLinkKind { SPP, BLE }

/**
 * One Bluetooth device as seen by the harness. [address] and [name] stay in memory: only
 * [BtReport] turns a device into output, and it writes neither of them.
 */
class BtDevice(
    val address: String,
    val name: String?,
    val type: BtType,
    val bonded: Boolean,
    /** Seen by the BLE scan of this listing. */
    val scanned: Boolean = false,
    /** Cached SDP services (bonded) and advertised services (scan). */
    val services: Set<UUID> = emptySet(),
) {
    val hint: String? get() = BtReport.vendorHint(name)
    val profileId: String? get() = BleUartProfiles.matching(services)?.id

    /** Something suggests an OBD adapter. Others are only listed when bonded, and only contacted with an explicit force. */
    val looksLikeObd: Boolean get() = hint != null || profileId != null
    val hasSpp: Boolean get() = BtReport.SPP_UUID in services

    override fun toString(): String = "BtDevice($type)" // never the address or name
}

/** `bt-list` / `bt-connect` logic without Android types. */
object BtReport {
    /** Well-known Serial Port Profile service class. */
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    /** Fixed words looked for in names (lower case). Only the matched word is reported. */
    private val HINTS = listOf("veepeak", "obdlink", "obd", "elm327", "vgate", "icar", "vlink", "v-link", "viecar", "carista", "konnwei")

    fun vendorHint(name: String?): String? {
        val n = name?.lowercase() ?: return null
        return HINTS.firstOrNull { it in n }
    }

    /**
     * Short id that lets the owner recognise a device between runs. [salt] is random per
     * installation: an unsalted hash of a 48-bit address could be reversed by trying all.
     */
    fun shortId(salt: ByteArray, address: String): String =
        MessageDigest.getInstance("SHA-256").run { update(salt); digest(address.uppercase().toByteArray()) }
            .take(3).joinToString("") { "%02x".format(it) }

    /** Joins bonded and scanned sightings of one address; order is stable for equal input. */
    fun merge(bonded: List<BtDevice>, scanned: List<BtDevice>, salt: ByteArray): List<BtDevice> =
        (bonded + scanned).groupBy { it.address.uppercase() }.values.map { same ->
            BtDevice(
                address = same.first().address,
                name = same.firstNotNullOfOrNull { it.name },
                type = same.map { it.type }.firstOrNull { it != BtType.UNKNOWN } ?: BtType.UNKNOWN,
                bonded = same.any { it.bonded },
                scanned = same.any { it.scanned },
                services = same.flatMap { it.services }.toSet(),
            )
        }.filter { it.bonded || it.looksLikeObd }
            .sortedWith(compareBy<BtDevice>({ !it.looksLikeObd }, { !it.bonded }, { shortId(salt, it.address) }, { it.address }))

    /** Device lines and the summary. [scannedTotal] counts all addresses the scan saw, null = no scan. */
    fun listLines(devices: List<BtDevice>, salt: ByteArray, scannedTotal: Int?, scanNote: String? = null): List<String> {
        val out = devices.mapIndexed { i, d ->
            Json.obj(
                "type" to "device", "mode" to "bt-list", "index" to i,
                "id" to shortId(salt, d.address),
                "bonded" to d.bonded, "scanned" to d.scanned,
                "radio" to d.type.name.lowercase(),
                "obd_like" to d.looksLikeObd, "vendor_hint" to d.hint,
                "spp" to d.hasSpp, "ble_profile" to d.profileId,
                "default_link" to defaultLink(d).name.lowercase(),
                "name" to "not_reported", "address" to "not_reported",
            )
        }
        return out + Json.obj(
            "type" to "summary", "mode" to "bt-list",
            "result" to if (devices.any { it.looksLikeObd }) "FOUND" else "NO_OBD_LIKE",
            "listed" to devices.size, "obd_like" to devices.count { it.looksLikeObd }, "bonded" to devices.count { it.bonded },
            "scan" to (scannedTotal != null), "scan_devices_total" to scannedTotal, "scan_note" to scanNote,
            "actions" to "bonded list and optional scan only: no connection, no pairing",
        )
    }

    /** SPP needs a bond; a dual adapter is reached over SPP once it is paired, as its Android manual describes. */
    fun defaultLink(d: BtDevice): BtLinkKind = when {
        d.type == BtType.LE -> BtLinkKind.BLE
        d.bonded && (d.type != BtType.UNKNOWN || d.hasSpp) -> BtLinkKind.SPP
        d.scanned -> BtLinkKind.BLE
        else -> BtLinkKind.SPP
    }

    /** Outcome of resolving the `index`, `link` and `force` extras against the last listing. */
    sealed interface Choice {
        data class Connect(val device: BtDevice, val link: BtLinkKind) : Choice
        data class Refused(val result: String, val detail: String) : Choice
    }

    fun choose(listing: List<BtDevice>?, index: Int, link: String?, force: Boolean): Choice {
        if (listing == null) return Choice.Refused("LIST_FIRST", "run bt-list in this process first; an index refers to that list")
        val d = listing.getOrNull(index) ?: return Choice.Refused("BAD_INDEX", "index must be 0..${listing.size - 1}")
        if (!d.looksLikeObd && !force) return Choice.Refused("NOT_OBD_LIKE", "no OBD hint; --ez force true to connect anyway")
        val kind = when (link) {
            null, "auto" -> defaultLink(d)
            "spp" -> BtLinkKind.SPP
            "ble" -> BtLinkKind.BLE
            else -> return Choice.Refused("BAD_LINK", "link must be auto, spp or ble")
        }
        if (kind == BtLinkKind.SPP && !d.bonded) return Choice.Refused("NOT_BONDED", "pair the adapter in the system settings first")
        return Choice.Connect(d, kind)
    }

    /** Service and characteristic layout for an unrecognised BLE adapter (UUIDs and properties only). */
    fun gattLayout(services: List<GattServiceInfo>): List<String> = services.map { s ->
        short(s.uuid) + ":" + s.characteristics.joinToString(",") { c ->
            short(c.uuid) + "/" + listOfNotNull(
                "w".takeIf { c.canWrite }, "W".takeIf { c.canWriteNoResponse },
                "n".takeIf { c.canNotify }, "i".takeIf { c.canIndicate },
            ).joinToString("")
        }
    }

    private fun short(u: UUID): String {
        val s = u.toString()
        return if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) s.substring(4, 8) else s
    }
}
