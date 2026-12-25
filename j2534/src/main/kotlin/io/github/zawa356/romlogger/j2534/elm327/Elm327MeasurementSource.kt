package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2MeasurementSource
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException

/**
 * [Obd2MeasurementSource] over an ELM327 with two additions. The plain source works on
 * [Elm327Obd2Transport] unchanged; this one
 * - names the missing reason the adapter gave: the plain source calls every transport failure
 *   [MissingReason.LINK_DOWN], although a corrupted reply or a line the adapter did not
 *   understand says nothing about the link;
 * - optionally asks for up to six PIDs in one CAN request ([multiPid]). Only PIDs the ECU
 *   declared are batched. A batch that does not come back whole and exact is thrown away and
 *   its PIDs are read singly; after two such batches in a row batching stays off.
 */
class Elm327MeasurementSource @JvmOverloads constructor(
    private val transport: Elm327Obd2Transport,
    protocol: Elm327Protocol,
    private val synthetic: Boolean,
    private val multiPid: Boolean = false,
) : MeasurementSource {
    private val client = Obd2Client(transport)
    private val single = Obd2MeasurementSource(client, synthetic, when {
        protocol.isCan -> VehicleProtocol.OBD2_ISO15765
        protocol.isKLine -> VehicleProtocol.OBD2_KLINE
        else -> VehicleProtocol.OBD2_J1850
    })
    private val batchPossible = multiPid && protocol.isCan
    private var failedBatches = 0

    override val protocol: VehicleProtocol get() = single.protocol

    /** True while several PIDs per request are in use. */
    val batching: Boolean get() = batchPossible && failedBatches < 2

    fun keyOf(pid: Int): ParameterKey = single.keyOf(pid)
    fun refreshSupport() = single.refreshSupport()
    override fun catalog(): Map<ParameterKey, SupportEvidence> = single.catalog()

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        val batched = if (batching) readBatches(keys) else emptyMap()
        return keys.map { key -> batched[key]?.let { MeasurementSample(key, it, nowMs, synthetic) } ?: readSingle(key, nowMs) }
    }

    private fun readSingle(key: ParameterKey, nowMs: Long): MeasurementSample {
        val s = single.poll(listOf(key), nowMs).single()
        val r = s.reading as? Reading.Missing ?: return s
        if (r.reason != MissingReason.LINK_DOWN) return s
        val f = transport.lastFailure ?: return s
        return s.copy(reading = Reading.Missing(f.error.missing, "adapter: ${f.detail}", r.evidence))
    }

    private fun readBatches(keys: List<ParameterKey>): Map<ParameterKey, Reading> {
        val out = HashMap<ParameterKey, Reading>()
        val wanted = keys.distinct().mapNotNull { k ->
            Obd2Pids.pidOfParameterId(k.id)?.takeIf { k == single.keyOf(it) && it in Obd2Pids.ALL && client.supportEvidence(it) == SupportEvidence.ECU_DECLARED_SUPPORTED }
        }
        for (group in wanted.chunked(MAX_PIDS)) {
            if (!batching || group.size < 2) break
            val values = readBatch(group)
            failedBatches = if (values == null) failedBatches + 1 else 0
            values?.forEach { (pid, raw) ->
                val v = Obd2Pids.ALL.getValue(pid).decode(raw)
                out[single.keyOf(pid)] = Reading.Value(v, raw.toList(), SupportEvidence.OBSERVED_RESPONSE)
            }
        }
        return out
    }

    /** Data bytes per PID, or null unless the answer holds every PID of [pids] once and nothing else. */
    private fun readBatch(pids: List<Int>): Map<Int, ByteArray>? {
        val p = try {
            transport.send(byteArrayOf(0x01) + pids.map { it.toByte() }.toByteArray(), functional = false)
            transport.receive(0) ?: return null
        } catch (_: Obd2TransportException) {
            return null
        }
        if (p[0] != 0x41.toByte()) return null
        val out = LinkedHashMap<Int, ByteArray>()
        var i = 1
        while (i < p.size) {
            val pid = p[i].toInt() and 0xFF
            val len = Obd2Pids.ALL[pid]?.length ?: return null
            if (pid !in pids || pid in out || i + 1 + len > p.size) return null
            out[pid] = p.copyOfRange(i + 1, i + 1 + len)
            i += 1 + len
        }
        return out.takeIf { it.keys == pids.toSet() }
    }

    private companion object {
        /** SAE J1979 on CAN: at most six PIDs per request. */
        const val MAX_PIDS = 6
    }
}
