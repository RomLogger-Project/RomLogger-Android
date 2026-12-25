package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.can.CanBusDisconnectedException
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.IsoTpConfig
import io.github.zawa356.romlogger.j2534.can.IsoTpLink
import io.github.zawa356.romlogger.j2534.can.IsoTpListener
import io.github.zawa356.romlogger.j2534.can.MonotonicClock
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pretend vehicle for tests and demos: invented identifiers, layouts and values that belong
 * to no maker. The definition is written in the file format of the shipped ones.
 */
object SyntheticManufacturerVehicle {
    const val DEFINITION_TEXT = """
source | invented | none | invented for this project
set | synthetic | Synthetic
scope | pretend vehicle, no real counterpart
synthetic | yes
ecu | engine | 7E0 | 7E8 | 3 | takes up to three identifiers per request
ecu | gearbox | 18DA1EF1 | 18DAF11E | 1 | 29-bit addressing
param | oil_temp | engine | 22 | 4001 | 1 | 0:1 | u | 1 | -40 | °C | -40..180 | SYNTHETIC | invented | Oil temperature |
param | boost | engine | 22 | 4002 | 2 | 0:2 | u | 0.1 | 0 | kPa | 10..400 | SYNTHETIC | invented | Boost pressure, absolute |
param | knock | engine | 22 | 4003 | 2 | 0:2 | s | 0.01 | 0 | deg | -20..5 | SYNTHETIC | invented | Knock correction |
param | rpm | engine | 22 | 4010 | 20+ | 16:2le | u | 0.25 | 0 | rpm | 0..9000 | SYNTHETIC | invented | Engine speed (low byte first) |
param | gear | engine | 22 | 4010 | 20+ | 18:1/4:3 | u | 1 | 0 | gear | 0..7 | SYNTHETIC | invented | Gear (bits 4 to 6) |
param | egt_1 | engine | 22 | F478 | 5+ | 1:2?0.0 | u | 0.1 | -40 | °C | -40..1100 | SYNTHETIC | invented | Exhaust temperature 1 (bit 0 of the first byte: fitted) |
param | egt_2 | engine | 22 | F478 | 5+ | 3:2?0.1 | u | 0.1 | -40 | °C | -40..1100 | SYNTHETIC | invented | Exhaust temperature 2 (bit 1 of the first byte: fitted) |
param | coolant_temp | engine | 21 | 05 | 3 | 1:1 | u | 1 | -40 | °C | -40..150 | SYNTHETIC | invented | Coolant temperature |
param | atf | gearbox | 22 | 5001 | 2 | 0:2 | s | 0.0625 | 0 | °C | -40..200 | SYNTHETIC | invented | Transmission fluid temperature |
"""

    fun definition(): ManufacturerDefinition = ManufacturerDefinitionParser.parse("synthetic", DEFINITION_TEXT).single()

    /** Records of the engine unit by (service, identifier). */
    fun engineRecords(): Map<Pair<Int, Int>, ByteArray> = mapOf(
        (0x22 to 0x4001) to byteArrayOf(130.toByte()),                    // 90 °C
        (0x22 to 0x4002) to byteArrayOf(0x07, 0x08),                      // 180.0 kPa
        (0x22 to 0x4003) to byteArrayOf(0xFE.toByte(), 0xD4.toByte()),    // -3.00 deg
        (0x22 to 0x4010) to ByteArray(24).also { it[16] = 0x10; it[17] = 0x27; it[18] = 0xBA.toByte() }, // 2500 rpm, gear 3
        (0x22 to 0xF478) to byteArrayOf(0x01, 0x11, 0x94.toByte(), 0, 0), // sensor 1: 410 °C, sensor 2 not fitted
        (0x21 to 0x05) to byteArrayOf(0, 125, 0),                         // 85 °C
    )

    /** Records of the gearbox unit. */
    fun gearboxRecords(): Map<Pair<Int, Int>, ByteArray> = mapOf((0x22 to 0x5001) to byteArrayOf(0x05, 0x50)) // 85 °C
}

/**
 * Pretend control unit on a [VirtualCanBus] that answers 0x21 and 0x22 from a table over
 * ISO-TP (synthetic tests only). Other services get NRC 0x11, unknown identifiers NRC 0x31;
 * in a combined 0x22 request unknown identifiers are left out as ISO 14229-1 allows.
 * It has no writable state: there is no service that could change it.
 */
