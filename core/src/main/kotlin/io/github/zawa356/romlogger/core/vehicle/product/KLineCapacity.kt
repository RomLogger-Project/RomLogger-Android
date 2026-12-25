package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.config.profile.ProfileLimits
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReadSchedule
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol

/**
 * Time model of one SSM2 exchange on K-Line (ISO 9141, 8N1 = [bitsPerByte] bits per byte).
 * [ecuLatencyMs] + [interRequestGapMs] = 8 ms come from RomRaider on the owner's car (2026-12-22, X270,
 * three request lengths): cycle ms = 35.1 + 8.33 x addresses. The split between the two is assumed:
 * - the request is on the wire once; the half-duplex echo is received while it is sent (no extra time);
 * - the ECU starts answering [ecuLatencyMs] after the request's last byte;
 * - the tester needs [interRequestGapMs] between the response and the next request
 *   (USB/adapter turnaround; the app does not sleep between chunks).
 */
data class KLineSetting(
    val baud: Int = 4800,
    val bitsPerByte: Int = 10,
    val ecuLatencyMs: Double = 5.0,
    val interRequestGapMs: Double = 3.0,
) {
    init {
        require(baud > 0 && bitsPerByte > 0 && ecuLatencyMs >= 0 && interRequestGapMs >= 0) { "invalid KLineSetting" }
    }

    fun byteMs(bytes: Int): Double = bytes * bitsPerByte * 1000.0 / baud

    /** Time of one continuous answer (0xA8 mode 0x01) with [addresses] addresses: no request, a short pause. */
    fun continuousMs(addresses: Int): Double = byteMs(readResponseFrameBytes(addresses)) + CONTINUOUS_GAP_MS

    /** Wall time of one exchange with [requestBytes] and [responseBytes] whole frames. */
    fun exchangeMs(requestBytes: Int, responseBytes: Int): Double =
        byteMs(requestBytes) + ecuLatencyMs + byteMs(responseBytes) + interRequestGapMs

    companion object {
        /** Measured on the owner's car (2026-12-23, X270): 3 / 5 / 10 / 17 addresses at 47.6 / 39.9 / 27.8 / 20.0 Hz. */
        private const val CONTINUOUS_GAP_MS = 2.3

        /** 0xA8 request frame for [addresses] addresses: overhead + command + mode + 3 bytes each. */
        fun readRequestFrameBytes(addresses: Int) = SsmProtocol.FRAME_OVERHEAD + 2 + 3 * addresses

        /** 0xE8 response frame: overhead + response code + one byte per address. */
        fun readResponseFrameBytes(addresses: Int) = SsmProtocol.FRAME_OVERHEAD + 1 + addresses
    }
}

/** Estimated cost of one polling cycle (all requests of a plan). */
data class KLineEstimate(
    val parameters: Int,
    val requests: Int,
    val addresses: Int,
    val bytesPerCycle: Int,
    val cycleMs: Double,
    /** 1000 / [cycleMs]. */
    val maxHz: Double,
    /** [maxHz] × [KLineCapacity.MARGIN]: the highest rate the app accepts. */
    val recommendedMaxHz: Double,
)

/**
 * S6-B: K-Line capacity estimate and refusal for the daily logger. S6-C calls [refusal] before
 * starting and before every (remote) profile switch. Never clamps or drops items: an
 * over-capacity plan is refused with a Japanese reason that names a rate that would fit.
 */
object KLineCapacity {
    /** Accepted share of the estimated maximum for a rate that somebody asked for (it must be kept, so a little headroom). */
    const val MARGIN = 0.9

    /** Values that change slowly: read in turns when there is no fixed rate ([SsmReadSchedule]). */
    val SLOW_PARAMETERS: Set<String> = setOf(StandardParameters.COOLANT_TEMP, StandardParameters.INTAKE_AIR_TEMP,
        StandardParameters.BATTERY_VOLTAGE, StandardParameters.IAM).map { it.parameterId }.toSet()

    /** Chunks [parameters] exactly like [SsmReader.plan] (same splitting code) and prices each request. */
    fun estimate(parameters: List<SsmParameterAddress>, timing: KLineSetting = KLineSetting()): KLineEstimate {
        require(parameters.isNotEmpty()) { "no parameters" }
        val reader = SsmReader(NoTransport, Clock { 0L }, maxParameters = SsmReader.MAX_PARAMETERS_HARD_LIMIT)
        val plan = reader.plan(parameters)
        var bytes = 0
        var ms = 0.0
        for (chunk in plan.chunks) {
            val n = chunk.items.sumOf { it.byteLength }
            val req = KLineSetting.readRequestFrameBytes(n)
            val resp = KLineSetting.readResponseFrameBytes(n)
            bytes += req + resp
            ms += timing.exchangeMs(req, resp)
        }
        val maxHz = 1000.0 / ms
        return KLineEstimate(parameters.size, plan.requestCount, parameters.sumOf { it.byteLength }, bytes, ms, maxHz, maxHz * MARGIN)
    }

