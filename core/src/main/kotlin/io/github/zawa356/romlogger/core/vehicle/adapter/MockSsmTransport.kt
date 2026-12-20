package io.github.zawa356.romlogger.core.vehicle.adapter

import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import java.io.IOException
import java.util.ArrayDeque
import java.util.Random

/**
 * SYNTHETIC SSM2 ECU in process. Answers 0xBF and 0xA8 with self-made bytes; anything
 * else gets no answer (like a silent ECU). The SSM/ROM IDs are invented
 * ([SYNTHETIC_ROM_ID]) and the memory contents are a deterministic function of time and
 * [seed]; nothing here comes from a vehicle or a definition file.
 *
 * Memory map (invented, matches [MockSsmCatalog]):
 * 0x000100..0x000101 engine speed raw (u16, rpm*4), 0x000102 coolant raw (°C+40),
 * 0x000103 throttle raw (%*2.55). Unmapped addresses read 0x00.
 *
 * Internal so that it can only be reached through [VehicleAdapterRegistry] (MOCK adapter),
 * which labels its data [io.github.zawa356.romlogger.core.model.Provenance.SYNTHETIC]; a
 * direct `SsmEcuSource(MockSsmTransport)` with the MEASURED default is impossible outside
 * this module.
 */
internal class MockSsmTransport(
    private val clock: Clock,
    private val seed: Long = 1L,
) : VehicleTransport {
    private val rx = ArrayDeque<Byte>()
    private val random = Random(seed)
    private val startMs = clock.nowMs()

    @Volatile
    var closed = false
        private set

    override fun write(bytes: ByteArray, timeoutMs: Int): Int {
        if (closed) throw IOException("closed")
        val frame = (SsmFrame.parse(bytes) as? SsmOutcome.Ok)?.value ?: return bytes.size
        val req = frame.data()
        val resp: ByteArray = when (frame.command) {
            SsmProtocol.CMD_INIT -> byteArrayOf(SsmProtocol.RESP_INIT.toByte()) + SYNTHETIC_SSM_ID + SYNTHETIC_ROM_ID + CAPS
            SsmProtocol.CMD_READ_ADDRESSES -> {
                val sample = sample()
                val n = (req.size - 2) / 3
                val out = ByteArray(1 + n)
                out[0] = SsmProtocol.RESP_READ_ADDRESSES.toByte()
                for (i in 0 until n) {
                    val a = ((req[2 + i * 3].toInt() and 0xFF) shl 16) or
                        ((req[3 + i * 3].toInt() and 0xFF) shl 8) or (req[4 + i * 3].toInt() and 0xFF)
                    out[1 + i] = sample.byteAt(a).toByte()
                }
                out
            }
            else -> return bytes.size
        }
        synchronized(rx) { SsmFrame.response(resp).toBytes().forEach { rx.add(it) } }
        return bytes.size
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        synchronized(rx) {
            if (rx.isEmpty()) return 0
            var n = 0
            while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.poll()
            return n
        }
    }

    override fun close() { closed = true }

    /** One consistent snapshot of the synthetic memory, so multi-byte values never tear. */
    private class Sample(val rpmRaw: Int, val coolantRaw: Int, val throttleRaw: Int) {
        fun byteAt(address: Int): Int = when (address) {
            0x000100 -> rpmRaw ushr 8
            0x000101 -> rpmRaw and 0xFF
            0x000102 -> coolantRaw
            0x000103 -> throttleRaw
            else -> 0
        }
    }

    private fun sample(): Sample {
        val t = (clock.nowMs() - startMs) / 1000.0
        val rpm = 900 + 1500 * (1 + kotlin.math.sin(t / 3.0)) + random.nextInt(20)
        return Sample(
            rpmRaw = (rpm * 4).toInt().coerceIn(0, 0xFFFF),
            coolantRaw = (40 + 60 + (t / 10).coerceAtMost(30.0)).toInt().coerceIn(0, 255),
            throttleRaw = ((10 + 40 * (1 + kotlin.math.sin(t / 2.0))) * 2.55).toInt().coerceIn(0, 255),
        )
    }

    companion object {
        /** Invented identifiers, recognisable as synthetic. */
        internal val SYNTHETIC_SSM_ID: ByteArray = byteArrayOf(0x00, 0x00, 0x00)
        internal val SYNTHETIC_ROM_ID: ByteArray = byteArrayOf(0x00, 0x5E, 0x5E, 0x5E, 0x5E) // "^^^^" filler, not a real ROM
        private val CAPS: ByteArray = byteArrayOf(0x00, 0x00, 0x00)
    }
}

/**
 * SSM addresses of [MockSsmTransport]'s invented memory map, keyed by the standard ECU
 * parameter IDs. For the mock path only; real addresses come from a user-supplied
 * definition file (owner decision, not bundled).
 */
object MockSsmCatalog {
    fun catalog(): Map<String, SsmParameterAddress> = listOf(
        SsmParameterAddress.contiguous(SP.ENGINE_SPEED.parameterId, 0x000100, 2) { b ->
            (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0
        },
        SsmParameterAddress.contiguous(SP.COOLANT_TEMP.parameterId, 0x000102, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 },
        SsmParameterAddress.contiguous(SP.THROTTLE.parameterId, 0x000103, 1) { b -> (b[0].toInt() and 0xFF) / 2.55 },
    ).associateBy { it.parameterId }
}
