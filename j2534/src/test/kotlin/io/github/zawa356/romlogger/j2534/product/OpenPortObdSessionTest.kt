package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.maker.VirtualManufacturerEcu
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanAdapter
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanUsb
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanCommandGuard
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire
import org.junit.After
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** OpenPort in vehicle mode, over the byte-stream fake. All synthetic. */
class OpenPortObdSessionTest {
    private val bus = VirtualCanBus()
    private val ecu = VirtualObd2Ecu(bus)
    private val auth = TestAuthorization()
    private var pin16: Int? = 12_600
    private var firmware = "main code version : 1.17.4877"
    private lateinit var usb: FakeOpenPortCanUsb

    @After fun tearDown() = ecu.close()

    private fun factory(set: String? = null, wrap: (UsbBulkIo) -> UsbBulkIo = { it }): ObdSessionFactory {
        usb = FakeOpenPortCanUsb(FakeOpenPortCanAdapter(bus, options = FakeOpenPortCanAdapter.Options(identification = firmware))).also { it.pin16 = { pin16 } }
        return ObdProduct.openPortCan(ObdProduct.catalog(set), auth, SystemClock) { wrap(usb.open()) }
    }

    private fun ObdSession.one(id: String) = read(listOf(id)).single()
    private fun sent(verb: String) = usb.lines.count { it.startsWith(verb) }

    @Test fun `reads the car, pin 16 right before the channel and before every request`() {
        val s = factory().open()
        assertEquals("OpenPort 2.0 (main code version : 1.17.4877) / CAN_11BIT_500K", s.info)
        val r = s.read(listOf("ecu.engine_speed", "ecu.boost", "ecu.battery_voltage", "ecu.afr"))
        assertEquals(listOf(1726.0, null, 14.0, null), r.map { it.value })
        assertTrue(s.alive)
        s.close()
        s.close()
        assertEquals("closed", s.endReason)
        val lines = usb.lines.map { it.substringBefore(' ') }
        for ((i, l) in lines.withIndex()) if (l == "ato6" || l == "att6") assertEquals("atr", lines[i - 1])
        assertEquals(1, sent("ato"))
        assertEquals(1, sent("ato6 0 500000 0"))
        assertEquals(1, sent("atf"))
        assertEquals(listOf("atc6", "ata"), lines.takeLast(2))
        // Current data only.
        assertTrue(ecu.requests.isNotEmpty() && ecu.requests.all { it[0].toInt() == 1 })
    }

    @Test fun `voltage and firmware decide before a channel is opened`() {
        fun refused(): IOException = assertFailsWith<IOException> { factory().open() }.also {
            assertEquals(0, sent("ato"))
            assertEquals(0, sent("att"))
        }
        for (mv in listOf(130, 10_999)) { pin16 = mv; assertFalse(refused() is VehicleSafetyRefusedException, "$mv") }
        for (mv in listOf(15_501, null)) { pin16 = mv; assertIs<VehicleSafetyRefusedException>(refused(), "$mv") }
        for (mv in listOf(11_000, 15_500)) { pin16 = mv; factory().open().close() }
        pin16 = 12_600
        firmware = "main code version : 2.00.1"
        assertIs<VehicleSafetyRefusedException>(refused())
        assertEquals(0, sent("atr"))
    }

    @Test fun `voltage leaving the window ends the session before the next request`() {
        for (mv in listOf(9_000, 16_000, null)) {
            pin16 = 12_600
            val f = factory()
            val s = f.open()
            assertEquals(1726.0, s.one("ecu.engine_speed").value)
            val requests = sent("att")
            pin16 = mv
            assertEquals(SsmMissingReasons.NO_RESPONSE, s.one("ecu.engine_speed").missingReason)
            assertEquals(requests, sent("att"))
            assertFalse(s.alive)
            assertTrue("pin 16" in s.endReason!!)
            assertEquals(listOf("atc6", "ata"), usb.lines.takeLast(2).map { it.substringBefore(' ') })
            assertEquals(mv != 9_000, assertFailsWith<IOException> { f.open() } is VehicleSafetyRefusedException)
        }
    }