    /**
     * Expected cycles per second of [ids] when read as fast as possible, from their number of
     * addresses. An item not bound yet (ECU-specific, before the ECU init) counts as four addresses.
     */
    fun fastestHz(binding: SsmDefinitionBinding, ids: List<String>, timing: KLineSetting = KLineSetting()): Double {
        require(ids.isNotEmpty()) { "no items" }
        val all = ids.map { binding.addresses[it] ?: SsmParameterAddress.contiguous(it, 0, 4) { 0.0 } }
        return 1000.0 / SsmReadSchedule(all, SLOW_PARAMETERS).turns.map { estimate(it, timing).cycleMs }.average()
    }

    /** Like [fastestHz] with continuous answers, which always carry every item; there are none with items of the transmission. */
    fun continuousHz(binding: SsmDefinitionBinding, ids: List<String>, timing: KLineSetting = KLineSetting()): Double {
        val addresses = ids.sumOf { binding.addresses[it]?.byteLength ?: 4 }
        return if (addresses > SsmProtocol.ADDRESSES_PER_REQUEST || ids.any { binding.addresses[it]?.module == SsmModule.TRANSMISSION }) fastestHz(binding, ids, timing)
        else 1000.0 / timing.continuousMs(addresses)
    }

    /** What a link is measured against: the rate asked for, or without one what single reads achieve ([fastestHz]). */
    fun expectedHz(binding: SsmDefinitionBinding, ids: List<String>, targetHz: Double): Double =
        if (targetHz == AcquisitionRequest.FASTEST) fastestHz(binding, ids) else targetHz

    /**
     * Refusal reason (Japanese, for the user and the remote-plan failure report) or null when
     * [ids] can be polled at [targetHz]. Rules:
     * - 1..[ProfileLimits.maxEcuParameters] distinct IDs, rate within [ProfileLimits.ecuHz];
     * - at least one ID must be bound in [binding] (unbound IDs are not a refusal: they are
     *   recorded as missing with their reason, never zero-filled);
     * - [targetHz] must not exceed [KLineEstimate.recommendedMaxHz] of the bound items; with
     *   [AcquisitionRequest.FASTEST] there is no rate to miss.
     */
    fun refusal(
        binding: SsmDefinitionBinding,
        ids: List<String>,
        targetHz: Double,
        limits: ProfileLimits = ProfileLimits(),
        timing: KLineSetting = KLineSetting(),
    ): String? {
        if (ids.isEmpty()) return tr("ECU 項目が選択されていません")
        if (ids.distinct().size != ids.size) return tr("ECU 項目が重複しています")
        if (ids.size > limits.maxEcuParameters) {
            return tr("ECU 項目が多すぎます（{0} 件 > 上限 {1} 件）。間引かずに拒否しました", ids.size, limits.maxEcuParameters)
        }
        val fastest = targetHz == AcquisitionRequest.FASTEST
        if (!fastest && (!targetHz.isFinite() || targetHz !in limits.ecuHz)) {
            return tr("ECU 取得周期 {0} Hz は範囲外です（{1}〜{2} Hz）", targetHz, limits.ecuHz.start, limits.ecuHz.endInclusive)
        }
        val bound = ids.mapNotNull { binding.addresses[it] }
        if (bound.isEmpty()) {
            return tr("読み取れる ECU 項目がありません: ") + ids.joinToString { "$it=${binding.statuses[it]?.support?.wire ?: "unknown"}" }
        }
        if (fastest) return null
        val e = estimate(bound, timing)
        if (targetHz > e.recommendedMaxHz) {
            return tr("K-Line 容量超過: {0} 項目（{1} アドレス、{2} 要求）の推定周期 {3} ms、推定上限 {4} Hz（余裕 {5}% で {6} Hz）。要求 {7} Hz は受け付けません。{8} Hz 以下にするか項目を減らしてください", bound.size, e.addresses, e.requests, fmt(e.cycleMs), fmt(e.maxHz), (MARGIN * 100).toInt(), fmt(e.recommendedMaxHz), fmt(targetHz), fmt(floor1(e.recommendedMaxHz)))
        }
        return null
    }

    private fun floor1(v: Double) = kotlin.math.floor(v * 10) / 10
    private fun fmt(v: Double) = String.format(java.util.Locale.ROOT, "%.1f", v)

    private object NoTransport : VehicleTransport {
        override fun write(bytes: ByteArray, timeoutMs: Int): Int = throw UnsupportedOperationException("estimate only")
        override fun read(buffer: ByteArray, timeoutMs: Int): Int = throw UnsupportedOperationException("estimate only")
        override fun close() {}
    }
}
