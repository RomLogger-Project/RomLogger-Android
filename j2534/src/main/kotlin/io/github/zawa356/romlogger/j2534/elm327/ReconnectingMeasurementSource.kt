package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.stream.BleUartNotFoundException
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A started session and the source reading through it. Both live exactly as long as one link. */
class Elm327Connection(val session: Elm327Session, val source: MeasurementSource)

/** Limits of [ReconnectingMeasurementSource]. */
class ReconnectConfig @JvmOverloads constructor(
    /** Pause after the first failure; doubled with each further one up to [maxDelayMs]. A poll with a value resets it. */
    val firstDelayMs: Long = 1_000,
    val maxDelayMs: Long = 30_000,
    /** [ReconnectingMeasurementSource.poll] returns after this time at the latest; a session still busy then is given up. */
    val maxPollMs: Long = 10_000,
    /** An attempt (after the link is open) that takes longer is broken off by the next poll. */
    val maxConnectMs: Long = 60_000,
    /** Failures that look like a wrong setup but can also be a disturbance stop everything after this many in a row. */
    val suspectLimit: Int = 3,
) {
    init {
        require(firstDelayMs > 0 && maxDelayMs >= firstDelayMs && maxPollMs > 0 && maxConnectMs > 0 && suspectLimit > 0) { "invalid reconnect limits" }
    }
}

/**
 * A [MeasurementSource] that survives the end of its ELM327 session (adapter restart while
 * cranking, lost link, adapter out of reach) by opening a new link and session.
 *
 * - While there is no session every key is missing with [MissingReason.LINK_DOWN]; the detail
 *   names the cause. No earlier value is repeated and a value arriving after its poll has
 *   returned is dropped.
 * - Nothing runs by itself: a poll after the pause starts an attempt in the background and
 *   returns at once. Who stops polling causes no traffic.
 * - Everything known about the ECU belongs to the connection. [connect] must build a new
 *   session and a new source each time; [catalog] falls back to
 *   [SupportEvidence.NO_EVIDENCE] in between.
 * - One worker thread does all the I/O, so there is never a second session, not even while a
 *   given-up one is still ending. It ends by itself when idle.
 * - [Phase.STOPPED] is final: [close], a refusal for safety ([Elm327Error.REFUSED]), an
 *   exception that is no [IOException] (missing permission, programming error), or
 *   [ReconnectConfig.suspectLimit] failures in a row of the kind an unsuitable adapter causes.
 *
 * [openLink] should bound its own waiting; [close] interrupts it but cannot end every blocking
 * call. A link it returns after [close] is closed at once. [poll] and [catalog] are for one
 * caller at a time, [close] for any thread.
 */