class VirtualManufacturerEcu @JvmOverloads constructor(
    bus: VirtualCanBus,
    /** Data bytes after the echoed identifier, by (service, identifier). */
    @Volatile var records: Map<Pair<Int, Int>, ByteArray>,
    val requestId: Int = 0x7E0,
    val responseId: Int = 0x7E8,
    clock: MonotonicClock = MonotonicClock.SYSTEM,
) : AutoCloseable {
    val extended: Boolean = requestId > 0x7FF

    /** Do not answer anything. */
    @Volatile var silent = false

    /** Never answer requests that contain one of these identifiers. */
    @Volatile var silentIdentifiers: Set<Int> = emptySet()

    /** Answer (service, first identifier) with `7F service nrc`. Identifier -1 for any. */
    @Volatile var negativeOverrides: Map<Pair<Int, Int>, Int> = emptyMap()

    /** Send this many `7F sid 78` before the real answer. */
    @Volatile var responsePendingCount = 0

    /** Added to (or, if negative, cut from) the end of these identifiers' records. */
    @Volatile var lengthErrors: Map<Int, Int> = emptyMap()

    /** Combined requests with more identifiers than this get NRC 0x13. */
    @Volatile var maxIdentifiers = 8

    /** Hold back the answers to these identifiers; they are sent just before the next answer. */
    @Volatile var lateIdentifiers: Set<Int> = emptySet()

    /** Replace the echoed identifier of every answer (a unit that answers something else). */
    @Volatile var echoInstead: Int? = null

    /** Requests seen, for assertions. */
    val requests: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    private var held: ByteArray? = null
    private val port = bus.attach("maker-ecu-%X".format(responseId))

    @Volatile
    private var running = true

    private val link = IsoTpLink(IsoTpConfig(fcPadding = true), clock, { port.send(CanFrame(responseId, extended, it)) }, object : IsoTpListener {
        override fun onRxComplete(payload: ByteArray, paddingError: Boolean) = handle(payload)
    })

    private val worker = Thread({ run() }, "virtual-maker-ecu-${SEQ.incrementAndGet()}").apply {
        isDaemon = true
        start()
    }

    private fun run() {
        try {
            while (running) {
                val frame = port.poll(1_000L)
                if (frame != null && frame.extended == extended && frame.id == requestId) link.onFrame(frame.data)
                link.tick()
            }
        } catch (_: CanBusDisconnectedException) {
        } catch (_: InterruptedException) {
        }
    }

    private fun handle(req: ByteArray) {
        requests += req.copyOf()
        if (silent || req.isEmpty()) return
        val sid = req[0].toInt() and 0xFF
        val ids = identifiers(req)
        if (ids != null && ids.any { it in silentIdentifiers }) return
        val answer = answer(sid, ids)
        if (ids != null && ids.any { it in lateIdentifiers }) {
            held = answer
            return
        }
        held?.let { respond(it) }
        held = null
        repeat(responsePendingCount) { respond(byteArrayOf(0x7F, sid.toByte(), 0x78)) }
        respond(answer)
    }

    /** Null when the request has no complete identifiers or the service has none. */
    private fun identifiers(req: ByteArray): List<Int>? {
        val service = ReadService.entries.firstOrNull { it.sid == (req[0].toInt() and 0xFF) } ?: return null
        val n = service.identifierBytes
        if (req.size == 1 || (req.size - 1) % n != 0) return null
        return (1 until req.size step n).map { at -> (0 until n).fold(0) { acc, i -> (acc shl 8) or (req[at + i].toInt() and 0xFF) } }
    }

    private fun answer(sid: Int, ids: List<Int>?): ByteArray {
        fun negative(nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())
        (negativeOverrides[sid to (ids?.first() ?: -1)] ?: negativeOverrides[sid to -1])?.let { return negative(it) }
        val service = ReadService.entries.firstOrNull { it.sid == sid } ?: return negative(0x11)
        if (ids == null || ids.size > maxIdentifiers || (service == ReadService.LOCAL_ID && ids.size > 1)) return negative(0x13)
        val out = mutableListOf(service.positiveSid.toByte())
        for (id in ids) {
            val data = records[sid to id] ?: continue
            val echo = echoInstead ?: id
            for (i in service.identifierBytes - 1 downTo 0) out += (echo ushr (8 * i)).toByte()
            out += data.copyOf((data.size + (lengthErrors[id] ?: 0)).coerceAtLeast(0)).toList()
        }
        return if (out.size == 1) negative(0x31) else out.toByteArray()
    }

    private fun respond(payload: ByteArray) {
        // A response while a previous multi-frame answer is still running is dropped (ECU busy).
        if (!link.isTransmitting) link.send(payload, true)
    }

    override fun close() {
        running = false
        port.close()
        worker.interrupt()
        runCatching { worker.join(500) }
    }

    private companion object {
        val SEQ = AtomicInteger()
    }
}
