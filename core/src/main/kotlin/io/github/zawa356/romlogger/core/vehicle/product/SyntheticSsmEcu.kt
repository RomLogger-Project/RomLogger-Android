package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRanges
import io.github.zawa356.romlogger.core.vehicle.addon.VehicleAddons
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearRequest
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import java.io.IOException
import java.util.ArrayDeque
import kotlin.math.sin

/**
 * The bundled SYNTHETIC product definition (self-made, see the XML comment): the address map of
 * [SyntheticSsmEcu]. Loaded through the class loader so the app's daily build can import it as
 * a synthetic catalog (`store.import("synthetic", bytes(), synthetic = true)`; the store also
 * forces synthetic = true for these exact bytes).
 */
object SyntheticProductDefinition {
    const val RESOURCE = "/io/github/zawa356/romlogger/core/vehicle/product/synthetic_product_definition.xml"
    const val FILE_LABEL = "synthetic"

    /** Invented ROM ID of [SyntheticSsmEcu]; the definition's ECU-specific item is keyed by it. */
    const val ROM_ID_HEX = "5E5E5E5E5E"

    /** IDs of the filler parameters (not standard vocabulary; capacity tests only). */
    val FILLER_IDS: List<String> = (1..12).map { "X$it" }

    private val cached: ByteArray by lazy {
        (SyntheticProductDefinition::class.java.getResourceAsStream(RESOURCE) ?: throw IllegalStateException("missing $RESOURCE"))
            .use { it.readBytes() }
    }
    private val fp: String by lazy { LoggerDefinitionParser.sha256Hex(cached) }

    /** This definition before it had trouble codes: a stored copy is synthetic too. */
    private const val WITHOUT_FAULTS = "eacbc45528809a7100dc55c26f7f2df505f57c25673a6bfc7ad07236b0cd909b"

    /** The same before it had learned values. */
    private const val WITHOUT_LEARNING = "a41006dc90f0bd30aa008b462dc4b67a1c38cba394b9369533ad56aad7c2eb47"

    fun isBundled(bytes: ByteArray): Boolean = LoggerDefinitionParser.sha256Hex(bytes).let { it == fingerprint() || it == WITHOUT_FAULTS || it == WITHOUT_LEARNING }

    /** What an owner would register for [SyntheticSsmEcu]. */
    val LEARNING_RANGES = LearningRanges(revision = "5e".repeat(32), addonId = VehicleAddons.LEGACY_4.id, romId = ROM_ID_HEX, airflow = listOf(5.6, 10.0, 40.0), load = listOf(1.0, 1.5, 2.0, 2.5),
        rpm = listOf(1200.0, 1800.0, 2400.0, 3000.0, 3600.0, 4200.0, 4800.0))

    fun bytes(): ByteArray = cached.copyOf()
    fun fingerprint(): String = fp
}

/** SYNTHETIC trouble codes of [SyntheticSsmEcu]: one present now and stored, one only stored, one address the ECU does not have. */
class SyntheticFaultMemory(
    /** False: the ECU stays silent after a clear request and keeps its codes. */
    @Volatile var answersClear: Boolean = true,
) {
    private val bytes = java.util.concurrent.ConcurrentHashMap(mapOf(0x0E1300 to 0x01, 0x0E1301 to 0x00, 0x0E1302 to 0xFF,
        0x0E1310 to 0x01, 0x0E1311 to 0x02, 0x0E1312 to 0xFF))

    fun byteAt(address: Int): Int? = bytes[address]
    fun set(address: Int, value: Int) { bytes[address] = value }
    fun clear() = bytes.replaceAll { _, v -> if (v == 0xFF) v else 0 }
}

