package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.SyncState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Rebuilds the summary of the last run from the database (S8-B). SELECT only: no schema change, no
 * write, no transaction. It deliberately does not use the SqliteSpool monitor, so a slow summary
 * never delays recording; the driver must therefore allow reads next to the spool (Android's
 * SQLiteDatabase does). Call it off the main thread: it visits every row of ONE run inside SQLite.
 *
 * What is missing is derived from the run-wide sequence, which starts at 0 without gaps:
 * - a normal stop ends with `logging_stop`, a write failure with `write_failure` (which names how many
 *   records were lost); either one as the last record tells how many records the run had;
 * - appends are transactional, so any other hole was made by purgeAcked, which deletes ACKED rows only.
 *
 * Known limit: an INTERRUPTED run has no closing record. If only its newest records were purged, the rest
 * still looks contiguous, so its counts mean "what is stored here"; its "no" answers are always UNKNOWN.
 */
class RunSummaryReader(private val driver: SqlDriver) {

    /**
     * The latest run by insertion order (the clock may move backwards), except [activeRunId].
     * Pass the ID of the run being recorded, null when nothing is recorded.
     */
    fun lastFinished(activeRunId: String?): LastRun =
        try {
            latestRun(activeRunId)?.let { LastRun.Found(summarize(it)) } ?: LastRun.None
        } catch (_: Exception) {
            LastRun.Unavailable
        }

    /** True when at least one observation of [runId] is stored; false also when reading fails. */
    fun hasObservation(runId: String): Boolean =
        try {
            driver.query(
                "SELECT EXISTS(SELECT 1 FROM records WHERE run_id = ? AND kind = 'OBSERVATION') AS x", listOf(runId),
            ) { it.long("x") }.firstOrNull() == 1L
        } catch (_: Exception) {
            false
        }

    /**
     * Records of the whole device waiting for the Server; null when reading fails. Answered from the state
     * index and without the spool monitor, so polling it does not hold up recording.
     */
    fun devicePending(): Long? =
        try {
            driver.query("SELECT COUNT(*) AS n FROM records WHERE state = 'PENDING'") { it.long("n") }.firstOrNull()
        } catch (_: Exception) {
            null
        }

    // ---------------------------------------------------------------- rows

    private class RunRow(val runId: String, val startedAtMs: Long, val endedAtMs: Long?)
    private class EventRow(val sequence: Long, val capturedAtMs: Long, val type: String?, val segmentId: String?, val data: JsonObject?)
    private class Group(
        val kind: String, val channel: ChannelKind?, val provenance: Provenance?, val state: String,
        val eventType: String?, val count: Long, val maxSequence: Long,
    )

    private fun latestRun(activeRunId: String?): RunRow? =
        driver.query(
            "SELECT run_id, started_at_ms, ended_at_ms FROM runs WHERE run_id <> ? ORDER BY rowid DESC LIMIT 1",
            listOf(activeRunId ?: ""),
        ) { RunRow(it.string("run_id"), it.long("started_at_ms"), it.longOrNull("ended_at_ms")) }.firstOrNull()

    private fun events(where: String, args: List<Any?>, order: String, limit: Int): List<EventRow> =
        driver.query(
            "SELECT sequence, captured_at_ms, event_type, segment_id, data_json FROM records WHERE run_id = ? AND $where " +
                "ORDER BY sequence $order LIMIT $limit",
            args,
        ) { r ->
            EventRow(r.long("sequence"), r.long("captured_at_ms"), r.stringOrNull("event_type"), r.stringOrNull("segment_id"),
                r.stringOrNull("data_json")?.let(::parseObject))
        }

    /** The only source of counts: one statement = one database state, so an ACK in between cannot count a record twice. */
    private fun groups(runId: String): List<Group> =
        driver.query(
            "SELECT kind, channel, provenance, state, event_type, COUNT(*) AS n, MAX(sequence) AS hi FROM records " +
                "WHERE run_id = ? GROUP BY kind, channel, provenance, state, event_type",
            listOf(runId),
        ) { r ->
            Group(r.string("kind"), enumOrNull<ChannelKind>(r.string("channel")), enumOrNull<Provenance>(r.string("provenance")),
                r.string("state"), r.stringOrNull("event_type"), r.long("n"), r.long("hi"))
        }

    /** Channels of every profile revision the run used. Segments and revisions are never purged. */
    private fun revisionChannels(runId: String): Set<ChannelKind> =
        driver.query(
            "SELECT DISTINCT p.profile_revision_id, p.parameters_json AS params FROM segments s JOIN profile_revisions p " +
                "ON p.profile_revision_id = s.profile_revision_id WHERE s.run_id = ? LIMIT $MAX_EVENTS",
            listOf(runId),
        ) { it.string("params") }.flatMapTo(HashSet()) { json ->
            (parse(json) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.channel() }
        }

    // ---------------------------------------------------------------- summary

