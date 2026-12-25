package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.elm327.ReconnectingMeasurementSource.Phase
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2MeasurementSource
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sessions ending and coming back, over the virtual ELM327. All synthetic. */
class ReconnectingMeasurementSourceTest {
    private val elmConfig = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 400, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15)
    private val fast = ReconnectConfig(firstDelayMs = 20, maxDelayMs = 80, maxPollMs = 3_000)

    private val keySource = Obd2MeasurementSource(Obd2Client(object : Obd2Transport {
        override fun send(request: ByteArray, functional: Boolean) = error("keys only")
        override fun receive(timeoutMs: Int): ByteArray? = error("keys only")
    }), synthetic = true)
    private val rpm = keySource.keyOf(0x0C)
    private val speed = keySource.keyOf(0x0D)

    private val open = AtomicInteger()
    private val mostOpen = AtomicInteger()
    private val attempts = AtomicInteger()
    private val sources = ArrayList<ReconnectingMeasurementSource>()

    private inner class Counted(private val elm: ByteStreamLink) : ByteStreamLink by elm {
        private var closed = false
        init { mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf) }
        override fun close() {
            synchronized(this) { if (!closed) { closed = true; open.decrementAndGet() } }
            elm.close()
        }
    }

    private fun source(config: ReconnectConfig = fast, elm: Elm327Config = elmConfig, link: (Int) -> ByteStreamLink) =
        ReconnectingMeasurementSource(VehicleProtocol.OBD2_ISO15765, true, config, { Counted(link(attempts.getAndIncrement())) }, ReconnectingMeasurementSource.obd(true, elm)).also { sources += it }

    private fun vehicle(rpmBytes: Int) = VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, Obd2VehicleProfile(mapOf(0x0C to byteArrayOf((rpmBytes shr 8).toByte(), rpmBytes.toByte()), 0x0D to byteArrayOf(60)), Obd2VehicleProfile.SYNTHETIC_VIN))))

    /** Polls until [done]; every sample of the meantime must be missing or one of [allowed]. */
    private fun pollUntil(s: ReconnectingMeasurementSource, vararg allowed: Double, done: (MeasurementSample) -> Boolean): List<MeasurementSample> {
        val seen = ArrayList<MeasurementSample>()
        val until = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < until) {
            val r = s.poll(listOf(rpm, speed), seen.size.toLong())
            assertEquals(listOf(rpm, speed), r.map { it.key })
            assertTrue(r.all { it.synthetic && it.capturedAtMs == seen.size.toLong() })
            r[0].valueOrNull?.let { assertTrue(it in allowed.toList(), "$it") }
            seen += r[0]
            if (done(r[0])) return seen
            Thread.sleep(5)
        }
        error("not reached; last: ${seen.last()}, phase ${s.phase}")
    }

    private fun threads() = Thread.getAllStackTraces().keys.filter { it.isAlive && (it.name == "elm327-reconnect" || it.name == "elm327-write-limit") }

    @AfterTest
    fun nothingIsLeftOpen() {
        sources.forEach { it.close() }
        val until = System.nanoTime() + 8_000_000_000L
        while ((open.get() > 0 || threads().isNotEmpty()) && System.nanoTime() < until) Thread.sleep(20)
        assertEquals(0, open.get(), "links")
        assertEquals(emptyList(), threads(), "threads")
        assertTrue(mostOpen.get() <= 1, "parallel links")
    }

    @Test
    fun restartWhileCrankingEndsInANewSessionWithNewKnowledge() {
        // The second attempt meets an ECU that does not answer yet.
        val adapters = listOf(vehicle(0x0C80), VirtualElm327(ecus = emptyList()), vehicle(0x1AF8))
        val s = source { adapters[it] }
        assertEquals(emptyMap(), s.catalog())
        pollUntil(s, 800.0) { it.valueOrNull == 800.0 }
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, s.catalog()[rpm])
        assertEquals(Phase.CONNECTED, s.phase)

        adapters[0].restart()
        val ended = s.poll(listOf(rpm), 1).single()
        assertEquals(MissingReason.LINK_DOWN, ended.missingReasonOrNull)
        assertTrue(s.catalog().isNotEmpty() && s.catalog().values.all { it == SupportEvidence.NO_EVIDENCE })
        assertTrue("ADAPTER_RESET" in (s.poll(listOf(rpm), 2).single().reading as Reading.Missing).detail)

        val seen = pollUntil(s, 1726.0) { it.valueOrNull != null }
        assertTrue(seen.dropLast(1).all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
        assertTrue(seen.any { "UNABLE_TO_CONNECT" in ((it.reading as? Reading.Missing)?.detail ?: "") })
        assertEquals(2, s.connections)
        assertTrue(adapters.all { e -> e.busRequests.all { it[0].toInt() == 1 } })
    }

    @Test
    fun lostLinkAndAbsentAdapterAreRetriedWithGrowingPauses() {
        val first = vehicle(0x0C80)
        val times = ArrayList<Long>()
        val s = source(ReconnectConfig(firstDelayMs = 40, maxDelayMs = 160)) { n ->
            times += System.nanoTime()
            when (n) { 0 -> first; in 1..5 -> throw IOException("out of reach"); else -> vehicle(0x1AF8) }
        }
        pollUntil(s, 800.0) { it.valueOrNull != null }
        first.loseLink()
        val seen = pollUntil(s, 1726.0) { it.valueOrNull != null }
        assertTrue(seen.dropLast(1).all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
        assertTrue(seen.any { "LINK_LOST" in ((it.reading as? Reading.Missing)?.detail ?: "") })
        val pauses = times.zipWithNext { a, b -> (b - a) / 1_000_000 }.drop(1)
        for ((pause, least) in pauses.zip(listOf(80L, 160L, 160L, 160L))) assertTrue(pause in least..least + 2_000, "$pauses")
    }

    @Test
    fun withoutPollsNothingHappens() {
        val s = source { throw IOException("absent") }
        Thread.sleep(100)
        assertEquals(0, attempts.get())
        pollUntil(s) { attempts.get() == 1 && s.phase == Phase.WAITING }
        Thread.sleep(200)
        assertEquals(1, attempts.get())
    }

    @Test
    fun closeDuringReconnectIsFinalAndClosesALinkThatComesLate() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val s = source {
            entered.countDown()
            // A connect call that cannot be interrupted.
            while (true) try { release.await(); break } catch (_: InterruptedException) {}
            vehicle(0x1AF8)
        }
        s.poll(listOf(rpm), 0)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals(Phase.CONNECTING, s.phase)
        s.close()
        assertEquals(Phase.STOPPED, s.phase)
        release.countDown()
        val until = System.nanoTime() + 3_000_000_000L
        while ((mostOpen.get() == 0 || open.get() > 0) && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(1, mostOpen.get())
        assertEquals(0, open.get())
        repeat(3) { assertTrue("closed" in (s.poll(listOf(rpm), 0).single().reading as Reading.Missing).detail) }
        assertEquals(1, attempts.get())
        assertEquals(0, s.connections)
    }

    @Test
    fun closeWhileTheSessionStartsOrAPollRunsReturnsAtOnce() {
        val starting = vehicle(0x1AF8).also { e -> e.extraDelayMs = { if (it == "0100") 60_000 else 0 } }
        val a = source { starting }
        a.poll(listOf(rpm), 0)
        while ("0100" !in starting.executedLines) Thread.sleep(5)
        a.close()

        attempts.set(0)
        while (open.get() > 0) Thread.sleep(5)
        val slow = vehicle(0x1AF8)
        val b = source(ReconnectConfig(firstDelayMs = 20, maxPollMs = 60_000), Elm327Config(requestTimeoutMs = 30_000, maxRequestTimeoutMs = 30_000, quietMs = 15)) { slow }
        pollUntil(b, 1726.0) { it.valueOrNull != null }
        slow.extraDelayMs = { if (it == "010C") 60_000 else 0 }
        val t0 = System.nanoTime()
        Thread { Thread.sleep(100); b.close() }.start()
        assertNull(b.poll(listOf(rpm), 0).single().valueOrNull)
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L)
    }

    /** The answer arrives after the poll has given up: never delivered, and no second session meanwhile. */
    @Test
    fun pollIsBounded() {
        val slow = vehicle(0x0C80)
        val s = source(ReconnectConfig(firstDelayMs = 20, maxPollMs = 300), Elm327Config(requestTimeoutMs = 5_000, maxRequestTimeoutMs = 5_000, quietMs = 15)) { if (it == 0) slow else vehicle(0x1AF8) }
        pollUntil(s, 800.0) { it.valueOrNull != null }
        slow.extraDelayMs = { if (it == "010C") 1_000 else 0 }
        val t0 = System.nanoTime()
        val r = s.poll(listOf(rpm, speed), 0)
        assertTrue(System.nanoTime() - t0 < 900_000_000L)
        assertTrue(r.all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
        val seen = pollUntil(s, 1726.0) { it.valueOrNull != null }
        assertFalse(seen.any { it.valueOrNull == 800.0 })
    }

    @Test
    fun whatRetryingCannotFixStopsForGood() {
        fun stop(name: String, wantedAttempts: Int, reason: MissingReason, link: () -> ByteStreamLink) {
            attempts.set(0)
            val s = source { link() }
            pollUntil(s) { s.phase == Phase.STOPPED }
            Thread.sleep(150)
            assertEquals(reason, s.poll(listOf(rpm), 0).single().missingReasonOrNull, name)
            assertEquals(wantedAttempts, attempts.get(), name)
            assertEquals(0, s.connections, name)
        }
        stop("permission", 1, MissingReason.NOT_ATTEMPTED) { throw SecurityException("AA:BB") }
        stop("keep-alive", 1, MissingReason.REFUSED_BY_POLICY) { VirtualElm327(Elm327Protocol.ISO14230_FAST, Elm327Quirks(unknownCommands = listOf("ATSW"))) }
        stop("no echo", 3, MissingReason.NOT_ATTEMPTED) { VirtualElm327(quirks = Elm327Quirks(noEcho = true)) }
        stop("other protocol", 3, MissingReason.NOT_ATTEMPTED) { VirtualElm327(Elm327Protocol.ISO14230_FAST) }
    }
}
