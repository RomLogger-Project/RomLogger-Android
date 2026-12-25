package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearAnswer
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.faults.FaultProblem
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadResult
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.core.vehicle.faults.FreezeFrame
import io.github.zawa356.romlogger.core.vehicle.faults.FreezeValue
import io.github.zawa356.romlogger.core.vehicle.faults.ObdClearRequest
import io.github.zawa356.romlogger.core.vehicle.faults.ObdFaults
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.elm327.Elm327Address
import io.github.zawa356.romlogger.j2534.elm327.Elm327Framing
import io.github.zawa356.romlogger.j2534.elm327.Elm327Reply
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.elm327.Elm327SettingResult
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire

/** The control units of a car as [ObdFaultLink] asks them. */
internal interface ObdFaultBus {
    val can: Boolean

    /** The car answers over UDS only. */
    val uds: Boolean

    /** False: a clear request could not be verified before it is executed. */
    val canClear: Boolean

    /** Units that are asked one by one, the engine first; empty = the adapter can only ask all at once. */
    val units: List<Int>

    /**
     * Complete answers that belong to [request], by unit. [unit] null = ask all. A unit that stayed silent
     * is not in the result, one that refused is there with `7F ..`.
     */
    fun ask(unit: Int?, request: ByteArray): Map<Int, List<ByteArray>>

    /** Once to each of [targets], or once to all when null; [present] are the units expected to answer then. */
    fun clear(permit: FaultClearPermit, targets: List<Int>?, present: Set<Int>): FaultClearAnswer
}

/**
 * Trouble codes over generic OBD-II, used by every set: Subaru's CAN generation and the other makes answer
 * these services too. Silence is a failure, never "no codes"; the one exception is a unit that declares
 * zero codes (01 01) and then does not answer 03, which older cars do.
 */
internal class ObdFaultLink(private val bus: ObdFaultBus) : FaultLink {
    /** Of the last reading: every unit that told its codes, and whether a clear would remove any there. */
    private var seen: Map<Int, Boolean> = emptyMap()

    private class Status(val lamp: Boolean, val count: Int)

    private val targets: List<Int?> get() = bus.units.ifEmpty { listOf(null) }

    override fun read(): FaultReadResult {
        seen = emptyMap()
        return if (bus.uds) readUds() else readObd()
    }

    private fun readObd(): FaultReadResult {
        val status = LinkedHashMap<Int, Status>()
        val stored = LinkedHashMap<Int, List<String>>()
        var incomplete = false
        for ((i, target) in targets.withIndex()) {
            val said = bus.ask(target, ObdFaultReads.now(ObdFaultReads.STATUS_PID)).mapNotNull { (unit, a) ->
                a.firstOrNull { it.size >= 6 && it[0] == 0x41.toByte() }?.let { unit to (it[2].toInt() and 0xFF) }
            }.associate { (unit, a) -> unit to Status(a and 0x80 != 0, a and 0x7F) }
            status += said
            val answers = bus.ask(target, ObdFaultReads.codes(ObdFaultReads.STORED))
            for (unit in said.keys + answers.keys + listOfNotNull(target)) {
                val a = answers[unit].orEmpty()
                val codes = ObdFaultReads.decodeCodes(ObdFaultReads.STORED, a, bus.can)
                val count = said[unit]?.count
                when {
                    codes != null -> {
                        stored[unit] = codes
                        if (count != null && codes.size < count) incomplete = true
                    }
                    count == 0 && a.all(::isRefusal) -> stored[unit] = emptyList()
                    // Not a unit with codes of this kind.
                    a.isNotEmpty() && a.all(::isUnsupported) && i > 0 -> Unit
                    else -> incomplete = true
                }
            }
            if (i == 0 && stored.isEmpty()) return FaultReadResult.Failed(FaultProblem.ECU_NO_ANSWER)
        }
        fun more(service: Int): Map<Int, List<String>> = targets.flatMap { target ->
            val answers = bus.ask(target, ObdFaultReads.codes(service))
            // On older buses a unit without such codes may stay silent.
            if (bus.can && target != null && target in stored && target !in answers && service == ObdFaultReads.PENDING) incomplete = true
            answers.mapNotNull { (unit, a) -> ObdFaultReads.decodeCodes(service, a, bus.can)?.let { unit to it } }
        }.toMap()
        val pending = more(ObdFaultReads.PENDING)
        val permanent = if (bus.can) more(ObdFaultReads.PERMANENT) else emptyMap()
        seen = stored.keys.associateWith { stored.getValue(it).isNotEmpty() || !pending[it].isNullOrEmpty() }
        return FaultReadResult.Read(FaultReadout(emptyList(), merged(stored)!!, obd = ObdFaults(
            pending = merged(pending), permanent = merged(permanent), lamp = status.values.map { it.lamp }.takeIf { it.isNotEmpty() }?.any { it },
            incomplete = incomplete, freezeFrame = stored.filterValues { it.isNotEmpty() }.keys.firstNotNullOfOrNull(::freezeFrame))))
    }