class ReconnectingMeasurementSource @JvmOverloads constructor(
    /** Fixed, because parameter keys carry it; a connection with another protocol is a failed attempt. */
    override val protocol: VehicleProtocol,
    private val synthetic: Boolean,
    private val config: ReconnectConfig = ReconnectConfig(),
    private val openLink: () -> ByteStreamLink,
    private val connect: (ByteStreamLink) -> Elm327Connection,
) : MeasurementSource, AutoCloseable {

    enum class Phase { WAITING, CONNECTING, CONNECTED, STOPPED }

    private val lock = Any()
    private val worker = ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, LinkedBlockingQueue()) { r -> Thread(r, "elm327-reconnect").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }

    // All guarded by lock.
    private var link: ByteStreamLink? = null
    private var connection: Elm327Connection? = null
    private var busy = false
    private var connecting = false
    private var linkOpenedAt = 0L
    private var nextAttemptAt = System.nanoTime()
    private var failures = 0
    private var suspects = 0
    private var stopped: Reading.Missing? = null
    private var down = Reading.Missing(MissingReason.LINK_DOWN, "adapter: not connected yet")
    private var known: Map<ParameterKey, SupportEvidence> = emptyMap()

    val phase: Phase
        get() = synchronized(lock) {
            when {
                stopped != null -> Phase.STOPPED
                connection != null -> Phase.CONNECTED
                connecting -> Phase.CONNECTING
                else -> Phase.WAITING
            }
        }

    /** Successful connections so far, for diagnostics. */
    var connections = 0
        get() = synchronized(lock) { field }
        private set

    /** The parameters of the current or last connection; empty before the first one. */
    override fun catalog(): Map<ParameterKey, SupportEvidence> = synchronized(lock) { known }

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        fun missing(r: Reading.Missing) = keys.map { MeasurementSample(it, r, nowMs, synthetic) }
        val c: Elm327Connection
        val work: Future<List<MeasurementSample>>
        synchronized(lock) {
            stopped?.let { return missing(it) }
            val current = connection
            val now = System.nanoTime()
            if (current == null || busy) {
                if (!busy && now - nextAttemptAt >= 0) {
                    busy = true
                    connecting = true
                    worker.execute(::attempt)
                } else if (connecting && link != null && now - linkOpenedAt > config.maxConnectMs * NS) {
                    link?.close()
                }
                return missing(down)
            }
            c = current
            busy = true
            work = worker.submit<List<MeasurementSample>> { read(c, keys, nowMs) }
        }
        return try {
            work.get(config.maxPollMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            missing(end(c, "no result within ${config.maxPollMs} ms"))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            missing(end(c, "interrupted"))
        } catch (_: CancellationException) {
            missing(end(c, "closed"))
        } catch (e: ExecutionException) {
            missing(end(c, e.cause?.javaClass?.simpleName ?: "error"))
        }
    }

    /** Ends everything for good; returns at once. The worker thread follows as soon as its blocking call ends. */
    override fun close() {
        val open: ByteStreamLink?
        val current: Elm327Connection?
        synchronized(lock) {
            if (stopped == null) stopped = Reading.Missing(MissingReason.LINK_DOWN, "adapter: closed")
            open = link
            current = connection
            connection = null
            forget()
            // A poll that has not begun must not keep its caller waiting.
            worker.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }
        }
        current?.session?.close()
        open?.close()
    }

    // ---- worker thread -------------------------------------------------------------------------

    private fun read(c: Elm327Connection, keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        try {
            val samples = c.source.poll(keys, nowMs)
            val catalog = c.source.catalog()
            synchronized(lock) {
                if (connection === c && c.session.ready) {
                    known = catalog
                    if (samples.any { it.valueOrNull != null }) failures = 0
                }
            }
            if (!c.session.ready) end(c, (c.session.endError ?: Elm327Error.SESSION_DOWN).name)
            return samples
        } finally {
            synchronized(lock) { busy = false }
        }
    }

    private fun attempt() {
        var opened: ByteStreamLink? = null
        var made: Elm327Connection? = null
        try {
            opened = openLink()
            synchronized(lock) {
                if (stopped != null) return
                link = opened
                linkOpenedAt = System.nanoTime()
            }
            val c = connect(opened).also { made = it }
            if (c.source.protocol != protocol) {
                failed("the vehicle uses ${c.source.protocol}, not $protocol", MissingReason.NOT_ATTEMPTED, suspect = true)
                return
            }
            val catalog = c.source.catalog()
            synchronized(lock) {
                if (stopped != null) return
                if (!c.session.ready) {
                    failed((c.session.endError ?: Elm327Error.SESSION_DOWN).name)
                    return
                }
                known = catalog
                connection = c
                connections++
                suspects = 0
                down = Reading.Missing(MissingReason.LINK_DOWN, "adapter: busy")
            }
        } catch (e: Elm327Exception) {
            when (e.error) {
                Elm327Error.REFUSED -> failed(e.error.name, MissingReason.REFUSED_BY_POLICY, final = true)
                // A missing ability of the adapter, or a character lost once.
                Elm327Error.NOT_UNDERSTOOD, Elm327Error.ECHO_MISMATCH -> failed(e.error.name, MissingReason.NOT_ATTEMPTED, suspect = true)
                else -> failed(e.error.name)
            }
        } catch (_: BleUartNotFoundException) {
            failed("no serial service", MissingReason.NOT_ATTEMPTED, suspect = true)
        } catch (_: IOException) {
            failed("link could not be opened")
        } catch (e: Exception) {
            // Includes the interruption by close(), which has set its own reason by then.
            failed(e.javaClass.simpleName, MissingReason.NOT_ATTEMPTED, final = true)
        } finally {
            val keep = synchronized(lock) {
                (connection != null && connection === made).also { if (!it) link = null }
            }
            if (!keep) {
                made?.session?.close()
                opened?.close()
            }
            // Last: from here on the next attempt may start.
            synchronized(lock) {
                connecting = false
                busy = false
            }
        }
    }

    // ---- both ------------------------------------------------------------------------------------

    /** Gives [c] up unless that has happened already; returns the reason in effect. */
    private fun end(c: Elm327Connection, cause: String): Reading.Missing {
        val open = synchronized(lock) {
            if (connection !== c) return stopped ?: down
            connection = null
            failed(cause)
            link.also { link = null }
        }
        c.session.close()
        open?.close()
        return synchronized(lock) { stopped ?: down }
    }

    /** A detail is a fixed text or a class name, never a message that could hold an address. */
    private fun failed(cause: String, reason: MissingReason = MissingReason.LINK_DOWN, suspect: Boolean = false, final: Boolean = false) = synchronized(lock) {
        forget()
        suspects = if (suspect) suspects + 1 else 0
        down = Reading.Missing(MissingReason.LINK_DOWN, "adapter: $cause")
        val delayMs = minOf(config.maxDelayMs, config.firstDelayMs shl minOf(failures, 20))
        failures++
        nextAttemptAt = System.nanoTime() + delayMs * NS
        if (stopped == null && (final || suspects >= config.suspectLimit)) stopped = Reading.Missing(reason, "adapter: $cause; not tried again")
    }

    private fun forget() {
        known = known.mapValues { SupportEvidence.NO_EVIDENCE }
    }

    companion object {
        private const val NS = 1_000_000L

        /** For [connect]: standard OBD-II, with the ECU's own statement of what it supports read first. */
        @JvmStatic
        @JvmOverloads
        fun obd(synthetic: Boolean, config: Elm327Config = Elm327Config(), multiPid: Boolean = false): (ByteStreamLink) -> Elm327Connection = { link ->
            val session = Elm327Session(link, config)
            val info = session.start()
            Elm327Connection(session, Elm327MeasurementSource(Elm327Obd2Transport(session), info.protocol, synthetic, multiPid).also { it.refreshSupport() })
        }
    }
}
