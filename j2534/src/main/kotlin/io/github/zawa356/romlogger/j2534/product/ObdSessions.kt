package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Error
import io.github.zawa356.romlogger.j2534.elm327.Elm327Exception
import io.github.zawa356.romlogger.j2534.elm327.Elm327Framing
import io.github.zawa356.romlogger.j2534.elm327.Elm327ManufacturerSource
import io.github.zawa356.romlogger.j2534.elm327.Elm327MeasurementSource
import io.github.zawa356.romlogger.j2534.elm327.Elm327Obd2Transport
import io.github.zawa356.romlogger.j2534.elm327.Elm327Policies
import io.github.zawa356.romlogger.j2534.elm327.Elm327RequestPolicy
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinition
import io.github.zawa356.romlogger.j2534.maker.ManufacturerEcu
import io.github.zawa356.romlogger.j2534.maker.ManufacturerMeasurementSource
import io.github.zawa356.romlogger.j2534.maker.ManufacturerParameter
import io.github.zawa356.romlogger.j2534.maker.ManufacturerReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.maker.ReadOnlyPolicyUnion
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2CanIds
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2MeasurementSource
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReadPolicy
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.obd.ObdOnUdsPolicy
import io.github.zawa356.romlogger.j2534.obd.ObdOnUdsTransport
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanBackendCandidate
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

private const val REVOKED = "authorization revoked"

private fun ManufacturerDefinition.ownersChoice() = optIn("manufacturer set chosen by the owner in the app")

/** Printable, short, and without anything that looks like a serial number or a Bluetooth address. */
internal fun displayText(s: String): String =
    s.replace(Regex("(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}|[0-9A-Fa-f]{8,}"), "***").filter { it in ' '..'~' }.trim().take(40)

/**
 * The part both adapters share: which items to ask for, how often, and what a failure is called.
 *
 * - Items the ECU does not declare, or refused for good, are missing without a request.
 * - An item silent [SILENT_LIMIT] times in a row is asked again only every [SILENT_PAUSE]th call
 *   (silence costs up to half a second); in between it stays missing with the same reason.
 * - When the first two items of a call that should work get nothing but silence, the rest of the
 *   call is not sent: the ECU is off or the bus is gone.
 */
internal abstract class SourceObdSession(private val catalog: DefinedObdCatalog, private val authorization: VehicleOpenAuthorization) : ObdSession {
    protected abstract val obd: MeasurementSource
    protected abstract val maker: MeasurementSource?

    /** Several PIDs in one request. */
    protected abstract val batching: Boolean

    /** PIDs the ECU declared. */
    protected abstract val supported: Set<Int>
    protected abstract fun keyOf(pid: Int): ParameterKey
    protected abstract fun reaches(ecu: ManufacturerEcu): Boolean

    /** Why the link cannot be used any more, or null. */
    protected abstract fun linkEnd(): String?

    /** Ends the link; called from any thread, more than once. */
    protected abstract fun release()

    private val settled = HashMap<ParameterKey, Reading.Missing>()
    private val silent = HashMap<ParameterKey, Int>()

    private var lastCallEmpty = false

    private val endLock = Any()
    private var end: String? = null

    override val endReason: String?
        get() = synchronized(endLock) {
            if (end == null) end = if (authorization.isRevoked) REVOKED else linkEnd()
            end
        }
    override val alive: Boolean get() = endReason == null

    override fun close() {
        synchronized(endLock) { if (end == null) end = "closed" }
        release()
    }

    override fun readable(parameterIds: List<String>): Set<String> = parameterIds.filterTo(LinkedHashSet()) { id ->
        when (val r = catalog.recipes[id] ?: Recipe.None) {
            Recipe.None -> false
            is Recipe.Pid -> r.pid in supported && keyOf(r.pid) !in settled
            Recipe.Boost -> BOOST_PIDS.all { it in supported && keyOf(it) !in settled }
            is Recipe.Maker -> maker != null && reaches(r.parameter.record.ecu) && r.parameter.key !in settled
        }
    }

