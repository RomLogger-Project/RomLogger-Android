package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence

/** Link health of one polling cycle, as far as the samples (and an optional hint) show it. */
enum class LinkState {
    /** At least one request was answered and no unusable frame was seen. */
    UP,

    /** Answers arrive, but unusable/unattributable frames were seen too (noise, congestion, desync). */
    DEGRADED,

    /** The transport reported the link gone, or nothing has answered for several cycles. */
    DOWN,
    ADAPTER_ABSENT,

    /** Not enough information (nothing attempted, or a single fully silent cycle). */
    UNKNOWN,
}

/**
 * Compact, safe summary of one cycle for a future UI/API (design proposal). Contains counts
 * and fixed explanation texts only: no payload bytes, no parameter or vehicle identifiers.
 */
data class CycleDiagnostics(
    val capturedAtMs: Long,
    /** True when any sample of the cycle came from a fixture. */
    val synthetic: Boolean,
    val linkState: LinkState,
    val requested: Int,
    val values: Int,
    val missingByReason: Map<MissingReason, Int>,
    val evidence: Map<SupportEvidence, Int>,
    val explanations: List<String>,
) {
    val missing: Int get() = requested - values
}

class CycleReport(val samples: List<MeasurementSample>, val diagnostics: CycleDiagnostics)

/**
 * Turns the per-cycle readings of [OutcomeClassifier] plus link health into support
 * evidence per parameter. Deterministic: no clock of its own (time is the `nowMs`
 * argument), no I/O, and it stores no values, so it cannot hand out an earlier one.
 *
 * Rules (one [observe] call = one polling cycle of one ECU link):
 * 1. Link first. Adapter absent / link down (reported by a sample or the hint) turns the
 *    cycle's silent readings into that reason. A cycle in which every attempted request
 *    was silent says nothing about single parameters: readings stay TIMEOUT, and after
 *    [Config.allSilentCyclesForLinkDown] such cycles in a row they become LINK_DOWN.
 * 2. Isolated silence: a parameter is silent while at least [Config.minAnsweringPeers]
 *    other requests of the same cycle were answered and no unusable frame was seen. After
 *    [Config.isolatedSilenceCycles] such cycles in a row, spanning at least
 *    [Config.isolatedSilenceMinSpanMs], the reading becomes POSSIBLY_UNSUPPORTED. It never
 *    becomes NOT_SUPPORTED_BY_ECU, and a parameter that answered before in this session or
 *    that the ECU declared supported stays TIMEOUT (it exists; something else is wrong).
 * 3. A degraded cycle (malformed/unexpected/ambiguous frames) does not count for rule 2:
 *    silence next to noise is as likely congestion or signal trouble.
 * 4. ECU statements are definitive: [declare] (bitmap) or a reading with
 *    ECU_DECLARED_UNSUPPORTED (negative response). A later positive response replaces any
 *    earlier evidence with OBSERVED_RESPONSE.
 *
 * Call [reset] when the session/ECU changes. Single-threaded.
 */
class SupportTracker @JvmOverloads constructor(private val config: Config = Config()) {

    data class Config(
        /** Isolated-silence cycles in a row before POSSIBLY_UNSUPPORTED (default 3). */
        val isolatedSilenceCycles: Int = 3,
        /** Minimum time those cycles must span, so one short disturbance cannot qualify (default 2 s). */
        val isolatedSilenceMinSpanMs: Long = 2_000,
        /** Other answered requests needed in the cycle to call the link healthy (default 1). */
        val minAnsweringPeers: Int = 1,
        /** Fully silent cycles in a row before the link is called down (default 2). */
        val allSilentCyclesForLinkDown: Int = 2,
    ) {
        init {
            require(isolatedSilenceCycles >= 1 && isolatedSilenceMinSpanMs >= 0 && minAnsweringPeers >= 1 && allSilentCyclesForLinkDown >= 1) { "invalid SupportTracker.Config" }
        }
    }

    private class State {
        var evidence = SupportEvidence.NO_EVIDENCE
        var silentStreak = 0
        var silentSinceMs = 0L
    }

    private val states = HashMap<String, State>()
    private var allSilentStreak = 0

    private fun state(id: String) = states.getOrPut(id) { State() }

