package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Tuning knobs for [SessionManager]. */
data class SessionConfig(
    /** Max observations waiting for the writer; beyond this they are dropped and reported as a `queue_drop` gap. */
    val queueCapacity: Int = 4096,
    val batchMaxRecords: Int = 64,
    val batchMaxDelayMs: Long = 100,
    /** At most one `values_missing` event per channel per interval (suppressed count is reported). */
    val missingEventIntervalMs: Long = 1_000,
    val hzWindowMs: Long = 10_000,
    /** How long start/switch/stop wait for the writer. */
    val controlTimeoutMs: Long = 10_000,
)

/**
 * Single-writer measurement session.
 *
 * Sources push [RawObservation]s through a non-blocking bounded queue. One writer thread
 * drains it, assigns record ID, the run-wide sequence (shared by all channels and record
 * kinds), segment and profile revision, decides [SyncEligibility] and appends small
 * batches to the [Spool]. Control operations (start/switch/stop) are executed on the same
 * writer thread, in order with the data, so no record is attributed to the wrong segment.
 *
 * Segments per sensor (Server wire v1 §4.5, S2-B): the revision passed to start/switch is
 * the *primary* revision. It keeps its own segment, which carries ECU observations and all
 * events/gaps exactly as in Sprint 1 (only its ECU parameters are ever registered). For each
 * of GNSS and IMU that the revision contains, a derived single-sensor revision (new ID, same
 * profile ID/version/fingerprint, only that channel's parameters) and its own segment are
 * created in the same run; those observations are SENDABLE as `sensor_kind` gnss/imu. A
 * GNSS/IMU observation without such a segment stays LOCAL_ONLY on the primary segment.
 * The run-wide sequence stays shared by every channel and record kind.
 *
 * Event/gap provenance: SYNTHETIC when every bound source is SYNTHETIC, otherwise MEASURED
 * (source_state events use the provenance of the source they describe).
 *
 * Failures are never silent: a spool write failure sets `writeFailure`, moves the logger to
 * ERROR, stops the sources and tries to persist a `write_failure` event with the lost range.
 */