    override fun read(parameterIds: List<String>): List<ObdValue> {
        val byId = HashMap<String, ObdValue>()
        read(parameterIds) { part -> part.associateByTo(byId) { it.parameterId } }
        return parameterIds.map(byId::getValue)
    }

    override fun read(parameterIds: List<String>, onPart: (List<ObdValue>) -> Unit) {
        val recipes = parameterIds.distinct().associateWith { catalog.recipes[it] ?: Recipe.None }
        val boost = Recipe.Boost in recipes.values && supported.containsAll(BOOST_PIDS)
        // Both pressures first and together: they belong to one moment.
        val pids = (if (boost) BOOST_PIDS else emptyList()) + recipes.values.filterIsInstance<Recipe.Pid>().map { it.pid }.filter { it in supported && !(boost && it in BOOST_PIDS) }.distinct()
        val makers = recipes.values.filterIsInstance<Recipe.Maker>().map { it.parameter }.filter { maker != null && reaches(it.record.ecu) }
        val planned = (pids.map(::keyOf) + makers.map { it.key }).toSet()
        val readings = HashMap<ParameterKey, Reading>()
        val left = LinkedHashMap(recipes)
        var partStart = System.nanoTime()
        var suspects = 0
        var answered = false
        var asked = false

        fun flush() {
            val done = left.filterValues { r -> keysOf(r).none { it in planned && it !in readings } }
            if (done.isEmpty()) return
            onPart(done.map { (id, recipe) -> result(id, recipe, readings) })
            left.keys.removeAll(done.keys)
            partStart = System.nanoTime()
        }

        fun ask(source: MeasurementSource, keys: List<ParameterKey>) {
            val silence = !answered && suspects >= 2
            val now = keys.filter { k ->
                val n = silent[k] ?: 0
                val known = settled[k] ?: if (silence || !alive) NO_ANSWER else if (n >= SILENT_LIMIT && (n - SILENT_LIMIT) % SILENT_PAUSE != SILENT_PAUSE - 1) {
                    silent[k] = n + 1
                    NO_ANSWER
                } else null
                if (known != null) readings[k] = known
                known == null
            }
            if (now.isEmpty()) return
            asked = true
            for (s in source.poll(now, 0)) {
                val r = s.reading
                readings[s.key] = r
                val reason = (r as? Reading.Missing)?.reason
                if (reason == MissingReason.NOT_SUPPORTED_BY_ECU && r.detail.startsWith("NRC")) settled[s.key] = r
                if (reason in SILENCE) silent.merge(s.key, 1, Int::plus) else { silent.remove(s.key); answered = true }
            }
            // An item known to be silent says nothing about the rest.
            suspects += now.count { (silent[it] ?: 0) in 1..SILENT_LIMIT }
            if (System.nanoTime() - partStart >= ObdSession.PART_MS * 1_000_000) flush()
        }

        for (group in groups(pids, boost)) ask(obd, group.map(::keyOf))
        maker?.let { source ->
            for (record in makers.groupBy { it.record }.values) ask(source, record.map { it.key })
        }
        // Everything is paused: the ECU was off rather than single items unknown to it. Start over.
        if (!asked) silent.clear()
        // Values again after calls without any: what went silent meanwhile gets its next try now.
        val empty = readings.values.none { it is Reading.Value }
        if (!empty && lastCallEmpty) silent.replaceAll { _, n -> if (n >= SILENT_LIMIT) SILENT_LIMIT + SILENT_PAUSE - 1 else n }
        lastCallEmpty = empty
        flush()
        // Frees the adapter as soon as the session is over.
        if (!alive) release()
    }

    private fun keysOf(r: Recipe): List<ParameterKey> = when (r) {
        Recipe.None -> emptyList()
        is Recipe.Pid -> listOf(keyOf(r.pid))
        Recipe.Boost -> BOOST_PIDS.map(::keyOf)
        is Recipe.Maker -> listOf(r.parameter.key)
    }