/**
 * SYNTHETIC in-process SSM2 ECU for the multi-parameter product path and capacity tests. Answers
 * only 0xBF (init), 0xA8 (single read) and [clearFaultMemory] with self-made bytes; anything else is ignored (silent
 * ECU). Memory map = [SyntheticProductDefinition]; values are deterministic functions of time.
 *
 * Optional K-Line time model: with [timing] and [advance] each exchange costs
 * [KLineSetting.exchangeMs] (request + ECU latency + response + inter-request gap). [advance]
 * receives whole milliseconds: tests pass a manual clock's advance, a live synthetic demo may pass
 * `Thread::sleep`. A read with nothing pending costs its timeout (blocking-read semantics).
 * [dropEvery] > 0 leaves every n-th read request unanswered (timeout / missing-value tests).
 *
 * **S6-C: data read through this ECU must be labelled [io.github.zawa356.romlogger.core.model.Provenance.SYNTHETIC]**
 * (pass `provenance = Provenance.SYNTHETIC` to SsmEcuSource; never MEASURED).
 */
class SyntheticSsmEcu(
    private val clock: Clock,
    private val timing: KLineSetting? = null,
    private val advance: ((Long) -> Unit)? = null,
    private val echo: Boolean = true,
    private val dropEvery: Int = 0,
    capabilities: ByteArray = DEFAULT_CAPABILITIES,
    /** Ignition on, engine stopped, car standing: engine and vehicle speed are 0. */
    private val atRest: Boolean = false,
    private val faults: SyntheticFaultMemory = SyntheticFaultMemory(),
) : VehicleTransport {
    private val caps = capabilities.copyOf()
    private val rx = ArrayDeque<Byte>()
    private val startMs = clock.nowMs()
    private var carryUs = 0L

    var closed = false
        private set
    var exchanges = 0L
        private set
    var readRequests = 0L
        private set
    var droppedRequests = 0L
        private set
    var bytesOnWire = 0L
        private set

    override fun write(bytes: ByteArray, timeoutMs: Int): Int {
        if (closed) throw IOException("closed")
        val frame = (SsmFrame.parse(bytes) as? SsmOutcome.Ok)?.value ?: return bytes.size
        val req = frame.data()
        val resp: ByteArray = when (frame.command) {
            SsmProtocol.CMD_INIT -> byteArrayOf(SsmProtocol.RESP_INIT.toByte()) + SSM_ID + ROM_ID + caps
            SsmProtocol.CMD_READ_ADDRESSES -> {
                readRequests++
                if (dropEvery > 0 && readRequests % dropEvery == 0L) {
                    droppedRequests++
                    spend(timing?.byteMs(bytes.size))
                    return bytes.size
                }
                val t = (clock.nowMs() - startMs) / 1000.0
                val n = (req.size - 2) / 3
                val out = ByteArray(1 + n)
                out[0] = SsmProtocol.RESP_READ_ADDRESSES.toByte()
                for (i in 0 until n) {
                    val a = ((req[2 + i * 3].toInt() and 0xFF) shl 16) or
                        ((req[3 + i * 3].toInt() and 0xFF) shl 8) or (req[4 + i * 3].toInt() and 0xFF)
                    out[1 + i] = (faults.byteAt(a) ?: if (atRest && a in MOTION) 0 else byteAt(a, t)).toByte()
                }
                out
            }
            else -> return bytes.size
        }
        answer(bytes, resp)
        return bytes.size
    }

    override fun clearFaultMemory(permit: FaultClearPermit) {
        if (closed) throw IOException("closed")
        permit.use()
        val request = FaultClearRequest.bytes()
        if (faults.answersClear) {
            faults.clear()
            answer(request, byteArrayOf(FaultClearRequest.RESPONSE.toByte(), request[8]))
        } else spend(timing?.byteMs(request.size))
    }

    private fun answer(bytes: ByteArray, resp: ByteArray) {
        val respFrame = SsmFrame.response(resp).toBytes()
        exchanges++
        bytesOnWire += bytes.size + respFrame.size
        spend(timing?.exchangeMs(bytes.size, respFrame.size))
        if (echo) bytes.forEach { rx.add(it) }
        respFrame.forEach { rx.add(it) }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        if (rx.isEmpty()) {
            spend(timeoutMs.toDouble())
            return 0
        }
        var n = 0
        while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.poll()
        return n
    }

    override fun close() { closed = true }

    private fun spend(ms: Double?) {
        val adv = advance ?: return
        if (ms == null || ms <= 0) return
        carryUs += (ms * 1000).toLong()
        val whole = carryUs / 1000
        carryUs -= whole * 1000
        if (whole > 0) adv(whole)
    }

    /** Raw byte at [address] at time [t] s, matching the synthetic definition's conversions. */
    private fun byteAt(address: Int, t: Double): Int {
        val rpm = 900 + 1500 * (1 + sin(t / 3.0))
        fun u16(v: Double, hi: Boolean): Int { val r = v.toInt().coerceIn(0, 0xFFFF); return if (hi) r ushr 8 else r and 0xFF }
        fun u8(v: Double) = v.toInt().coerceIn(0, 0xFF)
        return when (address) {
            0x0E1000 -> u16(rpm * 4, true)
            0x0E1001 -> u16(rpm * 4, false)
            0x0E1002 -> u8(40 + 30 * sin(t / 7.0)) // km/h
            0x0E1003 -> u8((10 + 40 * (1 + sin(t / 2.0))) * 2.55) // %
            0x0E1004 -> u8(100 - 30 + 50 * (1 + sin(t / 3.0)) / 2) // kPa relative + 100
            0x0E1005 -> u8(40 + 80 + (t / 60).coerceAtMost(10.0)) // C + 40
            0x0E1006 -> u8(40 + 25.0)
            0x0E1007 -> u8(13.8 / 0.08)
            0x0E1008 -> u16((3 + rpm / 100) * 100, true)
            0x0E1009 -> u16((3 + rpm / 100) * 100, false)
            0x0E100A -> u8(128 + 2 * (15 + 10 * sin(t / 3.0)))
            0x0E100B -> 16 // IAM 1.0
            0x0E100C -> u8(128 * (1 + 0.05 * sin(t / 4.0))) // lambda
            0x0E1100 -> 128 // FBKC 0.0 deg
            in LEARNED -> learnedByte(address)
            in 0x0E1201..0x0E120C -> ((address - 0x0E1200) * 7 + t.toInt()) and 0xFF
            else -> 0
        }
    }

    /** Invented learned values: A to D, IAM, and a table of 8 x 5 with three cells below 0. */
    private fun learnedByte(address: Int): Int {
        val value = when (val a = address - address % 4) {
            0xFF1000 -> 0.054f
            0xFF1008 -> -0.019f
            0xFF1010 -> 0.002f
            0xFF1018 -> 0.017f
            0xFF1100 -> 0.9375f
            else -> (a - 0xFF1114).let { if (it >= 0 && it % 8 == 0) KNOCK_CELLS[it / 8] else null } ?: 0f
        }
        return value.toRawBits() ushr 8 * (3 - address % 4) and 0xFF
    }

    companion object {
        private val LEARNED = 0xFF1000..0xFF13FF
        private val KNOCK_CELLS = mapOf(2 * 5 + 3 to -1.40625f, 3 * 5 + 3 to -2.8125f, 3 * 5 + 4 to -1.40625f)
        private val SSM_ID = byteArrayOf(0x00, 0x00, 0x00)
        /** Engine speed (two bytes) and vehicle speed. */
        private val MOTION = 0x0E1000..0x0E1002
        private val ROM_ID = byteArrayOf(0x5E, 0x5E, 0x5E, 0x5E, 0x5E)

        /** Every capability bit used by the synthetic definition is set. */
        val DEFAULT_CAPABILITIES: ByteArray = byteArrayOf(0xFF.toByte(), 0x07, 0xFF.toByte())

        /**
         * Factory for SsmEcuSource / SsmKLineLink. **Label the data SYNTHETIC.**
         * Each open() is a fresh ECU (time starts at that moment).
         */
        fun transportFactory(
            clock: Clock,
            timing: KLineSetting? = null,
            atRest: Boolean = false,
            faults: SyntheticFaultMemory = SyntheticFaultMemory(),
            advance: ((Long) -> Unit)? = null,
        ): VehicleTransportFactory = VehicleTransportFactory { SyntheticSsmEcu(clock, timing, advance, atRest = atRest, faults = faults) }
    }
}