    private fun summarize(run: RunRow): RunSummary {
        // Events first, counts last: a purge in between then shows up as missing rows (UNKNOWN), never as "no".
        val head = events("sequence = 0", listOf(run.runId), "ASC", 1).firstOrNull()
        val tail = events("sequence >= 0", listOf(run.runId), "DESC", 2)
        val stateEvents = events("event_type = ?", listOf(run.runId, EventTypes.SOURCE_STATE), "ASC", MAX_EVENTS + 1)
        val groups = groups(run.runId)

        val last = tail.firstOrNull()
        val stop = tail.firstOrNull { it.type == EventTypes.LOGGING_STOP }
        val failure = tail.firstOrNull { it.type == EventTypes.WRITE_FAILURE }
        val closing = last?.takeIf { it === stop || it === failure }
        /** Records that were never stored; null = unknown. */
        val lost: Long? = if (failure == null) 0L else failure.data?.long("lost_records")?.takeIf { it >= 0 }

        val rows = groups.sumOf { it.count }
        val expected = closing?.let { it.sequence + 1 } ?: ((groups.maxOfOrNull { it.maxSequence } ?: -1L) + 1)
        val holes = expected - rows - (lost ?: 0L)
        val tailGone = closing == null && run.endedAtMs != null
        val purged = rows == 0L || holes > 0 || tailGone
        val countsKnown = !purged && lost != null && holes == 0L
        // Only a complete run can answer "no".
        val complete = countsKnown && closing != null && lost == 0L

        val pending = groups.count(SyncState.PENDING)
        val quarantined = groups.count(SyncState.QUARANTINED)
        val localOnly = groups.count(SyncState.LOCAL_ONLY)
        val acked = when {
            countsKnown -> groups.count(SyncState.ACKED)
            // Purged rows were ACKED: everything the run stored minus what is not acknowledged.
            closing != null && lost != null -> (expected - lost - pending - quarantined - localOnly).takeIf { it >= 0 }
            else -> null
        }

        val end = when {
            failure != null -> RunEnd.WRITE_FAILURE
            run.endedAtMs == null -> RunEnd.INTERRUPTED
            stop == null -> RunEnd.UNKNOWN
            else -> RunEnd.STOPPED
        }
        // Without a stored end the last record counts, unless later ones may have been deleted.
        val endMs = run.endedAtMs ?: last?.capturedAtMs?.takeIf { closing != null || !purged }

        val channels = channels(run.runId, head, groups, stateEvents, countsKnown, complete)
        val ecuHistory = stateEvents.filter { it.data?.channel() == ChannelKind.ECU }
        val (droppedAny, droppedCount) = drops(run.runId, groups, stop, complete)
        return RunSummary(
            runId = run.runId,
            end = end,
            durationMs = endMs?.let { it - run.startedAtMs }?.takeIf { it >= 0 },
            channels = channels,
            // A source that never delivered reports no values_missing events, but its values are missing.
            valuesMissing = yesNo(groups.any { it.eventType == EventTypes.VALUES_MISSING } || channels.any { it.neverRan == Tri.YES }, complete),
            dropped = droppedAny,
            droppedCount = droppedCount,
            sync = RunSyncCounts(pending, acked, quarantined, localOnly),
            partlyPurged = purged,
            ecuReach = if (channels.none { it.channel == ChannelKind.ECU }) null else when {
                groups.any { it.kind == RecordKind.OBSERVATION.name && it.channel == ChannelKind.ECU } -> EcuReach.VALUES_STORED
                !complete -> null
                ecuHistory.any { it.status() == SourceStatus.RUNNING } -> EcuReach.CONNECTED_NO_VALUE
                ecuHistory.any(::refusedAfterInit) -> EcuReach.CONNECTED_NO_VALUE
                // Other plan refusals can happen before the first contact as well.
                ecuHistory.any { ecuFailure(it) == DiagIssue.ECU_PLAN_REFUSED } -> null
                else -> EcuReach.NOT_CONNECTED
            },
            ecuIssues = ecuHistory.take(MAX_EVENTS).mapNotNull(::ecuFailure).distinct(),
        )
    }

    /** SsmEcuSource details that are only possible once the ECU has answered the init. */
    private fun refusedAfterInit(e: EventRow): Boolean = e.status() == SourceStatus.ERROR &&
        e.data?.text("detail").orEmpty().let {
            it.startsWith("ECU plan refused after init") || it.startsWith("none of the requested parameters is readable")
        }

    /** Only the classification leaves this class, never the stored detail text. */
    private fun ecuFailure(e: EventRow): DiagIssue? = when (val s = e.status()) {
        SourceStatus.ERROR -> ecuIssueOf(s, e.data?.text("detail"))
        // SsmEcuSource reports UNAVAILABLE only when the adapter could not be opened.
        SourceStatus.UNAVAILABLE -> DiagIssue.ADAPTER_OPEN_FAILED
        else -> null
    }