    /** What one request can ask for; the pressures of the boost stay together either way. */
    private fun groups(pids: List<Int>, boost: Boolean): List<List<Int>> =
        if (batching) pids.chunked(PIDS_PER_REQUEST)
        else if (boost) listOf(BOOST_PIDS) + pids.drop(BOOST_PIDS.size).map(::listOf)
        else pids.map(::listOf)

    private fun result(id: String, recipe: Recipe, readings: Map<ParameterKey, Reading>): ObdValue {
        fun ofPid(pid: Int): Reading = readings[keyOf(pid)] ?: UNSUPPORTED
        val r = when (recipe) {
            Recipe.None -> UNSUPPORTED
            is Recipe.Pid -> ofPid(recipe.pid)
            is Recipe.Maker -> readings[recipe.parameter.key] ?: UNSUPPORTED
            Recipe.Boost -> {
                val (map, baro) = BOOST_PIDS.map(::ofPid)
                if (map is Reading.Value && baro is Reading.Value) Reading.Value(map.value - baro.value, emptyList()) else if (map is Reading.Missing) map else baro
            }
        }
        return when (r) {
            is Reading.Value -> if (r.value.isFinite()) ObdValue(id, r.value, null) else ObdValue(id, null, SsmMissingReasons.DECODE_FAILED)
            is Reading.Missing -> ObdValue(id, null, productReason(r.reason))
        }
    }

    companion object {
        private val BOOST_PIDS = listOf(DefinedObdCatalog.MAP, DefinedObdCatalog.BARO)
        private const val PIDS_PER_REQUEST = 6
        const val SILENT_LIMIT = 3
        const val SILENT_PAUSE = 20
        private val SILENCE = setOf(MissingReason.TIMEOUT, MissingReason.LINK_DOWN)
        private val NO_ANSWER = Reading.Missing(MissingReason.TIMEOUT)
        private val UNSUPPORTED = Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU)

        /**
         * No new strings: the Server stores the reasons of a `values_missing` event as they are, but the
         * app and its diagnostics know the ones of [SsmMissingReasons]. What cannot be read from this
         * vehicle is "not in definition", as an SSM item whose capability bit is clear.
         */
        fun productReason(r: MissingReason): String = r.productCode ?: when (r) {
            MissingReason.NOT_SUPPORTED_BY_ECU, MissingReason.REFUSED_BY_POLICY -> SsmMissingReasons.NOT_DEFINED
            MissingReason.NEGATIVE_RESPONSE -> SsmMissingReasons.BAD_RESPONSE
            else -> SsmMissingReasons.NO_RESPONSE
        }
    }
}

/** Opens what [open] opens; nothing of the original message, which may name a device, gets out. */
internal fun <T> openAdapter(open: () -> T): T = try {
    open()
} catch (e: VehicleSafetyRefusedException) {
    throw e
} catch (e: Exception) {
    if (e is InterruptedException) Thread.currentThread().interrupt()
    throw IOException("adapter could not be opened: ${e.javaClass.simpleName}")
}

internal fun VehicleOpenAuthorization.require() {
    if (isRevoked) throw VehicleSafetyRefusedException(REVOKED)
    if (isStopping) throw VehicleSafetyRefusedException("stopped")
}

// ---- ELM327 ----------------------------------------------------------------------------------

/** Behaves like a lost connection once [authorization] is revoked: no byte out, and a waiting read ends. */
internal class RevocableLink(private val inner: ByteStreamLink, private val authorization: VehicleOpenAuthorization) : ByteStreamLink {
    override val kind get() = inner.kind

    private fun check() {
        if (authorization.isRevoked) throw IOException(REVOKED)
    }

