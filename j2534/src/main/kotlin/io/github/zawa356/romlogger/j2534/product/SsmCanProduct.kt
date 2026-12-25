package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.core.vehicle.product.CatalogItemKind
import io.github.zawa356.romlogger.core.vehicle.product.KLineCapacity
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.elm327.Elm327Address
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Framing
import io.github.zawa356.romlogger.j2534.elm327.Elm327Obd2Transport
import io.github.zawa356.romlogger.j2534.elm327.Elm327Policies
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.maker.ReadOnlyPolicyUnion
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2CanIds
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReadPolicy
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.ssmcan.SSM_CAN_ELM_POLICY
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanClient
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanResult
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/**
 * Subaru items of the owner's logger definition, read over CAN instead of K-Line. Ids, units and
 * fingerprint are those of the definition. The names carry the mark of unverified items, because
 * this way of reading has never met a vehicle.
 */
internal class SsmCanCatalog(private val definition: ProductCatalog?) : ObdCatalog {
    override val makerSetId = ObdProduct.SSM_OVER_CAN

    override val items: List<ObdItem> = definition?.items().orEmpty().map {
        // Items of a specific ECU are decided after it has said who it is.
        ObdItem(it.parameterId, it.name + UnverifiedMark.UNVERIFIED, it.unit, DefinitionConfidence.PUBLISHED_UNVERIFIED, it.available || it.kind == CatalogItemKind.ECU_SPECIFIC)
    }
    override val vocabulary: ParameterCatalog = vocabularyOf(items)

    /** Same length as a sha256, and different from the K-Line reading of the same file. */
    override val fingerprint: String = java.security.MessageDigest.getInstance("SHA-256")
        .digest("ssm-over-can 1 ${definition?.summary?.fingerprint}".toByteArray()).joinToString("") { "%02x".format(it) }
    override val slow: Set<String> = KLineCapacity.SLOW_PARAMETERS

    val hasTransmission: Boolean = definition?.items().orEmpty().any { it.transmission }

    fun bind(ids: List<String>, init: SsmInitResponse): Map<String, SsmParameterAddress> {
        val known = ids.filter { vocabulary.find(it) != null }
        return if (known.isEmpty()) emptyMap() else definition?.bind(known, init)?.addresses.orEmpty()
    }
}

/**
 * SSM over CAN through either adapter. Values: every request passes [io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReads].
 * [faults]: these cars take part in OBD-II on the same bus, so their trouble codes are read and cleared the standard way.
 */
