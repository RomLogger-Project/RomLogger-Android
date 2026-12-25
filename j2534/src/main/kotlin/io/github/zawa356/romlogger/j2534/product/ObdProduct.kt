package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Exception
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.elm327.J1939Parameters
import io.github.zawa356.romlogger.j2534.maker.ManufacturerCatalog
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/**
 * What the app uses to record over an adapter other than OpenPort/SSM (rc.7): generic OBD-II
 * and, only when the owner picked a set, manufacturer reads. Read only, except that [ObdSession.faults]
 * can clear trouble codes under the conditions of core's `clearFaults`.
 */

/** A manufacturer definition set the owner can pick. None is verified on a vehicle. */
data class MakerSet(val id: String, val make: String, val scope: String, val published: Int, val predicted: Int,
    /** Its items come from the definition file the owner loaded, so nothing is known about their number here. */
    val fromDefinitionFile: Boolean = false,
    /** None of its items can be read through an OpenPort. */
    val elm327Only: Boolean = false)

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

    /** Items that change slowly, for [ObdReadSchedule]. */
    val slow: Set<String> get() = emptySet()
}

/**
 * One open link to the vehicle. [read] blocks; one result per id, in order, never an older value.
 *
 * Reading slow items less often is the caller's choice of ids per call ([ObdReadSchedule]). As in
 * SsmEcuSource, an item that was not asked for in a turn is neither a value nor missing, it is left
 * out of that observation; missing means that reading it was wanted and failed.
 *
 * [alive] is about the link, not the ECU: with the ignition off every value is missing and the
 * session stays alive. The caller counts such reads (SsmEcuSource: maxConsecutiveFailedCycles).
 *
 * [read] and the other members are for one thread, [close] for any; it ends a blocked [read].
 */
interface ObdSession : AutoCloseable {
    /** Adapter/protocol facts for the UI, no identifiers of adapter or vehicle. */
    val info: String
    /** False once the session cannot read any more; [endReason] then names why. */
    val alive: Boolean
    val endReason: String?
    fun read(parameterIds: List<String>): List<ObdValue>

    /**
     * The same in parts, each handed over as soon as it is read: a cycle over K-line takes seconds, so
     * its values need times of their own. A part covers about [PART_MS] or one request if that takes
     * longer; an item made of two values has both from one part. [onPart] runs on the calling thread.
     */
    fun read(parameterIds: List<String>, onPart: (List<ObdValue>) -> Unit) = onPart(read(parameterIds))

    /** Trouble codes of this vehicle, for the thread of [read]; null = not over this kind of link. After a clear the session is over. */
    val faults: FaultLink? get() = null

    /** Those of [parameterIds] that this vehicle offers over this link; reading any other one sends nothing. */
    fun readable(parameterIds: List<String>): Set<String> = parameterIds.toSet()

    companion object {
        const val PART_MS = 100L
    }
}

/** Exactly one of [value] and [missingReason] (a product missing-reason string) is set. */
data class ObdValue(val parameterId: String, val value: Double?, val missingReason: String?)

/** The CAN channel was opened, but nothing came back: ignition off, or a vehicle without OBD-II on this bus. */
class NoAnswerOverCanException(message: String) : IOException(message)

/**
 * Opens one session; blocks. IOException = try again later (back-off is the caller's);
 * core's VehicleSafetyRefusedException = do not try again.
 */
fun interface ObdSessionFactory {
    fun open(): ObdSession
}

object ObdProduct {
    /** Subaru's own protocol over CAN with the owner's logger definition; its catalog is [ssmOverCan]. */
    const val SSM_OVER_CAN = "subaru_ssm_can"

    /** Heavy vehicles, listened to only; ELM327 only. */
    const val J1939 = "j1939_trucks"

    private val sets by lazy { ManufacturerCatalog.loadAll() }

    fun makerSets(): List<MakerSet> = listOf(
        MakerSet(SSM_OVER_CAN, tr("スバル"), tr("SSM（CAN 世代、およそ2007年以降）"), 0, 0, fromDefinitionFile = true),
        MakerSet(J1939, tr("大型車"), tr("J1939（受信のみ、ELM327 用）"), J1939Parameters.ALL.size, 0, elm327Only = true),
    ) + sets.map { d ->
        val predicted = d.parameters.count { it.definition.confidence == DefinitionConfidence.PREDICTED }
        MakerSet(d.id, d.make, d.scope, d.parameters.size - predicted, predicted, elm327Only = d.ecus.none(OpenPortObdSession::reachable))
    }