    override fun write(bytes: ByteArray) {
        check()
        inner.write(bytes)
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            check()
            val left = ((deadline - System.nanoTime() + 999_999L) / 1_000_000L).toInt().coerceAtLeast(0)
            val n = inner.read(buffer, left.coerceAtMost(SLICE_MS))
            if (n > 0 || left <= SLICE_MS) return n
        }
    }

    override fun close() = inner.close()

    private companion object {
        const val SLICE_MS = 100
    }
}

/** Generic OBD-II, and the chosen manufacturer set, over an ELM327. The adapter finds the protocol. */
internal class Elm327ObdSession private constructor(
    catalog: DefinedObdCatalog,
    authorization: VehicleOpenAuthorization,
    private val session: Elm327Session,
    override val obd: Elm327MeasurementSource,
    override val supported: Set<Int>,
    override val maker: MeasurementSource?,
) : SourceObdSession(catalog, authorization) {
    private val protocol = session.info!!.protocol
    override val faults: FaultLink by lazy { ObdFaultLink(Elm327FaultBus(session)) }

    override val info: String = "${displayText(session.info!!.identity)} / ${protocol.name}" + if (session.info!!.obdOnUds) " (UDS)" else ""

    override val batching get() = obd.batching
    override fun keyOf(pid: Int) = obd.keyOf(pid)

    /** Manufacturer reads need a CAN bus with the id length of the control unit. */
    override fun reaches(ecu: ManufacturerEcu) = protocol.isCan && ecu.extended == (protocol.framing == Elm327Framing.CAN_29BIT)
    override fun linkEnd(): String? = if (session.ready) null else "adapter: ${session.endError?.name ?: "closed"}"
    override fun release() = session.close()

    companion object {
        fun open(
            catalog: DefinedObdCatalog,
            authorization: VehicleOpenAuthorization,
            synthetic: Boolean,
            config: Elm327Config,
            openLink: () -> ByteStreamLink,
        ): Elm327ObdSession {
            authorization.require()
            val link = RevocableLink(openAdapter(openLink), authorization)
            try {
                val set = catalog.maker
                val values = if (set == null) Elm327RequestPolicy.OBD else Elm327Policies.obdAnd(set, set.ownersChoice())
                val policy = Elm327Policies.anyOf(values, ObdFaultReads.ELM_POLICY)
                val session = Elm327Session(link, config, policy)
                val facts = session.start()
                val protocol = facts.protocol
                // One request for up to six PIDs; the source falls back to single ones where that fails.
                val obd = Elm327MeasurementSource(Elm327Obd2Transport(session), protocol, synthetic, multiPid = !facts.obdOnUds)
                val supported = supportedPids { obd.refreshSupport() }
                val maker = set?.let { Elm327ManufacturerSource(session, it, synthetic, it.ownersChoice()) }
                return Elm327ObdSession(catalog, authorization, session, obd, supported, maker)
            } catch (e: Exception) {
                link.close()
                throw elm327OpenFailure(e, authorization)
            }
        }
    }
}

/** What the caller of an open is told; nothing of the original beyond the adapter's own error. */
internal fun elm327OpenFailure(e: Exception, authorization: VehicleOpenAuthorization): Exception {
    authorization.require()
    if (e !is Elm327Exception) return e
    val text = "ELM327 ${e.error.name}: ${e.message}"
    // Trying again gives the same answer, e.g. K-line keep-alive that cannot be switched off.
    return if (e.error == Elm327Error.REFUSED) VehicleSafetyRefusedException(text) else IOException(text)
}

/** The ECU's own list; without it there is nothing to read. */
private fun supportedPids(ask: () -> Obd2Result<Set<Int>>): Set<Int> {
    repeat(2) { (ask() as? Obd2Result.Ok)?.let { return it.value } }
    throw IOException("the ECU does not answer the first OBD-II request")
}

// ---- OpenPort 2.0 ----------------------------------------------------------------------------

