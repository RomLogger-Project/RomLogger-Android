package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.FastReadHealth
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmCycleReader
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmPollResult
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every USB transfer of the K-line path (bytes written, time limit of every read, virtual time) and what the
 * readers made of it, against a record taken from the app before K-line moved to the J2534 layer (rc.8, 7756a6e).
 * An equal record means equal requests, equal waiting and so the same reading rate, against the synthetic adapter.
 *
 * Run once with `KLINE_RECORD=write` to replace the record; do that only for an intended change on the wire.
 */
class KLineWireRecordTest {
    private val clock = ManualClock()
    private val log = StringBuilder()
    private val start = clock.now

    private var recorder: Recorder? = null

    private fun say(s: String) { recorder?.flush(); log.append(s).append('\n') }

    /** Repeated reads with the same outcome are one line. */
    private inner class Recorder(private val inner: FakeOpenPortDevice) : UsbBulkIo {
        private var last = ""
        private var times = 0
        private fun note(s: String) {
            if (s == last) { times++; return }
            flush()
            last = s; times = 1
        }
        fun flush() { if (times > 0) log.append(last + if (times > 1) " x$times" else "").append('\n'); times = 0; last = "" }
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
            val end = bytes.indexOfFirst { it == '\n'.code.toByte() } + 1
            val payload = bytes.drop(end).joinToString("") { "%02X".format(it) }
            val n = inner.bulkOut(bytes, timeoutMs)
            say("@${clock.now - start} OUT/$timeoutMs ${String(bytes, 0, end, Charsets.US_ASCII).trim()} $payload".trim() + if (n == bytes.size) "" else " -> $n")
            return n
        }
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = inner.bulkIn(buffer, timeoutMs).also { note("  in/$timeoutMs -> $it") }
        override fun close() { say("@${clock.now - start} close"); inner.close() }
    }

    private fun item(n: Int, at: Int, module: SsmModule = SsmModule.ENGINE, bytes: Int = 1) =
        SsmParameterAddress("i$n", (at until at + bytes).toList(), bytes, { b -> b.fold(0.0) { a, x -> a * 256 + (x.toInt() and 0xFF) } }, module)

    private fun ecu() = FakeVehicleTransport().apply {
        acceptsWrites = true
        for (a in 0 until 200) { putMemory(0x100 + a, (a * 7) and 0xFF); putMemory(0x20000 + a, (a * 5) and 0xFF) }
        tcu = FakeVehicleTransport().apply { putMemory(0x49, 0x33); putMemory(0x4A, 0x44) }
    }

    private fun authorization(): DailyRunAuthorization {
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()).also { it.set(true) }, clock) { "f" }
        return assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization
    }

    private fun show(r: SsmPollResult) = say("= " + r.values.joinToString(" ") { "${it.parameterId}=${it.value}" } +
        r.missing.joinToString("") { " ${it.parameterId}?${it.reason}" } + r.errors.joinToString("") { " !${it.kind}/${it.detail}" })

    private fun <T> attempt(what: String, block: () -> T): T? = try {
        block().also { say("= $what ok") }
    } catch (e: Exception) {
        say("= $what: ${e.javaClass.simpleName} ${(e as? OpenPortException)?.fault ?: ""} ${e.message}"); null
    }

    private fun scenario(name: String, setUp: FakeOpenPortDevice.() -> Unit = {}, run: (UsbBulkIo, FakeOpenPortDevice) -> Unit) {
        for (numbered in listOf(true, false)) {
            clock.now = start
            say("## $name, ${if (numbered) "1.17.4877" else "1.15.4340"}")
            val d = FakeOpenPortDevice(clock, ecu()).apply {
                batteryMillivolts = 12_400
                omitSeq = !numbered
                if (!numbered) firmware = "main code version : 1.15.4340"
                setUp()
            }
            val r = Recorder(d).also { recorder = it }
            run(r, d)
            r.flush()
            recorder = null
        }
    }

    /** The product's way to an open link; [use] also gets the authorization. */
    private fun vehicle(io: UsbBulkIo, use: (VehicleTransport, DailyRunAuthorization) -> Unit = { _, _ -> }) {
        val auth = authorization()
        val f = DailyVehicleTransportFactory(auth, clock) { io }
        val t = attempt("open") { f.open() }
        say("= step=${f.lastFailedStep} fw=${f.lastFirmware} mv=${f.lastMillivolts}")
        if (t != null) {
            use(t, auth)
            say("= ${t.linkFacts()?.summary()}")
            t.close()
            attempt("write after close") { t.write(byteArrayOf(1), 10) }
            say("= read after close ${t.read(ByteArray(8), 10)}")
        }
    }

    private fun VehicleTransport.reader() = SsmReader(this, clock).also { r -> say("= init ${r.init().javaClass.simpleName}") }

    @Test fun theWireIsTheOneOfRc8() {
        scenario("identify only", { batteryMillivolts = 130 }) { io, _ ->
            val s = OpenPortSession(io, clock)
            say("= ${attempt("identify") { s.identify() }}")
            s.close()
            say("= ${s.closeReport?.summary()}")
        }
        scenario("adapter only", { batteryMillivolts = 130 }) { io, _ ->
            val s = OpenPortSession(io, clock)
            attempt("open") { s.openSsmTransport() }?.let { t -> val r = t.reader(); show(r.poll(r.plan(listOf(item(1, 0x100), item(2, 0x110, bytes = 2))))) }
            s.close()
            say("= ${s.closeReport?.summary()}")
        }
        scenario("single reads, 64 items in three requests") { io, _ ->
            vehicle(io) { t, _ -> val r = t.reader(); val p = r.plan(List(64) { item(it, 0x100 + 2 * it, bytes = 1 + it % 2) }); repeat(2) { show(r.poll(p)) } }
        }
        for ((packet, record) in listOf(64 to 512, 7 to 5)) scenario("continuous, blocks, transmission, change of items, $packet/$record",
            { packetSize = packet; dataRecordChunk = record }) { io, _ ->
            vehicle(io) { t, _ ->
                val r = t.reader()
                say("= tcu ${r.initTransmission().javaClass.simpleName}")
                val many = SsmCycleReader(r, List(40) { item(it, 0x100 + 2 * it) }, emptySet(), FastReadHealth())
                repeat(5) { show(many.next()) }
                // A change of the items during a recording, then the trouble codes of the start of a run.
                val few = SsmCycleReader(r, listOf(item(1, 0x100), item(2, 0x49, SsmModule.TRANSMISSION)), emptySet(), FastReadHealth())
                show(r.poll(r.plan(listOf(item(3, 0x120)))))
                repeat(2) { show(few.next()) }
                val blocks = SsmCycleReader(r, List(8) { item(it, 0x20000 + 4 * it, bytes = 4) } + item(9, 0x4A, SsmModule.TRANSMISSION), setOf("i3"), FastReadHealth())
                repeat(3) { show(blocks.next()) }
                say("= bytes ${r.readBytes((0x100 until 0x100 + 100).toList()).javaClass.simpleName}")
            }
        }
        scenario("record layout of the vehicle capture", { loopback = true; aroInsideEcho = true; startEndMarkers = true; dataRecordChunk = 32 }) { io, _ ->
            vehicle(io) { t, _ -> val c = SsmCycleReader(t.reader(), List(10) { item(it, 0x100 + it) }, emptySet(), FastReadHealth()); repeat(4) { show(c.next()) } }
        }
        scenario("answer before the acknowledgement", { dataBeforeAro = true; garbageBeforeNextReply = byteArrayOf(0x61, 0x72, 0x33, 0x7F) }) { io, _ ->
            vehicle(io) { t, _ -> val r = t.reader(); show(r.poll(r.plan(listOf(item(1, 0x100))))) }
        }
        scenario("clear trouble codes") { io, _ ->
            vehicle(io) { t, a ->
                val r = t.reader()
                val permit = FaultClearPermit()
                say("= clear ${r.clearFaultMemory(permit)}")
                attempt("used permit") { t.clearFaultMemory(permit) }
                a.revoke()
                attempt("revoked") { t.clearFaultMemory(FaultClearPermit()) }
            }
        }
        scenario("not a read") { io, _ ->
            vehicle(io) { t, _ -> attempt("write request") { t.write(byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0, 0, 0x60, 0x40, 0xDD.toByte()), 100) } }
        }
        scenario("stopped during continuous answers") { io, _ ->
            vehicle(io) { t, a ->
                val r = t.reader()
                show(r.startContinuous(listOf(item(1, 0x100), item(2, 0x101))))
                show(r.nextContinuous())
                a.revoke()
                say("= stop ${r.stopContinuous()?.kind}")
                repeat(4) { attempt("stop read") { t.write(SsmRequests.readAddresses(listOf(0x100)).toBytes(), 100) } }
                show(r.poll(r.plan(listOf(item(1, 0x100), item(2, 0x101)))))
            }
        }
        for (setting in KLineSetting.entries) scenario("$setting refused", { errorFor = "ats3 ${setting.id} " to 15 }) { io, _ -> vehicle(io) { t, _ -> t.reader() } }
        scenario("settings unanswered", { atsReply = null }) { io, _ -> vehicle(io) }
        for (mv in listOf(130, 10_900, 16_500, null)) scenario("pin 16 $mv", { batteryMillivolts = mv }) { io, _ -> vehicle(io) }
        scenario("pin 16 nonsense", { arrReply = { "arr 15 99 $it" } }) { io, _ -> vehicle(io) }
        scenario("another firmware", { firmware = "main code version : 9.99.9999" }) { io, _ -> vehicle(io) }
        for (head in listOf("ati", "atr", "ata", "ato", "atf", "att", "atc")) scenario("$head refused", { errorFor = head to 7 }) { io, _ -> vehicle(io) { t, _ -> t.reader() } }
        for (verb in listOf("i", "r", "o", "f")) scenario("lost ar$verb", { dropNextReplyFor += verb }) { io, _ -> vehicle(io) { t, _ -> t.reader() } }
        for (verb in listOf("i", "r", "o")) scenario("late ar$verb", { lateNextReplyFor += verb }) { io, _ -> vehicle(io) { t, _ -> t.reader() } }
        scenario("a request is not acknowledged") { io, d ->
            vehicle(io) { t, _ ->
                val r = t.reader()
                d.dropNextReplyFor += "o"
                repeat(2) { show(r.poll(r.plan(listOf(item(1, 0x100))))) }
            }
        }
        for (writes in 1..15) scenario("unplugged after $writes writes", { disconnectAfterWrites = writes }) { io, _ ->
            vehicle(io) { t, _ -> val r = t.reader(); repeat(2) { show(r.poll(r.plan(listOf(item(1, 0x100))))) } }
        }
        scenario("cut USB write") { io, d ->
            vehicle(io) { t, _ -> val r = t.reader(); d.shortWriteNext = 5; repeat(2) { show(r.poll(r.plan(listOf(item(1, 0x100))))) } }
        }
        scenario("ECU silent, then broken answers") { io, d ->
            vehicle(io) { t, _ ->
                val r = t.reader(); val p = r.plan(listOf(item(1, 0x100), item(2, 0x101)))
                d.ecu!!.silentResponses = 1; show(r.poll(p))
                d.ecu.corruptChecksumResponses = 1; show(r.poll(p))
                d.ecu.truncateNextResponseAt = 4; show(r.poll(p))
                d.ecu.garbageBeforeNextResponse = byteArrayOf(1, 2, 3); show(r.poll(p))
                show(r.poll(p))
            }
        }

        val record = File("src/test/resources/kline/rc8-wire.txt")
        if (System.getenv("KLINE_RECORD") == "write") { record.parentFile.mkdirs(); record.writeText(log.toString()) }
        assertTrue(record.exists(), "no record")
        val (want, got) = record.readLines() to log.lines().dropLast(1)
        val at = want.zip(got).indexOfFirst { (a, b) -> a != b }.let { if (it < 0) minOf(want.size, got.size) else it }
        if (want != got) assertEquals(want.drop(maxOf(0, at - 8)).take(20).joinToString("\n"), got.drop(maxOf(0, at - 8)).take(20).joinToString("\n"), "first difference in line ${at + 1}, scenario ${want.take(at + 1).lastOrNull { it.startsWith("##") }}")
    }
}