    /** Records what the ECU declared (e.g. the OBD supported-PID bitmap). Does not downgrade an observed response. */
    fun declare(parameterId: String, supported: Boolean) {
        val s = state(parameterId)
        if (supported) {
            if (s.evidence != SupportEvidence.OBSERVED_RESPONSE) s.evidence = SupportEvidence.ECU_DECLARED_SUPPORTED
        } else {
            s.evidence = SupportEvidence.ECU_DECLARED_UNSUPPORTED
        }
        s.silentStreak = 0
    }

    fun evidenceOf(parameterId: String): SupportEvidence = states[parameterId]?.evidence ?: SupportEvidence.NO_EVIDENCE

    fun reset() {
        states.clear()
        allSilentStreak = 0
    }

    @JvmOverloads
    fun observe(samples: List<MeasurementSample>, nowMs: Long, hint: LinkState = LinkState.UNKNOWN): CycleReport {
        fun reasonOf(s: MeasurementSample) = (s.reading as? Reading.Missing)?.reason
        val answered = samples.count { it.reading is Reading.Value || reasonOf(it) in ANSWERED }
        val noisy = samples.any { reasonOf(it) in NOISE }
        val silent = samples.count { reasonOf(it) == MissingReason.TIMEOUT }
        val allSilent = silent > 0 && answered == 0 && !noisy
        if (allSilent) allSilentStreak++ else if (answered > 0 || noisy) allSilentStreak = 0

        val link = when {
            hint == LinkState.ADAPTER_ABSENT || samples.any { reasonOf(it) == MissingReason.ADAPTER_ABSENT } -> LinkState.ADAPTER_ABSENT
            hint == LinkState.DOWN || samples.any { reasonOf(it) == MissingReason.LINK_DOWN } -> LinkState.DOWN
            allSilent -> if (allSilentStreak >= config.allSilentCyclesForLinkDown) LinkState.DOWN else LinkState.UNKNOWN
            noisy || hint == LinkState.DEGRADED -> LinkState.DEGRADED
            answered > 0 -> LinkState.UP
            else -> LinkState.UNKNOWN
        }

        val out = samples.map { sample ->
            val st = state(sample.key.id)
            val reading: Reading = when (val r = sample.reading) {
                is Reading.Value ->
                    if (r.value.isFinite()) {
                        st.evidence = SupportEvidence.OBSERVED_RESPONSE
                        st.silentStreak = 0
                        r.copy(evidence = SupportEvidence.OBSERVED_RESPONSE)
                    } else {
                        Reading.Missing(MissingReason.DECODE_FAILED, "value is not finite", st.evidence)
                    }
                is Reading.Missing -> missing(r, st, link, answered, nowMs)
            }
            sample.copy(reading = reading)
        }
        return CycleReport(out, summarise(out, link, nowMs))
    }

    private fun missing(r: Reading.Missing, st: State, link: LinkState, answered: Int, nowMs: Long): Reading.Missing {
        // What the reading itself proves is merged into the parameter's evidence first.
        when (r.evidence) {
            SupportEvidence.ECU_DECLARED_UNSUPPORTED -> { st.evidence = SupportEvidence.ECU_DECLARED_UNSUPPORTED; st.silentStreak = 0 }
            SupportEvidence.OBSERVED_RESPONSE -> { st.evidence = SupportEvidence.OBSERVED_RESPONSE; st.silentStreak = 0 }
            SupportEvidence.ECU_DECLARED_SUPPORTED, SupportEvidence.DEFINITION_ONLY ->
                if (st.evidence == SupportEvidence.NO_EVIDENCE) st.evidence = r.evidence
            SupportEvidence.NO_EVIDENCE -> Unit
        }
        if (r.reason != MissingReason.TIMEOUT) {
            if (r.reason in ANSWERED) st.silentStreak = 0
            return r.copy(evidence = st.evidence)
        }
        return when (link) {
            LinkState.ADAPTER_ABSENT -> Reading.Missing(MissingReason.ADAPTER_ABSENT, "adapter not available in this cycle", st.evidence)
            LinkState.DOWN -> Reading.Missing(MissingReason.LINK_DOWN, "link down or nothing answering; says nothing about this parameter", st.evidence)
            LinkState.UP -> {
                if (answered < config.minAnsweringPeers) return r.copy(evidence = st.evidence)
                if (st.silentStreak == 0) st.silentSinceMs = nowMs
                st.silentStreak++
                when {
                    st.evidence == SupportEvidence.ECU_DECLARED_UNSUPPORTED ->
                        Reading.Missing(MissingReason.NOT_SUPPORTED_BY_ECU, "declared unsupported by the ECU and silent", st.evidence)
                    st.evidence == SupportEvidence.OBSERVED_RESPONSE || st.evidence == SupportEvidence.ECU_DECLARED_SUPPORTED ->
                        Reading.Missing(MissingReason.TIMEOUT, "silent now, but known to exist in this session; not treated as unsupported", st.evidence)
                    st.silentStreak >= config.isolatedSilenceCycles && nowMs - st.silentSinceMs >= config.isolatedSilenceMinSpanMs ->
                        Reading.Missing(MissingReason.POSSIBLY_UNSUPPORTED, "repeatedly silent while other requests were answered; not proven", st.evidence)
                    else -> Reading.Missing(MissingReason.TIMEOUT, "silent while other requests were answered; too few observations to judge", st.evidence)
                }
            }
            LinkState.DEGRADED, LinkState.UNKNOWN -> r.copy(evidence = st.evidence)
        }
    }

