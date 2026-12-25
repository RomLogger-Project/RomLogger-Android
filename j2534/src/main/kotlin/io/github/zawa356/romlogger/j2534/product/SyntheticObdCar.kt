package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Protocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinition
import io.github.zawa356.romlogger.j2534.maker.ManufacturerEcu
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.VirtualObdFaults
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReads
import kotlin.math.roundToInt
import kotlin.math.sin

/** The made-up car of [ObdProduct.synthetic]: every value is invented and slowly moves up and down. */
internal object SyntheticObdCar {
    private const val PERIOD_S = 20.0

    /** A misfire that was confirmed and a mixture code that was seen once. */
    fun faults() = VirtualObdFaults(listOf(0x0301), listOf(0x0171), emptyList(), mapOf(
        0x04 to byteArrayOf(140.toByte()), 0x05 to byteArrayOf(125), 0x0C to byteArrayOf(0x2E, 0xE0.toByte()), 0x0D to byteArrayOf(62), 0x0F to byteArrayOf(70)))

    fun link(maker: ManufacturerDefinition?, quirks: Elm327Quirks = Elm327Quirks(), faults: VirtualObdFaults? = null, atRest: Boolean = false): VirtualElm327 {
        val extended = maker != null && maker.ecus.all { it.extended }
        val protocol = if (extended) Elm327Protocol.CAN_29BIT_500K else Elm327Protocol.CAN_11BIT_500K
        val engine = VirtualElm327.defaultAddress(protocol)
        val units = maker?.ecus.orEmpty().filter { it.extended == extended }
        val engineRecords = units.firstOrNull { it.responseId == engine && it.target == null }?.let { records(maker!!, it) }.orEmpty()
        val others = units.filter { it.responseId != engine }.map { VirtualElmEcu(it.responseId, null, it.requestId, records(maker!!, it), it.target) }
        return VirtualElm327(protocol, quirks, listOf(VirtualElmEcu(engine, Obd2VehicleProfile(if (atRest) STILL else Moving(), Obd2VehicleProfile.SYNTHETIC_VIN), records = engineRecords, faults = faults)) + others)
    }

    /** The core's made-up SSM ECU behind the CAN form of its requests. */
    fun ssmOverCan(faults: VirtualObdFaults? = null, atRest: Boolean = false): VirtualElm327 {
        val ecu = SyntheticSsmEcu(SystemClock, echo = false)
        val buffer = ByteArray(512)
        return VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, if (atRest) Obd2VehicleProfile(STILL, Obd2VehicleProfile.SYNTHETIC_VIN) else Obd2VehicleProfile.synthetic(), faults = faults, other = { request ->
            if (SsmCanReads.refusal(0x7E0, request) != null) null else {
                val body = if (request.size == 1) byteArrayOf(SsmProtocol.CMD_INIT.toByte()) else request
                val frame = byteArrayOf(SsmProtocol.HEADER.toByte(), SsmProtocol.ADDR_ECU.toByte(), SsmProtocol.ADDR_TESTER.toByte(), body.size.toByte()) + body
                ecu.write(frame + SsmProtocol.checksum(frame).toByte(), 100)
                val n = ecu.read(buffer, 1)
                // Header and checksum do not exist on CAN, and the identification has another number.
                buffer.copyOfRange(4, n - 1).also { if (request.size == 1) it[0] = 0xEA.toByte() }
            }
        })))
    }

    /** Every parameter group at a constant, invented value. */
    fun truck(quirks: Elm327Quirks = Elm327Quirks()) = VirtualElm327(quirks = quirks, ecus = emptyList()).apply {
        broadcasts = mapOf(
            0xF004 to intArrayOf(0xFF, 0xFF, 0xFF, 0x80, 0x25, 0xFF, 0xFF, 0xFF), // 1200 rpm
            0xF003 to intArrayOf(0xFF, 100, 45, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
            0xFEF1 to intArrayOf(0xFF, 0x00, 0x50, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF), // 80 km/h
            0xFEEE to intArrayOf(125, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
            0xFEEF to intArrayOf(0xFF, 0xFF, 0xFF, 100, 0xFF, 0xFF, 0xFF, 0xFF),
            0xFEF2 to intArrayOf(0x90, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
            0xFEF6 to intArrayOf(0xFF, 60, 70, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
            0xFEF7 to intArrayOf(0xFF, 0xFF, 0xFF, 0xFF, 0x30, 0x02, 0xFF, 0xFF),
            0xFEF5 to intArrayOf(202, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
        ).mapValues { (_, v) -> ByteArray(8) { v[it].toByte() } }
    }

    /** Mode 01 data that follow the time. No PID beyond a turbo petrol engine's usual ones. */
    private class Moving(private val still: Map<Int, ByteArray> = STILL) : Map<Int, ByteArray> by still {
        override fun get(key: Int): ByteArray? {
            if (key !in still) return null
            val w = (1 + sin(System.nanoTime() / 1e9 * 2 * Math.PI / PERIOD_S)) / 2 // 0..1
            fun byte(from: Double, to: Double) = byteArrayOf((from + (to - from) * w).roundToInt().toByte())
            fun word(from: Double, to: Double) = (from + (to - from) * w).roundToInt().let { byteArrayOf((it shr 8).toByte(), it.toByte()) }
            return when (key) {
                0x04 -> byte(50.0, 220.0)
                0x0B -> byte(35.0, 210.0)
                0x0C -> word(800.0 * 4, 6_000.0 * 4)
                0x0D -> byte(0.0, 100.0)
                0x0E -> byte(150.0, 180.0)
                0x10 -> word(400.0, 15_000.0)
                0x11 -> byte(30.0, 230.0)
                else -> still[key]
            }
        }
    }

    private val STILL = mapOf(
        0x04 to 1, 0x05 to 1, 0x06 to 1, 0x07 to 1, 0x0B to 1, 0x0C to 2, 0x0D to 1, 0x0E to 1, 0x0F to 1, 0x10 to 2, 0x11 to 1,
        0x33 to 1, 0x42 to 2, 0x46 to 1, 0x5C to 1,
    ).mapValues { (pid, size) ->
        when (pid) {
            0x05 -> byteArrayOf(128.toByte())          // 88 °C
            0x06, 0x07 -> byteArrayOf(130.toByte())    // 1.6 %
            0x0F -> byteArrayOf(75)                    // 35 °C
            0x33 -> byteArrayOf(101)
            0x42 -> byteArrayOf(0x36, 0xB0.toByte())   // 14.0 V
            0x46 -> byteArrayOf(62)                    // 22 °C
            0x5C -> byteArrayOf(135.toByte())          // 95 °C
            else -> ByteArray(size)
        }
    }

    /** For each record the constant filling that gives the most fields a plausible value. */
    private fun records(d: ManufacturerDefinition, ecu: ManufacturerEcu): Map<Pair<Int, Int>, ByteArray> =
        d.parameters.filter { it.record.ecu == ecu }.groupBy { it.record }.map { (record, fields) ->
            val fillings = (0..255).map { v -> ByteArray(fields.maxOf { it.decoder.dataLength }) { v.toByte() } }
            (record.service.sid to record.identifier) to fillings.maxBy { b -> fields.count { p -> p.decoder.decode(b)?.let { it in p.plausible } == true } }
        }.toMap()
}