    @Test fun `nothing is written after the revocation, whichever write it falls behind`() {
        class Revoking(val inner: UsbBulkIo, val before: Int) : UsbBulkIo by inner {
            var writes = 0
            override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
                assertFalse(auth.isRevoked, "written after the revocation")
                return inner.bulkOut(bytes, timeoutMs).also { if (++writes == before) auth.isRevoked = true }
            }
        }
        lateinit var io: Revoking
        factory { Revoking(it, -1).also { r -> io = r } }.open().use { it.one("ecu.engine_speed") }
        val total = io.writes
        assertTrue(total > 10)
        for (n in 1..total) {
            auth.isRevoked = false
            val f = factory { Revoking(it, n).also { r -> io = r } }
            try {
                f.open().use { s ->
                    s.one("ecu.engine_speed")
                    if (auth.isRevoked) assertEquals("authorization revoked", s.endReason)
                }
            } catch (_: VehicleSafetyRefusedException) {
                assertTrue(auth.isRevoked)
            }
            assertEquals(n, io.writes)
        }
        var opened = false
        assertFailsWith<VehicleSafetyRefusedException> { factory { opened = true; it }.open() }
        assertFalse(opened)
    }

    @Test fun `after a stop only closing commands are written, whichever write it falls behind`() {
        class Stopping(val inner: UsbBulkIo, val before: Int) : UsbBulkIo by inner {
            val lines = ArrayList<String>()
            override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
                lines += String(bytes, Charsets.ISO_8859_1).substringBefore('\r').substringBefore(' ')
                return inner.bulkOut(bytes, timeoutMs).also { if (lines.size == before) auth.isStopping = true }
            }
        }
        lateinit var io: Stopping
        factory { Stopping(it, -1).also { r -> io = r } }.open().use { it.one("ecu.engine_speed") }
        val all = io.lines.toList()
        for (n in 1..all.size) {
            auth.isStopping = false
            val f = factory { Stopping(it, n).also { r -> io = r } }
            try { f.open().use { it.one("ecu.engine_speed") } } catch (_: VehicleSafetyRefusedException) { assertTrue(auth.isStopping) }
            assertEquals(all.take(n), io.lines.take(n))
            val after = io.lines.drop(n)
            assertTrue(after.all { it == "atc6" || it == "ata" }, "$n: $after")
            // Whatever was opened is closed again.
            if ("ato6" in io.lines) assertTrue(io.lines.lastIndexOf("atc6") > io.lines.indexOf("ato6"), "$n: ${io.lines}")
            assertEquals("ata", io.lines.last())
        }
        assertFailsWith<VehicleSafetyRefusedException> { factory { error("opened") }.open() }
    }

    @Test fun `another firmware than before in the run is refused before the channel`() {
        factory().open().close()
        assertEquals(listOf(firmware), auth.firmwares)
        auth.firmwareOk = false
        assertFailsWith<VehicleSafetyRefusedException> { factory().open() }
        assertEquals(0, sent("ato"))
    }

    @Test fun `an open channel without an answer is told apart from an adapter that fails before`() {
        ecu.silent = true
        assertIs<NoAnswerOverCanException>(assertFailsWith<IOException> { factory().open() })
        ecu.silent = false
        pin16 = 9_000
        assertFalse(assertFailsWith<IOException> { factory().open() } is NoAnswerOverCanException)
    }

    @Test fun `close from another thread and a revocation end a waiting read`() {
        for (end in listOf<(ObdSession) -> Unit>({ it.close() }, { auth.isRevoked = true })) {
            auth.isRevoked = false
            ecu.responsePendingCount = 0
            val s = factory().open()
            // The ECU asks for time and never answers: up to 5 s of waiting.
            ecu.negativeOverrides = mapOf((1 to 0x0C) to 0x78)
            thread { Thread.sleep(150); end(s) }
            val t = System.nanoTime()
            assertEquals(SsmMissingReasons.NO_RESPONSE, s.one("ecu.engine_speed").missingReason)
            assertTrue(System.nanoTime() - t < 2_000_000_000L)
            assertFalse(s.alive)
            ecu.negativeOverrides = emptyMap()
        }
    }

    @Test fun `chosen set also on a pair that is not an OBD-II one`() {
        val yaris = VirtualManufacturerEcu(bus, mapOf((0x22 to 0x1074) to byteArrayOf(0x0F, 0xA0.toByte())), 0x700, 0x708)
        val id = "ecu.mfr_toyota_gr_yaris_oil_pressure"
        factory().open().use { assertEquals(SsmMissingReasons.NOT_DEFINED, it.one(id).missingReason) }
        assertTrue(yaris.requests.isEmpty())
        factory("toyota_gr_yaris").open().use {
            assertEquals(1, sent("atf"))
            val r = it.read(listOf(id, "ecu.engine_speed", id))
            assertEquals(3.125, r[0].value)
            assertEquals(1726.0, r[1].value)
            assertEquals(2, sent("atf"))
        }
        assertEquals(1, yaris.requests.size)
        // 29-bit units are out of reach here, and nothing is sent for them.
        factory("honda_odyssey").open().use { s ->
            val ids = ObdProduct.catalog("honda_odyssey").items.map { it.parameterId }.filter { "mfr" in it }
            assertTrue(s.read(ids).all { it.missingReason == SsmMissingReasons.NOT_DEFINED })
        }
        yaris.close()
    }

    @Test fun `no answer from the car is worth another try, an unplugged adapter ends the session`() {
        ecu.silent = true
        assertFalse(assertFailsWith<IOException> { factory().open() } is VehicleSafetyRefusedException)
        assertEquals(1, sent("atc6"))
        ecu.silent = false
        val s = factory().open()
        usb.adapter.unplug()
        assertEquals(SsmMissingReasons.NO_RESPONSE, s.one("ecu.engine_speed").missingReason)
        assertFalse(s.alive)
        val e = assertFailsWith<IOException> { ObdProduct.openPortCan(ObdProduct.catalog(null), auth, SystemClock) { error("/dev/bus/usb/001") }.open() }
        assertFalse("/dev" in e.message!!)
    }

    @Test fun `the vehicle mode needs an authorization, the other modes take none`() {
        assertFailsWith<IllegalArgumentException> { OpenPortUsbCanWire({ error("") }, SystemClock, OpenPortUsbCanWire.Mode.VEHICLE_READ_ONLY) }
        assertFailsWith<IllegalArgumentException> { OpenPortUsbCanWire({ error("") }, SystemClock, OpenPortUsbCanWire.Mode.READ_ONLY_REQUESTS, authorization = auth) }
    }

    @Test fun `byte guard of the vehicle mode`() {
        fun line(s: String, vararg payload: Int) = "$s\r\n".toByteArray() + ByteArray(payload.size) { payload[it].toByte() }
        fun OpenPortCanCommandGuard.allows(b: ByteArray) = check(b) is OpenPortCanCommandGuard.Verdict.Allowed
        val g = OpenPortCanCommandGuard(allowTransmit = true, vehicle = true, makerPairs = setOf(0x700 to 0x708))
        fun filter(rx: Int, tx: Int) = line("atf6 3 64 4 300", 255, 255, 255, 255, 0, 0, rx shr 8, rx and 255, 0, 0, tx shr 8, tx and 255)
        val obd = line("att6 6 64 300000 300", 0, 0, 7, 0xE0, 1, 0x0C)
        for (ok in listOf(line("ato6 0 500000 0 300"), line("atc6 300"), filter(0x7E8, 0x7E0), filter(0x708, 0x700), obd)) assertTrue(g.allows(ok))
        val refused = listOf(
            line("ato6 0 250000 0 300"), line("ato6 256 500000 0 300"), line("ato5 0 500000 0 300"), line("atf5 1 0 4 300", 0, 0, 0, 0, 0, 0, 0, 0),
            line("att5 7 0 300000 300", 0, 0, 7, 0xDF, 2, 1, 0x0C), filter(0x709, 0x701), filter(0x708, 0x7E0),
            line("att6 5 64 300000 300", 0, 0, 7, 0xE0, 4), line("att6 7 64 300000 300", 0, 0, 7, 0xE0, 0x22, 0x10, 0x74),
        )
        for (no in refused) assertFalse(g.allows(no), String(no, Charsets.ISO_8859_1))
        assertFalse(OpenPortCanCommandGuard(allowTransmit = true).allows(filter(0x708, 0x700)))
        assertFailsWith<IllegalArgumentException> { OpenPortCanCommandGuard(makerPairs = setOf(0x123 to 0x12B)) }
    }
}
