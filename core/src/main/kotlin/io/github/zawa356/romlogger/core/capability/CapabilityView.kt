package io.github.zawa356.romlogger.core.capability

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.product.CatalogItemKind
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.UnsupportedReason
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse

/** `availability` of the capability snapshot contract (RomRaiderServer wire v1 IF-004). */
enum class CapabilityAvailability(val wire: String) {
    /** In the loaded definition; not compared with an ECU. */
    DEFINED("defined"),
    /** The connected ECU does not rule it out; not read yet (or read only from the synthetic ECU). */
    POSSIBLY_SUPPORTED("possibly_supported"),
    /** Read and decoded from the connected real ECU. */
    VERIFIED_READABLE("verified_readable"),
    UNSUPPORTED("unsupported"),
    /** ECU-specific item: only the connected ECU decides. */
    UNKNOWN("unknown"),
}

/** [evidence] is a fixed text: never addresses, ROM IDs or text from the owner's definition. */
data class CapabilityParameter(
    val parameterId: String,
    val name: String,
    val unit: String,
    val availability: CapabilityAvailability,
    val evidence: String,
)

/** What this device can measure now, independent of where it is registered. */
data class CapabilityView(
    val definitionFingerprint: String,
    /** Pseudonym of the connected ECU (see [EcuCapabilityObserver]); null = no ECU compared. */
    val ecuIdentity: String?,
    val parameters: List<CapabilityParameter>,
) {
    val ecuConfirmed: Boolean get() = ecuIdentity != null
}

/**
 * What was seen on the connected ECU, valid only for the registration of the run that saw it and for
 * the definition it was read with. In memory only; [init] (which holds the ROM ID) goes no further
 * than [CapabilityViews]. Thread-safe.
 *
 * [current] answers null for another registration or definition, so a read of another vehicle, ECU
 * or definition is never used as evidence.
 */
class EcuCapabilityObserver {
    class Observation internal constructor(
        internal val registrationKey: String?,
        internal val definitionFingerprint: String,
        internal val ecuKey: String,
        internal val init: SsmInitResponse,
        internal val synthetic: Boolean,
        internal val verified: Set<String>,
    ) {
        internal val identity: String get() = if (synthetic) "synthetic" else "local-$ecuKey"
        override fun toString() = "Observation(<redacted>)"
    }

    private var runKey: String? = null
    private var seen: Observation? = null

    /** A run starts: its ECU reads belong to [registrationKey] (null = unregistered) also after reconnects. */
    @Synchronized fun beginRun(registrationKey: String?) { runKey = registrationKey }

    /**
     * ECU init succeeded. [ecuKey]: pseudonym that differs per ECU and is not derivable from outside
     * this install. [verifiedBefore]: items read earlier from this same ECU with this definition.
     */
    @Synchronized fun onEcuIdentified(ecuKey: String, init: SsmInitResponse, definitionFingerprint: String,
                                      synthetic: Boolean, verifiedBefore: Set<String> = emptySet()) {
        val same = seen?.takeIf {
            it.ecuKey == ecuKey && it.definitionFingerprint == definitionFingerprint && it.synthetic == synthetic
        }
        val verified = if (synthetic) emptySet() else verifiedBefore + same?.verified.orEmpty()
        // The transmission is asked only when one of its items is measured: what it said stays known for this vehicle.
        val known = init.transmission ?: same?.init?.transmission
        seen = Observation(runKey, definitionFingerprint, ecuKey, init.withTransmission(known), synthetic, verified)
    }

    /** A value of [parameterId] was read and decoded from the ECU identified last. */
    @Synchronized fun onRead(parameterId: String) {
        val o = seen ?: return
        if (o.synthetic || parameterId in o.verified) return
        seen = Observation(o.registrationKey, o.definitionFingerprint, o.ecuKey, o.init, false, o.verified + parameterId)
    }

    @Synchronized fun current(registrationKey: String, definitionFingerprint: String): Observation? =
        seen?.takeIf { it.registrationKey == registrationKey && it.definitionFingerprint == definitionFingerprint }
}

object CapabilityViews {
    /** The Server refuses a whole snapshot with more. */
    private const val MAX_PARAMETERS = 1_000

    /**
     * The ECU items of [catalog], compared with [ecu] when one was seen. Besides the 12 standard items
     * only what the seen ECU can deliver: the definition covers every model, not this vehicle.
     */
    fun of(catalog: ProductCatalog, ecu: EcuCapabilityObserver.Observation?): CapabilityView {
        val deliverable = ecu?.let { o -> catalog.items(o.init).filter { it.available }.map { it.parameterId }.toSet() }.orEmpty()
        val items = catalog.items().filter { StandardParameters.byId(it.parameterId) != null || it.parameterId in deliverable }
        val selectable = items.filter { it.available || it.kind == CatalogItemKind.ECU_SPECIFIC }.map { it.parameterId }
        val statuses = ecu?.let { catalog.bind(selectable, it.init).statuses }
        val note = if (catalog.summary.synthetic || ecu?.synthetic == true) " (synthetic, not a real vehicle)" else ""
        val parameters = items.map { item ->
            val std = StandardParameters.byId(item.parameterId) ?: ParameterDef(item.parameterId, item.name, item.unit, ChannelKind.ECU)
            val (availability, evidence) = when {
                item.parameterId !in selectable -> CapabilityAvailability.UNSUPPORTED to when (item.unsupported) {
                    UnsupportedReason.AMBIGUOUS -> "definition is ambiguous for this item"
                    UnsupportedReason.CONVERSION_UNSUPPORTED -> "definition has no usable conversion in this unit"
                    else -> "not in the loaded definition"
                }
                ecu == null || statuses == null ->
                    if (item.kind == CatalogItemKind.ECU_SPECIFIC) CapabilityAvailability.UNKNOWN to "ECU-specific; decided when the ECU is connected"
                    else CapabilityAvailability.DEFINED to "definition only; not compared with an ECU"
                else -> when (statuses[item.parameterId]?.support) {
                    EcuParameterSupport.NOT_SUPPORTED -> CapabilityAvailability.UNSUPPORTED to "the connected ECU reports no support"
                    EcuParameterSupport.POSSIBLY_SUPPORTED ->
                        if (item.parameterId in ecu.verified) CapabilityAvailability.VERIFIED_READABLE to "read from the connected ECU"
                        else CapabilityAvailability.POSSIBLY_SUPPORTED to "not ruled out by the connected ECU; not read yet"
                    else -> CapabilityAvailability.UNSUPPORTED to "definition does not fit the connected ECU"
                }
            }
            CapabilityParameter(std.parameterId, std.name, std.unit, availability, evidence + note)
        }
        return CapabilityView(catalog.summary.fingerprint, ecu?.identity, parameters.take(MAX_PARAMETERS))
    }
}