    private fun merged(byUnit: Map<Int, List<String>>): List<String>? = byUnit.takeIf { it.isNotEmpty() }?.values?.flatten()?.distinct()?.sorted()

    private fun freezeFrame(unit: Int): FreezeFrame? {
        fun value(pid: Int, size: Int): ByteArray? = bus.ask(unit.takeIf { it in bus.units }, ObdFaultReads.frozen(pid))[unit]
            ?.singleOrNull { it.size >= 3 + size && it[0] == 0x42.toByte() }?.copyOfRange(3, 3 + size)
        val code = value(CAUSE_PID, 2)?.takeIf { c -> c.any { it != 0.toByte() } } ?: return null
        val kept = value(0, 4)?.let { Obd2Pids.decodeBitmap(0, it) }.orEmpty()
        val values = FREEZE_ITEMS.filter { it.key in kept }.mapNotNull { (pid, item) ->
            val def = Obd2Pids.ALL.getValue(pid)
            value(pid, def.length)?.let { FreezeValue(item.name, def.decode(it), item.unit) }
        }
        return FreezeFrame(Obd2Pids.formatDtc(code[0].toInt() and 0xFF, code[1].toInt() and 0xFF), values)
    }

    private fun readUds(): FaultReadResult {
        fun codes(status: Int): List<String>? = merged(targets.flatMap { bus.ask(it, ObdFaultReads.uds(status)).entries }
            .mapNotNull { (unit, a) -> a.singleOrNull()?.let(ObdFaultReads::decodeUds)?.let { unit to it } }.toMap())
        val stored = codes(ObdFaultReads.UDS_CONFIRMED) ?: return FaultReadResult.Failed(FaultProblem.ECU_NO_ANSWER)
        return FaultReadResult.Read(FaultReadout(emptyList(), stored, obd = ObdFaults(pending = codes(ObdFaultReads.UDS_PENDING))))
    }

    override fun motionProblem(): FaultProblem? {
        // Clearing over UDS is another request, which this app does not have.
        if (bus.uds || !bus.canClear) return FaultProblem.NOT_SUPPORTED
        for ((pid, size) in listOf(ObdFaultReads.RPM_PID to 2, ObdFaultReads.SPEED_PID to 1)) {
            val answers = bus.ask(targets.first(), ObdFaultReads.now(pid)).values.flatten()
            if (answers.isEmpty() || answers.any { it.size < 2 + size || it[0] != 0x41.toByte() }) return FaultProblem.MOTION_UNKNOWN
            if (answers.any { a -> (2 until 2 + size).any { a[it] != 0.toByte() } }) return FaultProblem.NOT_AT_REST
        }
        return null
    }

    override fun clear(permit: FaultClearPermit): FaultClearAnswer {
        val withCodes = seen.filterValues { it }.keys.toList()
        if (withCodes.isEmpty()) return FaultClearAnswer.NOT_SENT
        return bus.clear(permit, withCodes.takeIf { bus.units.isNotEmpty() }, seen.keys)
    }

    private class Item(val name: String, val unit: String)

    companion object {
        private const val CAUSE_PID = 0x02

        private fun isRefusal(a: ByteArray) = a.size == 3 && a[0] == 0x7F.toByte()
        private fun isUnsupported(a: ByteArray) = isRefusal(a) && a[2].toInt() in setOf(0x11, 0x12)

        /** Whether [a] answers [request]: the service and, for a value, its PID. "Answer follows" is no answer. */
        fun belongs(a: ByteArray, request: ByteArray): Boolean = when {
            a.isEmpty() -> false
            a[0] == 0x7F.toByte() -> a.size == 3 && a[1] == request[0] && a[2] != 0x78.toByte()
            a[0].toInt() and 0xFF != (request[0].toInt() and 0xFF) + 0x40 -> false
            request[0].toInt() in 1..2 -> a.size > 1 && a[1] == request[1]
            else -> true
        }

        /** One result for the requests of one clear. */
        fun combined(answers: List<FaultClearAnswer>): FaultClearAnswer = when {
            answers.all { it == FaultClearAnswer.ACCEPTED } -> FaultClearAnswer.ACCEPTED
            answers.any { it == FaultClearAnswer.ACCEPTED || it == FaultClearAnswer.UNKNOWN } -> FaultClearAnswer.UNKNOWN
            FaultClearAnswer.REFUSED in answers -> FaultClearAnswer.REFUSED
            else -> FaultClearAnswer.NOT_SENT
        }

        /** What tells most about the moment, with the names and units of the ordinary items. */
        private val FREEZE_ITEMS: Map<Int, Item> by lazy {
            val catalog = DefinedObdCatalog(null)
            val byPid = catalog.items.mapNotNull { i -> (catalog.recipes[i.parameterId] as? Recipe.Pid)?.let { it.pid to Item(i.name, i.unit) } }.toMap()
            listOf(0x0C, 0x0D, 0x04, 0x05, 0x0F, 0x0B, 0x10, 0x11, 0x0E, 0x06, 0x07).associateWith(byPid::getValue)
        }
    }
}