/** The same over an OpenPort 2.0 on a 500 kbit/s, 11-bit CAN bus; see [OpenPortUsbCanWire.Mode.VEHICLE_READ_ONLY]. */
internal class OpenPortObdSession private constructor(
    catalog: DefinedObdCatalog,
    authorization: VehicleOpenAuthorization,
    private val wire: OpenPortUsbCanWire,
    private val backend: OpenPortCanBackendCandidate,
    override val obd: Obd2MeasurementSource,
    override val supported: Set<Int>,
    override val maker: MeasurementSource?,
    override val faults: FaultLink,
) : SourceObdSession(catalog, authorization) {
    override val info: String = "OpenPort 2.0 (${displayText(backend.firmwareVersion())}) / CAN_11BIT_500K"

    override val batching get() = false
    override fun keyOf(pid: Int) = obd.keyOf(pid)
    /** Neither 29-bit ids nor BMW's extended addressing. */
    override fun reaches(ecu: ManufacturerEcu) = reachable(ecu)
    override fun linkEnd(): String? = openPortEnd(wire)

    /** Closes channel and adapter. Waits for a command in progress (at most its own time limit). */
    override fun release() = backend.close()

    companion object {
        /** 11-bit identifiers without extended addressing only. */
        fun reachable(ecu: ManufacturerEcu) = !ecu.extended && ecu.target == null

        private const val RESPONSE_MS = 300
        private const val WRITE_MS = 300

        fun open(catalog: DefinedObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo): OpenPortObdSession {
            val set = catalog.maker
            val policy: TransmitPolicy = ReadOnlyPolicyUnion(listOfNotNull(Obd2ReadOnlyPolicy(), ObdOnUdsPolicy(), ObdFaultReadPolicy(), set?.let { ManufacturerReadOnlyPolicy(it, it.ownersChoice()) }))
            val makerPairs = set?.ecus.orEmpty().filter { !it.extended && it.target == null }.map { it.requestId to it.responseId }.toSet()
            return openOpenPortCan(authorization, clock, openUsb, policy, makerPairs) { wire, backend, channel ->
                fun source(uds: Boolean): Obd2MeasurementSource {
                    val plain = FreshTransport(channel, BackendChannelObd2Transport(channel, policy = policy, writeTimeoutMs = WRITE_MS))
                    return Obd2MeasurementSource(Obd2Client(if (uds) ObdOnUdsTransport(plain) else plain, Obd2ReadOnlyPolicy(), RESPONSE_MS), synthetic = false)
                }
                var uds = false
                var obd = source(uds)
                val supported = try {
                    supportedPids { obd.refreshSupport() }
                } catch (e: IOException) {
                    // A car after J1979 has the same values under UDS identifiers.
                    if (!wire.usable) throw e
                    uds = true
                    obd = source(uds)
                    (obd.refreshSupport() as? Obd2Result.Ok)?.value ?: throw e
                }
                val filters = HashMap<Pair<Int, Int>, Boolean>()
                filters[0x7E0 to 0x7E8] = true
                // A filter makes the adapter answer first frames of that unit, so only units that are asked get one.
                fun filtered(ids: Obd2CanIds) = filters.getOrPut(ids.physicalRequest to ids.response) {
                    BackendChannelObd2Transport.installFilter(channel, filters.size + 1, ids) == J2534Status.STATUS_NOERROR
                }
                val maker = set?.let { d ->
                    ManufacturerMeasurementSource(d, synthetic = false, d.ownersChoice(), responseTimeoutMs = RESPONSE_MS) { ecu ->
                        val ready = !ecu.extended && ecu.target == null && filtered(ecu.canIds())
                        if (ready) BackendChannelObd2Transport(channel, ecu.canIds(), policy, writeTimeoutMs = WRITE_MS) else null
                    }
                }
                OpenPortObdSession(catalog, authorization, wire, backend, obd, supported, maker,
                    openPortFaults(wire, channel, policy, uds, RESPONSE_MS) { filtered(TRANSMISSION_IDS) })
            }
        }
    }
}