    /** Throws IllegalArgumentException for an unknown [makerSetId]. [SSM_OVER_CAN] has no items without a definition. */
    fun catalog(makerSetId: String?): ObdCatalog = when (makerSetId) {
        SSM_OVER_CAN -> SsmCanCatalog(null)
        J1939 -> J1939Catalog
        else -> definedCatalog(makerSetId)
    }

    fun ssmOverCan(definition: ProductCatalog?): ObdCatalog = SsmCanCatalog(definition)

    private fun definedCatalog(makerSetId: String?) = DefinedObdCatalog(
        makerSetId?.let { id -> requireNotNull(sets.firstOrNull { it.id == id }) { "unknown manufacturer set" } },
    )

    private fun ObdCatalog.defined() = this as? DefinedObdCatalog ?: definedCatalog(makerSetId)

    /** [openLink] opens the Bluetooth link and is called once per session; [authorization] stops all sending once revoked. */
    fun elm327(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, openLink: () -> ByteStreamLink): ObdSessionFactory =
        elm327Any(catalog, authorization, synthetic = false, Elm327Config(tryObdOnUds = true), openLink)

    internal fun elm327Any(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, synthetic: Boolean, config: Elm327Config, openLink: () -> ByteStreamLink) =
        ObdSessionFactory {
            when (catalog) {
                is SsmCanCatalog -> SsmCanObdSession.openElm327(catalog, authorization, config, openLink)
                J1939Catalog -> J1939ObdSession.open(authorization, config, openLink)
                else -> Elm327ObdSession.open(catalog.defined(), authorization, synthetic, config, openLink)
            }
        }

    internal fun elm327(
        catalog: DefinedObdCatalog,
        authorization: VehicleOpenAuthorization,
        synthetic: Boolean,
        config: Elm327Config = Elm327Config(),
        openLink: () -> ByteStreamLink,
    ) = ObdSessionFactory { Elm327ObdSession.open(catalog, authorization, synthetic, config, openLink) }

    /**
     * OpenPort 2.0, CAN, vehicle connected: pin 16 inside the vehicle window before opening and before every request.
     *
     * Revoking [authorization] stops even the commands that close the channel, and the adapter then
     * stays on the bus until it is opened again or loses power. So let [VehicleOpenAuthorization.isStopping]
     * become true, close the session, then revoke.
     */
    fun openPortCan(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo): ObdSessionFactory =
        when (catalog) {
            is SsmCanCatalog -> ObdSessionFactory { SsmCanObdSession.openOpenPort(catalog, authorization, clock, openUsb) }
            J1939Catalog -> ObdSessionFactory { throw VehicleSafetyRefusedException("J1939 needs an ELM327 adapter") }
            else -> catalog.defined().let { c -> ObdSessionFactory { OpenPortObdSession.open(c, authorization, clock, openUsb) } }
        }

    /** Sources and licences of the manufacturer definitions (THIRD_PARTY_NOTICES.md of the repository). */
    fun definitionSources(): String =
        checkNotNull(ObdProduct::class.java.getResourceAsStream("/THIRD_PARTY_NOTICES.md")) { "notices missing" }.use { it.readBytes().toString(Charsets.UTF_8) }

    /** Trouble codes of the made-up car, gone after a clear until the app ends. */
    private val syntheticFaults by lazy { SyntheticObdCar.faults() }

    /** In-process ELM327 with a made-up car, for debug mode and tests; values are SYNTHETIC. [atRest]: standing, engine off. */
    fun synthetic(catalog: ObdCatalog, atRest: Boolean = false): ObdSessionFactory {
        val always = object : VehicleOpenAuthorization { override val isRevoked = false }
        return elm327Any(catalog, always, synthetic = true, Elm327Config()) {
            when (catalog) {
                is SsmCanCatalog -> SyntheticObdCar.ssmOverCan(syntheticFaults, atRest)
                J1939Catalog -> SyntheticObdCar.truck()
                else -> SyntheticObdCar.link(catalog.defined().maker, faults = syntheticFaults, atRest = atRest)
            }
        }
    }

    /** Identifies an ELM327 adapter (`ATZ`/`ATI`), nothing sent to the vehicle. Returns its version text; closes [link]. */
    fun identifyElm327(link: ByteStreamLink): String = try {
        displayText(Elm327Session(link).identify())
    } catch (e: Elm327Exception) {
        throw IOException("ELM327 ${e.error.name}: ${e.message}")
    }
}
