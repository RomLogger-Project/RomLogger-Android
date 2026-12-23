package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Measures SsmReader polling over the timed SYNTHETIC ECU (virtual K-Line clock) for 4/8/12/20
 * items. Writes the table to build/reports/s6b/throughput.md (copied into
 * docs/progress/S6-B-catalog.md). Virtual ECU; not a vehicle measurement.
 */
class ProductThroughputTest {
    private val timing = KLineSetting()
    private val def = LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().inputStream())
    private val catalog = DefinitionProductCatalog.build(def, "synthetic", 0L, true)
    private val order = listOf(SP.ENGINE_SPEED, SP.VEHICLE_SPEED, SP.THROTTLE, SP.COOLANT_TEMP, SP.BOOST, SP.INTAKE_AIR_TEMP,
        SP.BATTERY_VOLTAGE, SP.MAF, SP.IGNITION_TIMING, SP.IAM, SP.KNOCK_CORRECTION, SP.AFR).map { it.parameterId }

    data class Row(val items: Int, val addresses: Int, val requests: Int, val bytes: Long, val cycleMs: Double,
                   val hz: Double, val estMs: Double, val missing: Int, val timeouts: Int, val cycles: Int, val drop: Int)

    private fun run(n: Int, cycles: Int = 50, dropEvery: Int = 0): Row {
        val clock = ManualClock(0L)
        val ecu = SyntheticSsmEcu(clock, timing, advance = { clock.now += it }, dropEvery = dropEvery)
        val reader = SsmReader(ecu, clock)
        val init = assertIs<SsmOutcome.Ok<io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse>>(reader.init()).value
        val std = order.take(minOf(n, 12))
        val b = catalog.bind(std, init)
        assertEquals(std.toSet(), b.addresses.keys)
        val fillers = SsmDefinitionBinder.bind(def, SyntheticProductDefinition.FILLER_IDS.take(maxOf(0, n - 12)), init).addresses.values
        val params: List<SsmParameterAddress> = std.map { b.addresses.getValue(it) } + fillers
        assertEquals(n, params.size)
        val plan = reader.plan(params)
        val est = KLineCapacity.estimate(params, timing)
        val t0 = clock.now
        val b0 = ecu.bytesOnWire
        var missing = 0
        var timeouts = 0
        var values = 0
        repeat(cycles) {
            val r = reader.poll(plan)
            missing += r.missing.size
            timeouts += r.errors.size
            values += r.values.size
            // Synthetic data stays synthetic.
            assertEquals(Provenance.SYNTHETIC, r.toRawObservation(Provenance.SYNTHETIC).provenance)
        }
        assertEquals(n * cycles, values + missing, "every item is either a value or missing (never zero-filled)")
        val cycleMs = (clock.now - t0).toDouble() / cycles
        return Row(n, params.sumOf { it.byteLength }, plan.requestCount, (ecu.bytesOnWire - b0) / cycles, cycleMs,
            1000.0 / cycleMs, est.cycleMs, missing, timeouts, cycles, dropEvery)
    }

    @Test fun measuresFourEightTwelveTwentyItems() {
        val rows = listOf(4, 8, 12, 20).map { run(it) }
        for (r in rows) {
            assertEquals(0, r.missing)
            assertEquals(1, r.requests)
            // Measured virtual time agrees with the estimate (whole-ms rounding only).
            assertTrue(kotlin.math.abs(r.cycleMs - r.estMs) <= 1.0, "$r")
        }
        assertTrue(rows.zipWithNext().all { (a, b) -> b.cycleMs > a.cycleMs })
        val faulty = run(12, cycles = 50, dropEvery = 10)
        assertEquals(5 * 12, faulty.missing)
        assertEquals(5, faulty.timeouts)
        assertTrue(faulty.cycleMs > rows[2].cycleMs)
        write(rows + faulty)
    }

    private fun f(v: Double) = String.format(java.util.Locale.ROOT, "%.1f", v)

    private fun write(rows: List<Row>) {
        val sb = StringBuilder()
        sb.append("| 項目数 | アドレス数 | 要求/周期 | バイト/周期 | 実測周期 ms（仮想） | 実効 Hz | 推定周期 ms | 推奨上限 Hz (×0.9) | 欠測 | タイムアウト | 周期数 | 備考 |\n")
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|---|\n")
        for (r in rows) {
            sb.append("| ${r.items} | ${r.addresses} | ${r.requests} | ${r.bytes} | ${f(r.cycleMs)} | ${f(r.hz)} | ${f(r.estMs)} | ${f(1000.0 / r.estMs * KLineCapacity.MARGIN)} | ${r.missing} | ${r.timeouts} | ${r.cycles} | ")
            sb.append(if (r.drop > 0) "${r.drop} 要求ごとに 1 回無応答" else "正常").append(" |\n")
        }
        val out = File("build/reports/s6b/throughput.md")
        out.parentFile.mkdirs()
        out.writeText(sb.toString())
        println(sb)
    }
}