    private fun summarise(samples: List<MeasurementSample>, link: LinkState, nowMs: Long): CycleDiagnostics {
        val byReason = samples.mapNotNull { it.missingReasonOrNull }.groupingBy { it }.eachCount().toSortedMap()
        val text = mutableListOf(LINK_TEXT.getValue(link))
        byReason.forEach { (reason, n) -> text += "$n parameter(s): ${REASON_TEXT.getValue(reason)}" }
        return CycleDiagnostics(
            capturedAtMs = nowMs,
            synthetic = samples.any { it.synthetic },
            linkState = link,
            requested = samples.size,
            values = samples.count { it.reading is Reading.Value },
            missingByReason = byReason,
            evidence = samples.groupingBy { it.reading.evidence }.eachCount().toSortedMap(),
            explanations = text,
        )
    }

    companion object {
        /** Outcomes that show the ECU answered this very request. */
        private val ANSWERED = setOf(MissingReason.DECODE_FAILED, MissingReason.NEGATIVE_RESPONSE)

        /** Outcomes that show bytes arrived but were unusable: the line is alive, but not healthy. */
        private val NOISE = setOf(MissingReason.MALFORMED_FRAME, MissingReason.UNEXPECTED_RESPONSE, MissingReason.AMBIGUOUS_RESPONSE)

        private val LINK_TEXT = mapOf(
            LinkState.UP to "link: answering",
            LinkState.DEGRADED to "link: answering, but unusable frames were seen (noise, congestion or lost synchronisation)",
            LinkState.DOWN to "link: down or nothing answering",
            LinkState.ADAPTER_ABSENT to "link: adapter not available",
            LinkState.UNKNOWN to "link: not enough information in this cycle",
        )

        /** Fixed explanation per reason (English; a UI would localise by reason code). */
        @JvmField
        val REASON_TEXT: Map<MissingReason, String> = mapOf(
            MissingReason.ADAPTER_ABSENT to "adapter not available",
            MissingReason.LINK_DOWN to "link down; says nothing about the parameter",
            MissingReason.TIMEOUT to "no answer in time; cause unknown, not evidence of unsupported",
            MissingReason.MALFORMED_FRAME to "answer damaged (framing/checksum/length)",
            MissingReason.UNEXPECTED_RESPONSE to "an answer arrived that does not belong to the request",
            MissingReason.AMBIGUOUS_RESPONSE to "answer could not be attributed safely; value discarded",
            MissingReason.NEGATIVE_RESPONSE to "ECU answered negatively (not a support statement)",
            MissingReason.NOT_SUPPORTED_BY_ECU to "ECU declared it unsupported",
            MissingReason.POSSIBLY_UNSUPPORTED to "repeatedly silent on a healthy link; possibly unsupported, not proven",
            MissingReason.NOT_DEFINED to "no definition/decoder on the logger side",
            MissingReason.DECODE_FAILED to "answer arrived but could not be converted",
            MissingReason.REFUSED_BY_POLICY to "not sent: refused by the read-only policy",
            MissingReason.NOT_ATTEMPTED to "not requested in this cycle",
        )
    }
}
