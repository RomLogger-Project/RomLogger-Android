package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.can.CanBusDisconnectedException
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.IsoTpConfig
import io.github.zawa356.romlogger.j2534.can.IsoTpLink
import io.github.zawa356.romlogger.j2534.can.IsoTpListener
import io.github.zawa356.romlogger.j2534.can.MonotonicClock
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synthetic data set of a pretend vehicle. All values are invented; the default VIN is not
 * a real vehicle's VIN (no check digit, starts with "SYNTH").
 */
class Obd2VehicleProfile(
    /** Mode 01 data bytes (after `41 <pid>`) per supported PID (bitmap PIDs excluded). */
    val mode01: Map<Int, ByteArray>,
    val vin: String,
    /** Stored DTCs as 2-byte codes for mode 03. */
    val storedDtcs: List<Int> = emptyList(),
) {
    companion object {
        const val SYNTHETIC_VIN = "SYNTH0BD2TEST0001"

        @JvmStatic
        fun synthetic(): Obd2VehicleProfile = Obd2VehicleProfile(
            mode01 = mapOf(
                0x05 to byteArrayOf(0x7B),                       // 83 °C
                0x0C to byteArrayOf(0x1A, 0xF8.toByte()),       // 1726 rpm
                0x0D to byteArrayOf(0x3C),                       // 60 km/h
                0x0F to byteArrayOf(0x46),                       // 30 °C
                0x10 to byteArrayOf(0x01, 0x90.toByte()),       // 4.00 g/s
                0x11 to byteArrayOf(0x33),                       // 20 %
                0x42 to byteArrayOf(0x36, 0xB0.toByte()),       // 14.000 V
            ),
            vin = SYNTHETIC_VIN,
        )
    }
}

/**
 * Pretend OBD-II ECU on a [VirtualCanBus] (synthetic tests only). Answers the read-only
 * SAE J1979 services 01, 03 and 09 over ISO-TP; anything else gets NRC 0x11 on physical
 * requests and silence on functional ones. Unsupported PIDs are silent, as J1979 requires.
 * Fault knobs model ECUs that misbehave.
 */
