package io.github.zawa356.romlogger.j2534lab.bt

import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Error
import io.github.zawa356.romlogger.j2534.elm327.Elm327Exception
import io.github.zawa356.romlogger.j2534.elm327.Elm327MeasurementSource
import io.github.zawa356.romlogger.j2534.elm327.Elm327Obd2Transport
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.Deadline
import io.github.zawa356.romlogger.j2534lab.Json
import java.io.IOException
import java.util.EnumMap

/**
 * `elm-read`: the first look at a vehicle through an ELM327-class adapter, for the owner.
 * No Android type, so the same code runs in JVM tests.
 *
 * Sends the session's adapter settings and generic OBD-II service 01 only: the supported-PID
 * bitmaps and the fixed [PIDS]. No VIN, no fault memory, no manufacturer request; the session's
 * default policy would refuse the latter two. Everything is bounded: [cycles], [maxReadMs] for
 * the reading and [HARD_LIMIT_MS] for the whole run, after which the link is closed from outside.
 * The link is closed in every case.
 *
 * The report holds counts, reasons, times and the last value per PID, but no address, name,
 * ECU id or identification of the vehicle.
 */
class ElmRead(
    cycles: Int = DEFAULT_CYCLES,
    private val config: Elm327Config = Elm327Config(),
    private val maxReadMs: Long = 60_000,
    private val hardLimitMs: Long = HARD_LIMIT_MS,
    private val synthetic: Boolean = false,
) {
    val cycles: Int = cycles.coerceIn(1, MAX_CYCLES)

    private class PidLog(val name: String, val unit: String) {
        var values = 0
        var last: Double? = null
        val missing = EnumMap<MissingReason, Int>(MissingReason::class.java)
    }

    /** Runs on an open [link] and emits one line per PID and a summary with [common] added. */
    fun run(link: ByteStreamLink, common: List<Pair<String, Any?>> = emptyList(), emit: (String) -> Unit) {
        val facts = linkedMapOf<String, Any?>("end_error" to null)
        val pids = LinkedHashMap<Int, PidLog>()
        val cycleMs = ArrayList<Double>()
        val started = System.nanoTime()
        var result = try {
            link.use { Deadline.run(hardLimitMs, MODE, { it.close() }) { read(it, facts, pids, cycleMs) } }
        } catch (e: IOException) {
            // The session turns link failures into results; only the hard limit ends up here.
            "STOPPED_TIME_LIMIT"
        }
        val samples = pids.values.sumOf { it.values }
        if (result == READ_DONE) result = if (samples > 0) "READ_OK" else "NO_VALUES"
        for ((pid, p) in pids) {
            emit(Json.obj("type" to "pid", "mode" to MODE, "pid" to "%02X".format(pid), "name" to p.name, "values" to p.values,
                "last" to p.last?.let { Math.round(it * 100) / 100.0 }, "unit" to p.unit, "missing" to p.missing.map { (r, n) -> r.name to n }.toMap()))
        }
        val total = cycleMs.sum()
        val sorted = cycleMs.sorted()
        emit(Json.obj(
            "type" to "summary", "mode" to MODE, "result" to result, *common.toTypedArray(), *facts.map { it.key to it.value }.toTypedArray(),
            "cycles" to cycleMs.size, "cycles_wanted" to cycles, "pids" to pids.size,
            "values" to samples, "missing" to pids.values.sumOf { it.missing.values.sum() },
            "cycle_ms_min" to round(sorted.firstOrNull()), "cycle_ms_median" to round(sorted.getOrNull(sorted.size / 2)), "cycle_ms_max" to round(sorted.lastOrNull()),
            "samples_per_s" to if (total > 0) round(samples * 1_000 / total) else null,
            "total_ms" to round(ms(started)), "services" to "01", "synthetic" to synthetic, "closed" to true,
        ))
    }

    private fun read(link: ByteStreamLink, facts: MutableMap<String, Any?>, pids: MutableMap<Int, PidLog>, cycleMs: MutableList<Double>): String =
        Elm327Session(link, config).use { read(it, facts, pids, cycleMs) }

    private fun read(session: Elm327Session, facts: MutableMap<String, Any?>, pids: MutableMap<Int, PidLog>, cycleMs: MutableList<Double>): String {
        val t0 = System.nanoTime()
        val info = try {
            session.start()
        } catch (e: Elm327Exception) {
            facts["init"] = "FAILED"
            facts["init_error"] = e.error.name
            facts["init_detail"] = e.message
            facts["init_ms"] = round(ms(t0))
            return "INIT_FAILED"
        }
        facts["init"] = "OK"
        facts["init_ms"] = round(ms(t0))
        facts["elm_version_claimed"] = AdapterIdentify.clean(info.identity, "ATI")
        facts["protocol"] = info.protocol.name
        facts["ecus_answering"] = info.responders
        facts["headers"] = info.headersShown
        facts["echo_check"] = info.echoInterlock
        facts["restart_proof"] = info.restartProof
        facts["refused_settings"] = info.refusedCommands.toList()

        val source = Elm327MeasurementSource(Elm327Obd2Transport(session), info.protocol, synthetic)
        val bitmap = source.refreshSupport()
        facts["bitmap"] = when (bitmap) {
            is Obd2Result.Ok -> "OK"
            else -> bitmap.javaClass.simpleName
        }
        (bitmap as? Obd2Result.Ok)?.let { b ->
            facts["supported_pids"] = b.value.size
            facts["fixed_pids_supported"] = PIDS.filter { it in b.value }.map { "%02X".format(it) }
        }

        val keys = PIDS.associateWith { source.keyOf(it) }
        for ((pid, key) in keys) pids[pid] = PidLog(key.name, key.unit)
        val readUntil = System.nanoTime() + maxReadMs * NS
        while (cycleMs.size < cycles && session.ready) {
            val c0 = System.nanoTime()
            for ((pid, key) in keys) {
                if (System.nanoTime() - readUntil >= 0) {
                    facts["resyncs"] = session.resyncs
                    return "STOPPED_TIME_LIMIT"
                }
                val s = source.poll(listOf(key), 0).single()
                val log = pids.getValue(pid)
                s.valueOrNull?.let { log.values++; log.last = it }
                s.missingReasonOrNull?.let { log.missing.merge(it, 1, Int::plus) }
            }
            cycleMs += ms(c0)
        }
        facts["resyncs"] = session.resyncs
        if (session.ready) return READ_DONE
        facts["end_error"] = session.endError?.name
        return if (session.endError == Elm327Error.LINK_LOST) "LINK_LOST" else "SESSION_ENDED"
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1e6
    private fun round(v: Double?): Double? = v?.let { Math.round(it * 10) / 10.0 }

    companion object {
        const val MODE = "elm-read"
        const val DEFAULT_CYCLES = 10
        const val MAX_CYCLES = 100

        /** Start (reset, protocol search) plus reading; below the 180 s after which run-modes.sh gives up. */
        const val HARD_LIMIT_MS = 120_000L
        private const val READ_DONE = "READ_DONE"
        private const val NS = 1_000_000L

        /** Speed, engine speed, coolant, intake air, load, throttle, voltage, air flow. Not configurable. */
        val PIDS: List<Int> = listOf(0x0C, 0x0D, 0x05, 0x0F, 0x04, 0x11, 0x42, 0x10)

        /** The answer to a call without the owner's `--ez vehicle_ok true`: nothing was opened. */
        fun refusedJson(): String = Json.obj(
            "type" to "summary", "mode" to MODE, "result" to "REFUSED_NEEDS_VEHICLE_OK",
            "detail" to "sends OBD-II requests to a vehicle; add --ez vehicle_ok true only with the owner's approval", "opened" to false,
        )
    }
}