class SessionManager(
    private val spool: Spool,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val settingsProvider: () -> AppSettings,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val config: SessionConfig = SessionConfig(),
) : MeasurementSession, AutoCloseable {

    private val _snapshot = MutableStateFlow(
        SessionSnapshot(
            loggerState = LoggerState.NOT_STARTED, runId = null, segmentId = null, profileRevisionId = null,
            latest = emptyMap(), sources = emptyMap(), lastObservedAtMs = null, recentHz = null,
            dropCount = 0, writeFailure = null,
        ),
    )
    override val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    // ------------------------------------------------------------------ queue items

    private sealed class Item {
        class Obs(val o: RawObservation) : Item()
        class Ev(val type: String, val provenance: Provenance, val atMs: Long, val data: JsonObject,
            val kind: RecordKind = RecordKind.EVENT) : Item()
        class Ctl(val action: () -> Unit) : Item() { val done = CompletableFuture<Unit>() }
    }

    private val queue = LinkedBlockingQueue<Item>()
    private val queuedObservations = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    private val controlLock = Any()

    // drop accounting (producers)
    private val dropLock = Any()
    private var pendingDrops = 0L
    private var pendingDropFirstMs = 0L
    private var pendingDropLastMs = 0L
    private val pendingDropChannels = HashMap<ChannelKind, Long>()
    private val pendingDropFlag = AtomicLong(0)

    // sources (guarded by sourcesLock; never held while waiting on the writer)
    private val sourcesLock = Any()
    private var bindings: List<SourceBinding> = emptyList()
    private var collectors: List<Job> = emptyList()
    private var activeGate: AtomicBoolean = AtomicBoolean(false)
    @Volatile private var sessionProvenance: Provenance = Provenance.SYNTHETIC

    // rate (any thread)
    private val hzLock = Any()
    private val ecuArrivals = ArrayDeque<Long>()
    @Volatile private var loggingStartedAtMs: Long = 0

    // writer-thread state
    private var runId: String? = null
    private var segmentId: String? = null
    private var revisionId: String? = null
    /** GNSS/IMU -> (segment ID, derived single-sensor revision ID) of the current segment set. */
    private val sensorSegments = HashMap<ChannelKind, Pair<String, String>>()
    private var nextSeq = 0L
    private var segmentStartedAtMs: Long? = null
    private var failed = false
    private val buffer = ArrayList<StoredRecord>()
    private var bufferSinceNanos = 0L
    private val lastMissingEventMs = HashMap<ChannelKind, Long>()
    private val suppressedMissing = HashMap<ChannelKind, Long>()
    private var lastHzRefreshNanos = 0L

    /** "run|revision" keys with at least one ECU value persisted in the current segment (written by the writer thread after append). */
    private val persistedEcu = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val writer = Thread({ writerLoop() }, "romlogger-session-writer").apply { isDaemon = true; start() }

    // ------------------------------------------------------------------ public API

    override fun start(revision: ProfileRevision, sources: List<SourceBinding>) = synchronized(controlLock) {
        val st = _snapshot.value.loggerState
        if (st == LoggerState.LOGGING || st == LoggerState.STARTING) return@synchronized
        val prov = if (sources.all { it.source.provenance == Provenance.SYNTHETIC }) Provenance.SYNTHETIC else Provenance.MEASURED
        sessionProvenance = prov
        _snapshot.update {
            it.copy(loggerState = LoggerState.STARTING, latest = emptyMap(), sources = emptyMap(), lastObservedAtMs = null,
                recentHz = null, dropCount = 0, writeFailure = null, peaks = emptyMap())
        }
        synchronized(hzLock) { ecuArrivals.clear() }
        loggingStartedAtMs = clock.nowMs()
        val ok = submit {
            failed = false
            val now = clock.nowMs()
            val settings = settingsProvider()
            val newRun = ids.newId()
            persistedEcu.clear()
            spool.saveRun(RunInfo(newRun, now, null, settings.deviceId, settings.vehicleId))
            runId = newRun
            segmentId = null
            revisionId = null
            sensorSegments.clear()
            // A new run never reuses an old sequence space; maxSequence is -1 for a fresh run.
            nextSeq = spool.maxSequence(newRun) + 1
            lastMissingEventMs.clear(); suppressedMissing.clear()
            bufferEvent(EventTypes.LOGGING_START, prov, now) {
                put("run_id", newRun)
                put("provenance", prov.name)
                putJsonArray("sources") { sources.forEach { b -> add(sourceJson(b)) } }
            }
            beginSegment(revision, now)
            flushBuffer()
        }
        if (ok && !failed) {
            _snapshot.update {
                it.copy(loggerState = LoggerState.LOGGING, runId = runId, segmentId = segmentId, profileRevisionId = revisionId,
                    sensorProfileRevisionIds = sensorRevisionIds(), segmentStartedAtMs = segmentStartedAtMs)
            }
            startSources(sources)
        }
    }

    override fun switchProfile(revision: ProfileRevision, sources: List<SourceBinding>) = synchronized(controlLock) {
        if (_snapshot.value.loggerState != LoggerState.LOGGING) return@synchronized
        require(revision.profileRevisionId != _snapshot.value.profileRevisionId) {
            "switchProfile needs a new immutable revision"
        }
        stopSources()
        sessionProvenance =
            if (sources.all { it.source.provenance == Provenance.SYNTHETIC }) Provenance.SYNTHETIC else Provenance.MEASURED
        val ok = submit {
            if (failed) return@submit
            beginSegment(revision, clock.nowMs())
            flushBuffer()
        }
        if (ok && !failed) {
            _snapshot.update {
                it.copy(segmentId = segmentId, profileRevisionId = revisionId,
                    sensorProfileRevisionIds = sensorRevisionIds(), segmentStartedAtMs = segmentStartedAtMs)
            }
            startSources(sources)
        }
    }

    override fun switchProfile(revision: ProfileRevision, sources: List<SourceBinding>, expectedRunId: String?) =
        synchronized(controlLock) {
            // Same (reentrant) lock as start/stop: the run cannot change between check and switch.
            if (expectedRunId != null && _snapshot.value.runId != expectedRunId) return@synchronized
            switchProfile(revision, sources)
        }

    override fun stop() = synchronized(controlLock) {
        val st = _snapshot.value.loggerState
        if (st == LoggerState.NOT_STARTED || st == LoggerState.STOPPED) return@synchronized
        stopSources()
        submit {
            val run = runId ?: return@submit
            val now = clock.nowMs()
            emitPendingDrops()
            if (!failed) {
                bufferEvent(EventTypes.LOGGING_STOP, sessionProvenance, now) {
                    put("run_id", run)
                    put("drop_count", _snapshot.value.dropCount)
                }
                flushBuffer()
            }
            try { spool.endRun(run, now) } catch (e: Exception) { if (!failed) onWriteFailure(e, emptyList()) }
            runId = null; segmentId = null; revisionId = null; sensorSegments.clear()
        }
        // After a write failure the ERROR state (and writeFailure) stays visible until the next start().
        _snapshot.update {
            it.copy(loggerState = if (failed) LoggerState.ERROR else LoggerState.STOPPED, recentHz = null,
                sensorProfileRevisionIds = emptyMap(), segmentStartedAtMs = null)
        }
    }

    /** Blocks until everything queued so far is persisted (diagnostics/tests). */
    fun flush() {
        submit { emitPendingDrops(); flushBuffer() }
    }

    override fun ecuValuePersisted(runId: String, profileRevisionId: String): Boolean =
        "$runId|$profileRevisionId" in persistedEcu

    override fun activeRequests(): Map<ChannelKind, AcquisitionRequest> =
        synchronized(sourcesLock) { bindings.associate { it.source.channel to it.request } }

    override fun recordEvent(expectedRunId: String, kind: RecordKind, type: String, data: JsonObject): Unit =
        synchronized(controlLock) {
            // Same lock as start/stop: the event cannot land in another run.
            val s = _snapshot.value
            if (s.loggerState == LoggerState.LOGGING && s.runId == expectedRunId) {
                queue.offer(Item.Ev(type, sessionProvenance, clock.nowMs(), data, kind))
            }
        }

    /** Stops logging and the writer thread. */
    override fun close() {
        stop()
        if (closed.compareAndSet(false, true)) {
            queue.put(Item.Ctl {})
            writer.join(config.controlTimeoutMs)
        }
    }

    /** Forgets the smallest and largest values shown on the meter; what is recorded does not change. */
    override fun clearPeaks() = _snapshot.update { it.copy(peaks = emptyMap()) }

    // ------------------------------------------------------------------ producers

    /** The same map when no peak moved, which is nearly always the case. */
    private fun peaksWith(old: Map<String, ValuePeak>, o: RawObservation): Map<String, ValuePeak> {
        var out: HashMap<String, ValuePeak>? = null
        for (v in o.values) {
            val before = old[v.parameterId]
            val after = before?.with(v.value) ?: ValuePeak(v.value, v.value)
            if (after != before) (out ?: HashMap(old).also { out = it })[v.parameterId] = after
        }
        return out ?: old
    }

    private fun onObservation(o: RawObservation, gate: AtomicBoolean) {
        if (!gate.get()) return // late emission from a stopped/switched source
        val now = clock.nowMs()
        _snapshot.update { s ->
            val latest = HashMap(s.latest)
            for (v in o.values) latest[v.parameterId] = LatestValue(v, o.channel, o.provenance, o.capturedAtMs)
            s.copy(latest = latest, peaks = peaksWith(s.peaks, o), lastObservedAtMs = maxOf(s.lastObservedAtMs ?: o.capturedAtMs, o.capturedAtMs))
        }
        if (o.channel == ChannelKind.ECU && !o.continuesCycle) {
            synchronized(hzLock) { ecuArrivals.addLast(now) }
            refreshHz(now)
        }
        if (queuedObservations.incrementAndGet() > config.queueCapacity) {
            queuedObservations.decrementAndGet()
            synchronized(dropLock) {
                if (pendingDrops == 0L) pendingDropFirstMs = o.capturedAtMs
                pendingDrops++
                pendingDropLastMs = o.capturedAtMs
                pendingDropChannels[o.channel] = (pendingDropChannels[o.channel] ?: 0L) + 1
                pendingDropFlag.set(pendingDrops)
            }
            _snapshot.update { it.copy(dropCount = it.dropCount + 1) }
            return
        }
        queue.offer(Item.Obs(o))
    }

    private fun refreshHz(now: Long) {
        val hz = synchronized(hzLock) {
            while (ecuArrivals.isNotEmpty() && ecuArrivals.peekFirst() <= now - config.hzWindowMs) ecuArrivals.pollFirst()
            if (ecuArrivals.isEmpty()) null else {
                val windowMs = (now - loggingStartedAtMs).coerceIn(1_000L, config.hzWindowMs)
                ecuArrivals.size * 1000.0 / windowMs
            }
        }
        _snapshot.update { if (it.loggerState == LoggerState.LOGGING) it.copy(recentHz = hz) else it }
    }

    private fun startSources(list: List<SourceBinding>) = synchronized(sourcesLock) {
        val gate = AtomicBoolean(true)
        activeGate = gate
        bindings = list
        val sink = ObservationSink { onObservation(it, gate) }
        list.forEach { b -> b.source.start(b.request, sink) }
        // Reflect the post-start state synchronously; the collectors below only track later changes.
        list.forEach { b -> _snapshot.update { s -> s.copy(sources = s.sources + (b.source.channel to b.source.state.value)) } }
        collectors = list.map { b ->
            scope.launch {
                var last: SourceState? = null
                b.source.state.collect { st ->
                    _snapshot.update { s -> s.copy(sources = s.sources + (b.source.channel to st)) }
                    if (st != last && gate.get()) {
                        last = st
                        queue.offer(Item.Ev(EventTypes.SOURCE_STATE, b.source.provenance, clock.nowMs(), buildJsonObject {
                            put("channel", b.source.channel.name)
                            put("provenance", b.source.provenance.name)
                            put("status", st.status.name)
                            st.detail?.let { put("detail", it) }
                        }))
                    }
                }
            }
        }
    }

    private fun stopSources() = synchronized(sourcesLock) {
        activeGate.set(false)
        collectors.forEach { it.cancel() }
        collectors = emptyList()
        bindings.forEach { b ->
            try { b.source.stop() } catch (_: Exception) { /* a failing stop must not block shutdown */ }
            _snapshot.update { s -> s.copy(sources = s.sources + (b.source.channel to b.source.state.value)) }
        }
        bindings = emptyList()
    }

    /** Runs [action] on the writer thread after everything queued before it. Returns false on failure. */
    private fun submit(action: () -> Unit): Boolean {
        check(Thread.currentThread() !== writer) { "control call from the writer thread" }
        if (closed.get()) return false
        val ctl = Item.Ctl(action)
        queue.put(ctl)
        return try {
            ctl.done.get(config.controlTimeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            if (cause is IllegalArgumentException) throw cause
            markError("control failed: ${cause.message}")
            false
        } catch (e: java.util.concurrent.TimeoutException) {
            markError("writer did not respond within ${config.controlTimeoutMs} ms")
            false
        }
    }

    private fun markError(msg: String) {
        _snapshot.update { it.copy(loggerState = LoggerState.ERROR, writeFailure = it.writeFailure ?: msg) }
    }

    // ------------------------------------------------------------------ writer thread

    private fun writerLoop() {
        while (!closed.get() || queue.isNotEmpty()) {
            val timeoutMs = if (buffer.isEmpty()) config.batchMaxDelayMs
            else (config.batchMaxDelayMs - (System.nanoTime() - bufferSinceNanos) / 1_000_000).coerceAtLeast(0)
            val item = try { queue.poll(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
            try {
                if (pendingDropFlag.get() > 0) emitPendingDrops()
                if (item != null) handle(item)
                if (buffer.size >= config.batchMaxRecords ||
                    (buffer.isNotEmpty() && System.nanoTime() - bufferSinceNanos >= config.batchMaxDelayMs * 1_000_000)
                ) flushBuffer()
                val n = System.nanoTime()
                if (n - lastHzRefreshNanos > 1_000_000_000L) { lastHzRefreshNanos = n; refreshHz(clock.nowMs()) }
            } catch (t: Throwable) {
                // Defensive: the writer must survive unexpected errors and make them visible.
                markError("writer error: ${t.message}")
            }
        }
        flushBuffer()
    }

    private fun handle(item: Item) {
        when (item) {
            is Item.Obs -> {
                queuedObservations.decrementAndGet()
                if (runId == null || failed) return
                val o = item.o
                if (o.missing.isNotEmpty()) missingEvent(o.channel, o.provenance, o.capturedAtMs, o.missing)
                // An observation with no value at all is not stored (wire v1: empty values -> 422).
                if (o.values.isEmpty()) return
                val sensor = sensorSegments[o.channel]
                val eligibility = when {
                    o.channel == ChannelKind.ECU -> SyncEligibility.SENDABLE
                    sensor != null -> SyncEligibility.SENDABLE
                    else -> SyncEligibility.LOCAL_ONLY
                }
                addRecord(
                    StoredRecord(
                        recordId = ids.newRecordId(o.capturedAtMs), runId = runId!!, segmentId = sensor?.first ?: segmentId, sequence = nextSeq++,
                        kind = RecordKind.OBSERVATION, channel = o.channel, provenance = o.provenance,
                        capturedAtMs = o.capturedAtMs, profileRevisionId = sensor?.second ?: revisionId, values = o.values,
                        eligibility = eligibility,
                    ),
                )
            }
            is Item.Ev -> {
                if (runId == null || failed) return
                addRecord(eventRecord(item.kind, item.type, item.provenance, item.atMs, item.data))
            }
            is Item.Ctl -> {
                try {
                    flushBuffer()
                    item.action()
                    item.done.complete(Unit)
                } catch (t: Throwable) {
                    item.done.completeExceptionally(t)
                }
            }
        }
    }

    private fun beginSegment(revision: ProfileRevision, now: Long) {
        val run = runId ?: return
        require(revision.profileRevisionId != revisionId) { "switchProfile needs a new immutable revision" }
        // Profile revision is persisted before the segment that references it.
        spool.saveProfileRevision(revision)
        val seg = ids.newId()
        spool.saveSegment(SegmentInfo(seg, run, revision.profileRevisionId, now))
        segmentId = seg
        revisionId = revision.profileRevisionId
        segmentStartedAtMs = now
        // S13: a revision may come back (fallback); only values of its new segment count from here.
        persistedEcu -= "$run|${revision.profileRevisionId}"
        bufferEvent(EventTypes.SEGMENT_START, sessionProvenance, now) {
            put("segment_id", seg)
            put("profile_revision_id", revision.profileRevisionId)
            put("profile_id", revision.profileId)
            put("profile_version", revision.profileVersion)
        }
        sensorSegments.clear()
        for (channel in SENSOR_CHANNELS) {
            val params = revision.parameters.filter { it.channel == channel }
            if (params.isEmpty()) continue
            val child = ProfileRevision(
                profileRevisionId = ids.newId(),
                profileId = revision.profileId,
                profileVersion = revision.profileVersion,
                fingerprint = revision.fingerprint,
                parameters = params,
                createdAtMs = now,
            )
            spool.saveProfileRevision(child)
            val childSeg = ids.newId()
            spool.saveSegment(SegmentInfo(childSeg, run, child.profileRevisionId, now))
            sensorSegments[channel] = childSeg to child.profileRevisionId
            bufferEvent(EventTypes.SEGMENT_START, sessionProvenance, now) {
                put("segment_id", childSeg)
                put("profile_revision_id", child.profileRevisionId)
                put("profile_id", revision.profileId)
                put("profile_version", revision.profileVersion)
                put("channel", channel.name)
                put("parent_profile_revision_id", revision.profileRevisionId)
            }
        }
    }

    /** Writer-thread state copied into the snapshot after start/switch (read after submit returns). */
    private fun sensorRevisionIds(): Map<ChannelKind, String> = sensorSegments.mapValues { it.value.second }

    private fun missingEvent(channel: ChannelKind, prov: Provenance, atMs: Long, missing: List<MissingValue>) {
        val last = lastMissingEventMs[channel]
        if (last != null && atMs - last < config.missingEventIntervalMs) {
            suppressedMissing[channel] = (suppressedMissing[channel] ?: 0L) + 1
            return
        }
        lastMissingEventMs[channel] = atMs
        val suppressed = suppressedMissing.remove(channel) ?: 0L
        bufferEvent(EventTypes.VALUES_MISSING, prov, atMs) {
            put("channel", channel.name)
            put("provenance", prov.name)
            putJsonObject("missing") { missing.forEach { put(it.parameterId, it.reason) } }
            put("suppressed_since_last", suppressed)
        }
    }

    private fun emitPendingDrops() {
        val (count, first, last, channels) = synchronized(dropLock) {
            if (pendingDrops == 0L) return
            val r = DropInfo(pendingDrops, pendingDropFirstMs, pendingDropLastMs, HashMap(pendingDropChannels))
            pendingDrops = 0; pendingDropChannels.clear(); pendingDropFlag.set(0)
            r
        }
        if (runId == null || failed) return
        addRecord(eventRecord(RecordKind.GAP, EventTypes.QUEUE_DROP, sessionProvenance, clock.nowMs(), buildJsonObject {
            put("dropped_observations", count)
            put("first_captured_at_ms", first)
            put("last_captured_at_ms", last)
            putJsonObject("channels") { channels.forEach { (k, v) -> put(k.name, v) } }
        }))
    }

    private data class DropInfo(val count: Long, val first: Long, val last: Long, val channels: Map<ChannelKind, Long>)

    private fun bufferEvent(type: String, prov: Provenance, atMs: Long, data: JsonObjectBuilder.() -> Unit) {
        addRecord(eventRecord(RecordKind.EVENT, type, prov, atMs, buildJsonObject(data)))
    }

    private fun eventRecord(kind: RecordKind, type: String, prov: Provenance, atMs: Long, data: JsonObject) = StoredRecord(
        recordId = ids.newRecordId(atMs), runId = runId!!, segmentId = segmentId, sequence = nextSeq++, kind = kind,
        channel = ChannelKind.AGENT, provenance = prov, capturedAtMs = atMs, profileRevisionId = null,
        eventType = type, dataJson = data.toString(), eligibility = SyncEligibility.SENDABLE,
    )

    private fun addRecord(r: StoredRecord) {
        if (buffer.isEmpty()) bufferSinceNanos = System.nanoTime()
        buffer += r
    }

    private fun flushBuffer() {
        if (buffer.isEmpty()) return
        val batch = ArrayList(buffer)
        buffer.clear()
        try {
            spool.append(batch)
        } catch (e: Exception) {
            onWriteFailure(e, batch)
            return
        }
        for (r in batch) {
            if (r.kind == RecordKind.OBSERVATION && r.channel == ChannelKind.ECU && r.profileRevisionId != null &&
                r.values.any { it.value != null }
            ) persistedEcu += r.runId + "|" + r.profileRevisionId
        }
    }

    private fun onWriteFailure(e: Exception, lost: List<StoredRecord>) {
        failed = true
        val msg = "spool write failed: ${e.message ?: e.javaClass.simpleName}"
        try {
            recordWriteFailure(e, lost)
        } finally {
            // Publish ERROR last: whoever observes it can rely on the sources being stopped and
            // the write_failure event / run end having been attempted already.
            _snapshot.update { it.copy(loggerState = LoggerState.ERROR, writeFailure = msg) }
        }
    }

    private fun recordWriteFailure(e: Exception, lost: List<StoredRecord>) {
        stopSources()
        val run = runId ?: return
        try {
            spool.append(listOf(eventRecord(RecordKind.EVENT, EventTypes.WRITE_FAILURE, sessionProvenance, clock.nowMs(),
                buildJsonObject {
                    put("lost_records", lost.size)
                    lost.minOfOrNull { it.sequence }?.let { put("first_sequence", it) }
                    lost.maxOfOrNull { it.sequence }?.let { put("last_sequence", it) }
                    put("error", e.javaClass.simpleName)
                })))
        } catch (_: Exception) {
            // The spool itself is unusable; the ERROR state and writeFailure remain visible.
        }
        try { spool.endRun(run, clock.nowMs()) } catch (_: Exception) { }
    }

    private companion object {
        val SENSOR_CHANNELS = listOf(ChannelKind.GNSS, ChannelKind.IMU)
    }

    private fun sourceJson(b: SourceBinding): JsonObject = buildJsonObject {
        put("channel", b.source.channel.name)
        put("provenance", b.source.provenance.name)
        put("target_hz", b.request.targetHz)
        put("parameter_count", b.request.parameterIds.size)
    }
}