/**
 * Opens the adapter for a vehicle on 500 kbit/s, 11-bit CAN with a flow control filter for the
 * engine ECU and lets [start] make the session. On failure everything is closed again; the
 * exception says whether another try makes sense.
 */
internal fun <T> openOpenPortCan(
    authorization: VehicleOpenAuthorization,
    clock: Clock,
    openUsb: () -> UsbBulkIo,
    policy: TransmitPolicy,
    makerPairs: Set<Pair<Int, Int>>,
    start: (OpenPortUsbCanWire, OpenPortCanBackendCandidate, BackendChannel) -> T,
): T {
    authorization.require()
    val io = openAdapter(openUsb)
    val wire = OpenPortUsbCanWire({ io }, clock, OpenPortUsbCanWire.Mode.VEHICLE_READ_ONLY, policy, authorization = authorization, makerPairs = makerPairs)
    val backend = OpenPortCanBackendCandidate.overVehicle(wire, policy)
    var onTheBus = false
    try {
        backend.open()
        if (!authorization.acceptsFirmware(backend.firmwareVersion())) throw VehicleSafetyRefusedException("adapter firmware differs from the run's adapter")
        onTheBus = true
        val channel = backend.connect(J2534Protocol.ISO15765, 0, OpenPortUsbCanWire.VEHICLE_BIT_RATE)
        val status = BackendChannelObd2Transport.installFilter(channel)
        if (status != J2534Status.STATUS_NOERROR) throw J2534Exception(status, "flow control filter refused")
        return start(wire, backend, channel)
    } catch (e: Exception) {
        // close() keeps the refusal; it is read first all the same.
        val refusal = wire.vehicleRefusal
        val linkGood = wire.usable
        try { backend.close() } finally { io.close() }
        authorization.require()
        if (refusal != null && refusal != OpenPortUsbCanWire.VehicleRefusal.VOLTAGE_LOW) throw VehicleSafetyRefusedException("OpenPort: ${refusal.text}")
        if (e is VehicleSafetyRefusedException) throw e
        if (onTheBus && refusal == null) {
            throw NoAnswerOverCanException("OpenPort: " + if (linkGood) e.message ?: "no answer" else "the adapter stopped answering")
        }
        throw IOException("OpenPort: " + (refusal?.text ?: (e as? J2534Exception)?.message ?: (e as? IOException)?.message ?: e.javaClass.simpleName))
    }
}

internal val TRANSMISSION_IDS = Obd2CanIds(physicalRequest = 0x7E1, response = 0x7E9)

/** [filterTransmission] makes sure that the adapter takes long answers of that unit. */
internal fun openPortFaults(wire: OpenPortUsbCanWire, channel: BackendChannel, policy: TransmitPolicy, uds: Boolean, responseMs: Int, filterTransmission: () -> Boolean): FaultLink {
    fun transport(ids: Obd2CanIds) = FreshTransport(channel, BackendChannelObd2Transport(channel, ids, policy, writeTimeoutMs = responseMs))
    return ObdFaultLink(OpenPortFaultBus(wire, uds, responseMs, transport(Obd2CanIds())) { if (filterTransmission()) transport(TRANSMISSION_IDS) else null })
}

/** Why a session over [wire] ended by itself, or null. */
internal fun openPortEnd(wire: OpenPortUsbCanWire): String? = wire.vehicleRefusal?.text ?: if (wire.usable) null else "adapter: does not answer or was unplugged"

/** Drops what arrived before the request, so that a late answer never passes for the new value. */
internal class FreshTransport(private val channel: BackendChannel, private val inner: Obd2Transport) : Obd2Transport {
    override fun send(request: ByteArray, functional: Boolean) {
        channel.clearRx()
        inner.send(request, functional)
    }

    override fun receive(timeoutMs: Int): ByteArray? = inner.receive(timeoutMs)
}