internal class Elm327FaultBus(private val session: Elm327Session) : ObdFaultBus {
    private val info = checkNotNull(session.info) { "session is not started" }
    private val extended = info.protocol.framing == Elm327Framing.CAN_29BIT
    override val can get() = info.protocol.isCan
    override val uds get() = info.obdOnUds
    override val canClear get() = session.verifiesInput

    override val units: List<Int> by lazy {
        val engine = if (extended) 0x18DAF110 else 0x7E8
        val all = if (!can) emptyList() else if (info.headersShown) info.ecus.sortedBy { it != engine } else listOf(engine)
        if (all.isNotEmpty() && select(all.first())) all else emptyList()
    }

    private fun select(unit: Int): Boolean = address(unit)?.let { session.select(it) } == Elm327SettingResult.OK
    private fun address(unit: Int) = Elm327Address.obd(unit, functional = false, extended)

    override fun ask(unit: Int?, request: ByteArray): Map<Int, List<ByteArray>> {
        if (unit != null && !select(unit)) return emptyMap()
        // Without senders the answers of several units cannot be told apart.
        if (unit == null && !info.headersShown && info.responders != 1) return emptyMap()
        val messages = (session.request(request) as? Elm327Reply.Messages)?.messages.orEmpty()
        return messages.filter { (unit == null || it.ecu == null || it.ecu == unit) && ObdFaultLink.belongs(it.payload, request) }
            .groupBy({ it.ecu ?: unit ?: NAMELESS }, { it.payload })
    }

    override fun clear(permit: FaultClearPermit, targets: List<Int>?, present: Set<Int>): FaultClearAnswer =
        session.clearFaults(permit, targets?.mapNotNull(::address), present - NAMELESS)

    private companion object {
        const val NAMELESS = -1
    }
}

/** [transports] by response id, each bound to one unit; [others] finds units besides the engine, once. */
internal class OpenPortFaultBus(
    private val wire: OpenPortUsbCanWire,
    override val uds: Boolean,
    private val responseMs: Int,
    engine: Obd2Transport,
    private val transmission: () -> Obd2Transport?,
) : ObdFaultBus {
    private val transports = LinkedHashMap<Int, Obd2Transport>().apply { put(ENGINE, engine) }
    override val can get() = true
    override val canClear get() = true

    override val units: List<Int> by lazy {
        // It exists if it answers what every OBD-II unit answers.
        if (!uds) transmission()?.let { t ->
            transports[TRANSMISSION] = t
            if (ask(TRANSMISSION, ObdFaultReads.now(ObdFaultReads.STATUS_PID)).isEmpty()) transports.remove(TRANSMISSION)
        }
        transports.keys.toList()
    }

    override fun ask(unit: Int?, request: ByteArray): Map<Int, List<ByteArray>> {
        val t = transports[unit] ?: return emptyMap()
        return try {
            t.send(request, functional = false)
            receive(t, request)?.let { mapOf(unit!! to listOf(it)) }.orEmpty()
        } catch (_: Obd2TransportException) {
            emptyMap()
        }
    }

    private fun receive(t: Obd2Transport, request: ByteArray): ByteArray? {
        var deadline = System.nanoTime() + responseMs * NS
        var pending = 0
        while (true) {
            val left = ((deadline - System.nanoTime()) / NS).toInt()
            val a = (if (left > 0) t.receive(left) else null) ?: return null
            if (ObdFaultLink.belongs(a, request)) return a
            if (a.size == 3 && a[0] == 0x7F.toByte() && a[1] == request[0] && ++pending <= MAX_PENDING) deadline = System.nanoTime() + PENDING_MS * NS
        }
    }

    override fun clear(permit: FaultClearPermit, targets: List<Int>?, present: Set<Int>): FaultClearAnswer =
        ObdFaultLink.combined(wire.clearFaults(permit, targets.orEmpty().map { it - RESPONSE_OFFSET }) { requestId ->
            val a = try { receive(transports.getValue(requestId + RESPONSE_OFFSET), ObdClearRequest.bytes()) } catch (_: Obd2TransportException) { null } catch (_: J2534Exception) { null }
            when {
                a == null -> FaultClearAnswer.UNKNOWN
                a[0].toInt() and 0xFF == ObdClearRequest.RESPONSE -> FaultClearAnswer.ACCEPTED
                else -> FaultClearAnswer.REFUSED
            }
        })

    companion object {
        const val ENGINE = 0x7E8
        const val TRANSMISSION = 0x7E9
        private const val RESPONSE_OFFSET = 8
        private const val NS = 1_000_000L
        private const val MAX_PENDING = 3
        private const val PENDING_MS = 2_000L
    }
}