    /** `logging_stop` carries the total of the run, so it answers even when the gap records themselves were purged. */
    private fun drops(runId: String, groups: List<Group>, stop: EventRow?, complete: Boolean): Pair<Tri, Long?> {
        val found = groups.any { it.eventType == EventTypes.QUEUE_DROP }
        val total = stop?.data?.long("drop_count")?.takeIf { it >= 0 }
        if (total != null && (total > 0 || !found)) return yesNo(total > 0, true) to total
        if (!found) return yesNo(false, complete) to (if (complete) 0L else null)
        if (!complete) return Tri.YES to null
        val gaps = events("event_type = ?", listOf(runId, EventTypes.QUEUE_DROP), "ASC", MAX_EVENTS + 1)
        val counts = gaps.map { it.data?.long("dropped_observations") }
        return Tri.YES to (if (gaps.size > MAX_EVENTS || counts.any { it == null }) null else counts.sumOf { it ?: 0L })
    }

    private fun channels(
        runId: String, head: EventRow?, groups: List<Group>, stateEvents: List<EventRow>,
        countsKnown: Boolean, complete: Boolean,
    ): List<ChannelSummary> {
        val states = stateEvents.take(MAX_EVENTS)
        val statesComplete = complete && stateEvents.size <= MAX_EVENTS && states.all { it.status() != null && it.data?.channel() != null }
        val sources = (head?.takeIf { it.type == EventTypes.LOGGING_START }?.data?.get("sources") as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
        val observed = groups.filter { it.kind == RecordKind.OBSERVATION.name }
        val present = revisionChannels(runId) + sources.mapNotNull { it.channel() } +
            states.mapNotNull { it.data?.channel() } + observed.mapNotNull { it.channel }

        return SOURCES.filter { it in present }.map { ch ->
            val stored = observed.filter { it.channel == ch }.sumOf { it.count }
            val history = states.filter { it.data?.channel() == ch }
            val provenances = (sources + history.mapNotNull { it.data }).filter { it.channel() == ch }.mapNotNull { it.provenance() } +
                observed.filter { it.channel == ch }.mapNotNull { it.provenance }
            val everRunning = history.any { it.status() == SourceStatus.RUNNING }
            ChannelSummary(
                channel = ch,
                observations = stored.takeIf { countsKnown },
                provenance = provenances.distinct().singleOrNull(),
                disconnected = when {
                    disconnected(history) -> Tri.YES
                    // Values arrived although RUNNING was never recorded (state changes are conflated): a failure is ambiguous.
                    !everRunning && stored > 0 && history.any { it.status() in STOPPED_DELIVERING } -> Tri.UNKNOWN
                    else -> yesNo(false, statesComplete)
                },
                neverRan = when {
                    stored > 0 -> Tri.NO
                    // An interrupted run may have lost its last records before they were written.
                    complete -> Tri.YES
                    everRunning -> Tri.NO
                    else -> Tri.UNKNOWN
                },
            )
        }
    }

    /**
     * RUNNING followed by a failure state. RUNNING followed by CONNECTING counts only inside one segment (the
     * failure in between was conflated); in a new segment it is the restart of a profile switch.
     */
    private fun disconnected(history: List<EventRow>): Boolean {
        var ran = false
        var previous: EventRow? = null
        for (e in history) {
            val status = e.status()
            if (ran && status in STOPPED_DELIVERING) return true
            if (status == SourceStatus.CONNECTING && previous?.status() == SourceStatus.RUNNING &&
                e.segmentId != null && e.segmentId == previous.segmentId
            ) return true
            if (status == SourceStatus.RUNNING) ran = true
            previous = e
        }
        return false
    }

    // ---------------------------------------------------------------- helpers

    private fun yesNo(found: Boolean, complete: Boolean) = if (found) Tri.YES else if (complete) Tri.NO else Tri.UNKNOWN

    private fun List<Group>.count(state: SyncState) = filter { it.state == state.name }.sumOf { it.count }

    private fun parse(json: String): JsonElement? = try { Json.parseToJsonElement(json) } catch (_: Exception) { null }
    private fun parseObject(json: String): JsonObject? = parse(json) as? JsonObject

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.channel() = enumOrNull<ChannelKind>(text("channel"))
    private fun JsonObject.provenance() = enumOrNull<Provenance>(text("provenance"))
    private fun EventRow.status() = enumOrNull<SourceStatus>(data?.text("status"))

    private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? = enumValues<T>().firstOrNull { it.name == name }

    private companion object {
        /** Upper bound of event rows read per type; beyond it the answer is UNKNOWN unless already YES. */
        const val MAX_EVENTS = 2_000
        val SOURCES = listOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU)
        val STOPPED_DELIVERING = setOf(SourceStatus.UNAVAILABLE, SourceStatus.ERROR, SourceStatus.PERMISSION_DENIED)
    }
}