class VirtualObd2Ecu @JvmOverloads constructor(
    bus: VirtualCanBus,
    @Volatile var profile: Obd2VehicleProfile = Obd2VehicleProfile.synthetic(),
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    val physicalRequestId: Int = 0x7E0,
    val responseId: Int = 0x7E8,
    val functionalRequestId: Int = 0x7DF,
    isoTp: IsoTpConfig = IsoTpConfig(fcPadding = true),
    /** Pad responses to 8 bytes (most CAN OBD ECUs do). */
    private val padResponses: Boolean = true,
    /** True for an ECU on 29-bit identifiers (e.g. 0x18DA10F1 → 0x18DAF110, functional 0x18DB33F1). */
    val extended: Boolean = false,
) : AutoCloseable {

    /** Do not answer anything (ECU off / wrong bus). */
    @Volatile var silent = false

    /** Answer (service, pid) with `7F service nrc` instead of data. pid = -1 for any. */
    @Volatile var negativeOverrides: Map<Pair<Int, Int>, Int> = emptyMap()

    /** Send this many `7F sid 78` (response pending) before the real answer. */
    @Volatile var responsePendingCount = 0

    /** Truncate the data of these mode 01 PIDs by one byte (decode error testing). */
    @Volatile var truncatedPids: Set<Int> = emptySet()

    /** Mode 01 PIDs the bitmap announces but the ECU never answers (a misbehaving ECU). */
    @Volatile var silentPids: Set<Int> = emptySet()

    /** Trouble codes; null = only [Obd2VehicleProfile.storedDtcs] over service 03. */
    @Volatile var faults: VirtualObdFaults? = null

    /** Requests seen, payload hex, for assertions. */
    val requests: MutableList<ByteArray> = java.util.Collections.synchronizedList(mutableListOf())

    private val port = bus.attach("obd-ecu-%03X".format(responseId))
    private val lock = Any()

    @Volatile
    private var running = true

    private val link = IsoTpLink(isoTp, clock, { port.send(CanFrame(responseId, extended, it)) }, object : IsoTpListener {
        override fun onRxComplete(payload: ByteArray, paddingError: Boolean) = handle(payload, functional = false)
    })

    private val worker = Thread({ run() }, "virtual-obd-ecu-${SEQ.incrementAndGet()}").apply {
        isDaemon = true
        start()
    }

    private fun run() {
        try {
            while (running) {
                val frame = port.poll(1_000L)
                synchronized(lock) {
                    if (frame != null && frame.extended == extended) {
                        when (frame.id) {
                            physicalRequestId -> link.onFrame(frame.data)
                            functionalRequestId -> {
                                // Functional requests are single frames only.
                                val d = frame.data
                                val len = if (d.isNotEmpty()) d[0].toInt() and 0xFF else 0
                                if (len in 1..7 && len <= d.size - 1) handle(d.copyOfRange(1, 1 + len), functional = true)
                            }
                        }
                    }
                    link.tick()
                }
            }
        } catch (_: CanBusDisconnectedException) {
        } catch (_: InterruptedException) {
        }
    }

    private fun handle(req: ByteArray, functional: Boolean) {
        requests += req.copyOf()
        if (silent || req.isEmpty()) return
        val sid = req[0].toInt() and 0xFF
        val firstPid = if (req.size > 1) req[1].toInt() and 0xFF else -1
        val nrc = negativeOverrides[sid to firstPid] ?: negativeOverrides[sid to -1]
        if (nrc != null) {
            respond(byteArrayOf(0x7F, sid.toByte(), nrc.toByte()))
            return
        }
        val f = faults?.takeIf { it.handles(req) }
        val answer: ByteArray? = if (f != null) f.answer(req) else when (sid) {
            0x01 -> mode01(req, functional)
            0x09 -> mode09(req, functional)
            0x03 -> if (req.size == 1) mode03() else negative(sid, 0x12, functional)
            else -> negative(sid, 0x11, functional)
        }
        if (answer == null) return
        repeat(responsePendingCount) { respond(byteArrayOf(0x7F, sid.toByte(), 0x78)) }
        respond(answer)
    }

    private fun negative(sid: Int, nrc: Int, functional: Boolean): ByteArray? =
        if (functional) null else byteArrayOf(0x7F, sid.toByte(), nrc.toByte())

    private fun supportedMode01(): Set<Int> {
        val data = profile.mode01.keys
        val all = data.toMutableSet()
        // Bitmap PID B is supported when anything above it exists; it is announced in the previous bitmap.
        for (base in 0x20..0xE0 step 0x20) if (data.any { it > base }) all += base
        return all
    }

    private fun mode01(req: ByteArray, functional: Boolean): ByteArray? {
        if (req.size !in 2..7) return negative(0x01, 0x12, functional)
        val supported = supportedMode01()
        val out = mutableListOf<Byte>(0x41)
        for (i in 1 until req.size) {
            val pid = req[i].toInt() and 0xFF
            val data: ByteArray? = when {
                Obd2Pids.isBitmapPid(pid) && (pid == 0 || pid in supported) -> Obd2Pids.encodeBitmap(pid, supported)
                Obd2Pids.isBitmapPid(pid) -> null
                pid in silentPids -> null
                else -> profile.mode01[pid]?.let { if (pid in truncatedPids) it.copyOf(it.size - 1) else it }
            }
            if (data != null) {
                out += pid.toByte()
                out.addAll(data.toList())
            }
        }
        return if (out.size == 1) null else out.toByteArray() // nothing supported: stay silent
    }

    private fun mode09(req: ByteArray, functional: Boolean): ByteArray? {
        if (req.size != 2) return negative(0x09, 0x12, functional)
        return when (req[1].toInt() and 0xFF) {
            0x00 -> byteArrayOf(0x49, 0x00) + Obd2Pids.encodeBitmap(0x00, setOf(0x02))
            0x02 -> byteArrayOf(0x49, 0x02, 0x01) + profile.vin.toByteArray(Charsets.US_ASCII)
            else -> null
        }
    }

    private fun mode03(): ByteArray {
        val dtcs = profile.storedDtcs
        val out = ByteArray(2 + dtcs.size * 2)
        out[0] = 0x43
        out[1] = dtcs.size.toByte()
        dtcs.forEachIndexed { i, c ->
            out[2 + i * 2] = (c ushr 8).toByte()
            out[3 + i * 2] = c.toByte()
        }
        return out
    }

    private fun respond(payload: ByteArray) {
        // A response while a previous multi-frame answer is still running is dropped (ECU busy).
        if (link.isTransmitting) return
        link.send(payload, padResponses)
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
