package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink

/**
 * What the app uses to record over an adapter other than OpenPort/SSM (rc.7): generic OBD-II
 * and, only when the owner picked a set, manufacturer reads. Read only.
 */

/** A manufacturer definition set the owner can pick. None is verified on a vehicle. */
data class MakerSet(val id: String, val make: String, val scope: String, val published: Int, val predicted: Int)

/**
 * One item of [ObdCatalog]. [parameterId] is a product id: the StandardParameters id where the
 * meaning and unit are the same, else "ecu.obd_…" / "ecu.mfr_…".
 */
data class ObdItem(
    val parameterId: String,
    /** Unverified definitions carry their mark in the name, because the name is what reaches the Server. */
    val name: String,
    val unit: String,
    val confidence: DefinitionConfidence,
    /** False: listed for the presets' sake, always reported missing on this path (e.g. IAM). */
    val readable: Boolean,
)

interface ObdCatalog {
    val items: List<ObdItem>
    val vocabulary: ParameterCatalog
    /** sha256 hex of ids, names, units and definitions: changes whenever a recorded value could mean something else. */
    val fingerprint: String
    val makerSetId: String?
}

/** One open link to the vehicle. [read] blocks; one result per id, in order, never an older value. */
interface ObdSession : AutoCloseable {
    /** Adapter/protocol facts for the UI, no identifiers of adapter or vehicle. */
    val info: String
    /** False once the session cannot read any more; [endReason] then names why. */
    val alive: Boolean
    val endReason: String?
    fun read(parameterIds: List<String>): List<ObdValue>
}

/** Exactly one of [value] and [missingReason] (a product missing-reason string) is set. */
data class ObdValue(val parameterId: String, val value: Double?, val missingReason: String?)

/**
 * Opens one session; blocks. IOException = try again later (back-off is the caller's);
 * core's VehicleSafetyRefusedException = do not try again.
 */
fun interface ObdSessionFactory {
    fun open(): ObdSession
}

object ObdProduct {
    fun makerSets(): List<MakerSet> = TODO()

    /** Throws IllegalArgumentException for an unknown [makerSetId]. */
    fun catalog(makerSetId: String?): ObdCatalog = TODO()

    /** [openLink] opens the Bluetooth link and is called once per session; [authorization] stops all sending once revoked. */
    fun elm327(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, openLink: () -> ByteStreamLink): ObdSessionFactory = TODO()

    /** OpenPort 2.0, CAN, vehicle connected: pin 16 inside the vehicle window before opening and before every request. */
    fun openPortCan(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo): ObdSessionFactory = TODO()

    /** In-process ELM327 with a made-up car, for debug mode and tests; values are SYNTHETIC. */
    fun synthetic(catalog: ObdCatalog): ObdSessionFactory = TODO()

    /** Identifies an ELM327 adapter (`ATZ`/`ATI`), nothing sent to the vehicle. Returns its version text; closes [link]. */
    fun identifyElm327(link: ByteStreamLink): String = TODO()
}