internal class SsmCanObdSession private constructor(
    private val catalog: SsmCanCatalog,
    private val authorization: VehicleOpenAuthorization,
    override val info: String,
    private val clients: Map<SsmModule, SsmCanClient>,
    private val identity: SsmInitResponse,
    override val faults: FaultLink,
    private val linkEnd: () -> String?,
    private val release: () -> Unit,
) : ObdSession {
    private val bound = HashMap<String, SsmParameterAddress?>()
    private val refused = HashSet<String>()

    /** Calls in a row without an answer, per item. */
    private val silentItems = HashMap<String, Int>()

    private val endLock = Any()
    private var end: String? = null
    override val endReason: String?
        get() = synchronized(endLock) {
            if (end == null) end = if (authorization.isRevoked) "authorization revoked" else linkEnd()
            end
        }
    override val alive: Boolean get() = endReason == null

    override fun close() {
        synchronized(endLock) { if (end == null) end = "closed" }
        release()
    }

    private fun addressOf(id: String): SsmParameterAddress? = bound[id]?.takeIf { id !in refused && it.module in clients }

    private fun bind(ids: List<String>) {
        val new = ids.filter { it !in bound }
        if (new.isEmpty()) return
        val found = catalog.bind(new.distinct(), identity)
        new.forEach { bound[it] = found[it] }
    }

    override fun readable(parameterIds: List<String>): Set<String> {
        bind(parameterIds)
        return parameterIds.filterTo(LinkedHashSet()) { addressOf(it) != null }
    }

    override fun read(parameterIds: List<String>): List<ObdValue> {
        val byId = HashMap<String, ObdValue>()
        read(parameterIds) { part -> part.associateByTo(byId) { it.parameterId } }
        return parameterIds.map(byId::getValue)
    }

    override fun read(parameterIds: List<String>, onPart: (List<ObdValue>) -> Unit) {
        val ids = parameterIds.distinct()
        bind(ids)
        val (known, unknown) = ids.partition { addressOf(it) != null }
        val part = ArrayList<ObdValue>()
        var partStart = System.nanoTime()
        fun flush() {
            if (part.isNotEmpty()) onPart(part.toList())
            part.clear()
            partStart = System.nanoTime()
        }
        for ((module, itemIds) in known.groupBy { addressOf(it)!!.module }) {
            val client = clients.getValue(module)
            // Items this unit never answers must not keep the others from their turn.
            if (itemIds.all { (silentItems[it] ?: 0) >= SILENT_LIMIT }) silentItems.keys.removeAll(itemIds.toSet())
            val (paused, asked) = itemIds.partition { id ->
                val n = silentItems[id] ?: 0
                (n >= SILENT_LIMIT && (n - SILENT_LIMIT) % SILENT_PAUSE != SILENT_PAUSE - 1).also { if (it) silentItems[id] = n + 1 }
            }
            paused.mapTo(part) { ObdValue(it, null, silence(module)) }
            var left = asked.sortedBy { silentItems[it] ?: 0 }
            var silent = 0
            var answered = false
            while (left.isNotEmpty()) {
                // As many items as one request takes: what follows a pause belongs to another moment.
                var used = 0
                val group = left.takeWhile { used += addressOf(it)!!.byteLength; used <= client.addressesPerRequest }.ifEmpty { left.take(1) }
                left = left.drop(group.size)
                if (!answered && silent >= SILENT_LIMIT || !alive) {
                    group.mapTo(part) { ObdValue(it, null, silence(module)) }
                    continue
                }
                val result = client.read(group.map { addressOf(it)!! })
                for (id in group) {
                    val address = addressOf(id)!!
                    part += value(id, address, result.getValue(address))
                }
                for (id in group) if (result.getValue(addressOf(id) ?: continue) is SsmCanResult.Silent) silentItems.merge(id, 1, Int::plus) else silentItems.remove(id)
                if (result.values.any { it !is SsmCanResult.Silent }) answered = true else silent++
                if (System.nanoTime() - partStart >= ObdSession.PART_MS * 1_000_000) flush()
            }
        }
        unknown.mapTo(part) { ObdValue(it, null, SsmMissingReasons.NOT_DEFINED) }
        flush()
        if (!alive) release()
    }

    private fun silence(module: SsmModule) = if (module == SsmModule.TRANSMISSION) SsmMissingReasons.TCU_NO_RESPONSE else SsmMissingReasons.NO_RESPONSE

    private fun value(id: String, address: SsmParameterAddress, r: SsmCanResult<ByteArray>): ObdValue = when (r) {
        is SsmCanResult.Ok -> {
            val v = try { address.decode(r.value) } catch (_: RuntimeException) { null }
            if (v != null && v.isFinite()) ObdValue(id, v, null) else ObdValue(id, null, SsmMissingReasons.DECODE_FAILED)
        }
        is SsmCanResult.Refused -> {
            if (r.nrc in FINAL) refused += id
            ObdValue(id, null, if (r.nrc in FINAL) SsmMissingReasons.NOT_DEFINED else SsmMissingReasons.BAD_RESPONSE)
        }
        SsmCanResult.Silent -> ObdValue(id, null, silence(address.module))
        SsmCanResult.Bad -> ObdValue(id, null, SsmMissingReasons.BAD_RESPONSE)
    }

    companion object {
        /** Requests without any answer before the rest of a call is given up; calls without one before an item is paused. */
        private const val SILENT_LIMIT = 2

        /** Calls until a paused item is asked again. */
        private const val SILENT_PAUSE = 20

        /** serviceNotSupported, subFunctionNotSupported, requestOutOfRange. */
        private val FINAL = setOf(0x11, 0x12, 0x31)
        private const val RESPONSE_MS = 300
        private const val WRITE_MS = 300
        private const val NO_SSM = "the ECU does not answer SSM over CAN"

        /** Who is there. The engine ECU must answer; a transmission is asked twice at most. */
        private fun <T> identify(engine: SsmCanClient, transmission: SsmCanClient?, make: (Map<SsmModule, SsmCanClient>, SsmInitResponse) -> T): T {
            fun ask(c: SsmCanClient) = (1..2).firstNotNullOfOrNull { (c.init() as? SsmCanResult.Ok)?.value }
            val ecu = ask(engine) ?: throw IOException(NO_SSM)
            val tcu = transmission?.let(::ask)
            val clients = if (tcu == null) mapOf(SsmModule.ENGINE to engine) else mapOf(SsmModule.ENGINE to engine, SsmModule.TRANSMISSION to transmission)
            return make(clients, ecu.withTransmission(tcu))
        }

        fun openElm327(catalog: SsmCanCatalog, authorization: VehicleOpenAuthorization, config: Elm327Config, openLink: () -> ByteStreamLink): SsmCanObdSession {
            authorization.require()
            val link = RevocableLink(openAdapter(openLink), authorization)
            try {
                val session = Elm327Session(link, config.derived(listen = false), Elm327Policies.anyOf(SSM_CAN_ELM_POLICY, ObdFaultReads.ELM_POLICY))
                val facts = session.start()
                if (facts.protocol.framing != Elm327Framing.CAN_11BIT) throw IOException("$NO_SSM (${facts.protocol.name})")
                // The adapter does not segment requests: one address each.
                fun client(responseId: Int) =
                    SsmCanClient(Elm327Obd2Transport(session, target = Elm327Address.obd(responseId, functional = false, extended = false)), addressesPerRequest = 1)
                return identify(client(0x7E8), if (catalog.hasTransmission) client(0x7E9) else null) { clients, identity ->
                    SsmCanObdSession(catalog, authorization, "${displayText(facts.identity)} / SSM over CAN", clients, identity, ObdFaultLink(Elm327FaultBus(session)),
                        { if (session.ready) null else "adapter: ${session.endError?.name ?: "closed"}" }, session::close)
                }
            } catch (e: Exception) {
                link.close()
                throw elm327OpenFailure(e, authorization)
            }
        }

        fun openOpenPort(catalog: SsmCanCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo): SsmCanObdSession {
            val policy = ReadOnlyPolicyUnion(listOf(SsmCanReadOnlyPolicy(), ObdFaultReadPolicy()))
            return openOpenPortCan(authorization, clock, openUsb, policy, emptySet()) { wire, backend, channel ->
                fun client(ids: Obd2CanIds) = SsmCanClient(FreshTransport(channel, BackendChannelObd2Transport(channel, ids, policy, writeTimeoutMs = WRITE_MS)), responseTimeoutMs = RESPONSE_MS)
                val tcuFilter by lazy(LazyThreadSafetyMode.NONE) { BackendChannelObd2Transport.installFilter(channel, 2, TRANSMISSION_IDS) == J2534Status.STATUS_NOERROR }
                val tcu = catalog.hasTransmission && tcuFilter
                identify(client(Obd2CanIds()), if (tcu) client(TRANSMISSION_IDS) else null) { clients, identity ->
                    SsmCanObdSession(catalog, authorization, "OpenPort 2.0 (${displayText(backend.firmwareVersion())}) / SSM over CAN", clients, identity,
                        openPortFaults(wire, channel, policy, uds = false, RESPONSE_MS) { tcuFilter }, { openPortEnd(wire) }, backend::close)
                }
            }
        }
    }
}
