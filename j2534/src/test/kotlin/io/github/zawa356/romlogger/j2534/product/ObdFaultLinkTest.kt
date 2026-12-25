package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearResult
import io.github.zawa356.romlogger.core.vehicle.faults.FaultProblem
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadResult
import io.github.zawa356.romlogger.core.vehicle.faults.FaultReadout
import io.github.zawa356.romlogger.core.vehicle.faults.FreezeValue
import io.github.zawa356.romlogger.core.vehicle.faults.clearFaults
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.elm327.EchoInterlock
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Destination
import io.github.zawa356.romlogger.j2534.elm327.Elm327Protocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReadPolicy
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.obd.VirtualObdFaults
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanAdapter
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanUsb
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading and clearing trouble codes over OBD-II with pretend adapters and cars. All synthetic. */
class ObdFaultLinkTest {
    private val config = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15, tryObdOnUds = true)
    private val auth = TestAuthorization()
    private val closing = ArrayList<AutoCloseable>()

    @After fun tearDown() = closing.forEach { it.close() }

    private fun rest(rpm: Int = 0, speed: Int = 0) = Obd2VehicleProfile(mapOf(
        0x0C to byteArrayOf((rpm * 4 shr 8).toByte(), (rpm * 4).toByte()), 0x0D to byteArrayOf(speed.toByte())), Obd2VehicleProfile.SYNTHETIC_VIN)
    private val frozen = mapOf(0x0C to byteArrayOf(0x1A, 0xF8.toByte()), 0x0D to byteArrayOf(60))
    private fun faults() = VirtualObdFaults(listOf(0x0301, 0x0171, 0xC123, 0x0420), listOf(0x0455), listOf(0x0301), frozen)
    private fun engine(faults: VirtualObdFaults, address: Int = 0x7E8, profile: Obd2VehicleProfile = rest()) = VirtualElmEcu(address, profile, faults = faults)
    private fun elm(vararg ecus: VirtualElmEcu, protocol: Elm327Protocol = Elm327Protocol.CAN_11BIT_500K, quirks: Elm327Quirks = Elm327Quirks()) = VirtualElm327(protocol, quirks, ecus.toList())

    private fun open(elm: VirtualElm327, set: String? = null): ObdSession =
        ObdProduct.elm327Any(ObdProduct.catalog(set), auth, true, config) { elm }.open().also { closing += it }

    private fun ObdSession.codes(): FaultReadout = assertIs<FaultReadResult.Read>(faults!!.read()).readout
    private fun ObdSession.clear(confirmed: Set<String>) = faults!!.clearFaults(confirmed, { true }) { true }
    private fun VirtualElm327.sent(service: Int) = busRequests.count { it[0].toInt() == service }

    // ---- reading ----------------------------------------------------------------------------

    @Test fun `an ELM327 on CAN tells confirmed, pending and permanent codes and the frozen moment`() {
        val e = elm(engine(faults()))
        val s = open(e)
        val r = s.codes()
        assertEquals(listOf("P0171", "P0301", "P0420", "U0123"), r.stored)
        assertEquals(emptyList(), r.current)
        val o = r.obd!!
        assertEquals(listOf("P0455"), o.pending)
        assertEquals(listOf("P0301"), o.permanent)
        assertEquals(true, o.lamp)
        assertFalse(o.incomplete)
        assertEquals("P0301", o.freezeFrame!!.code)
        assertEquals(listOf(1726.0 to "rpm", 60.0 to "km/h"), o.freezeFrame!!.values.map { it.value to it.unit })
        assertEquals(setOf("P0171", "P0301", "P0420", "U0123", "P0455"), r.clearable)
        // The recording goes on over the same link.
        assertEquals(0.0, s.read(listOf("ecu.engine_speed")).single().value)
        assertEquals(0, e.sent(0x04))
    }

    @Test fun `older buses send three codes at a time and need not answer without codes`() {
        for (p in listOf(Elm327Protocol.ISO9141_2, Elm327Protocol.ISO14230_FAST, Elm327Protocol.J1850_VPW, Elm327Protocol.J1850_PWM)) {
            val r = open(elm(engine(faults(), 0x10), protocol = p)).codes()
            assertEquals(listOf("P0171", "P0301", "P0420", "U0123"), r.stored, "$p")
            assertEquals(listOf("P0455"), r.obd!!.pending)
            assertNull(r.obd!!.permanent, "not on this bus, not 'none'")
            assertFalse(r.obd!!.incomplete)
            assertEquals("P0301", r.obd!!.freezeFrame!!.code)

            val none = elm(engine(VirtualObdFaults(), 0x10), protocol = p)
            none.replyFilter = { line, reply -> if (line == "03" || line == "07") "NO DATA" else reply }
            val quiet = open(none).codes()
            assertEquals(emptySet(), quiet.all)
            assertEquals(false, quiet.obd!!.lamp)
            assertNull(quiet.obd!!.pending)
        }
    }

    @Test fun `silence and damaged answers are never no codes`() {
        val silent = elm(engine(faults()))
        silent.replyFilter = { line, reply -> if (line == "03") "NO DATA" else reply }
        assertEquals(FaultProblem.ECU_NO_ANSWER, assertIs<FaultReadResult.Failed>(open(silent).faults!!.read()).problem)

        // Four codes announced, one message of three lost.
        val lossy = elm(engine(faults(), 0x10), protocol = Elm327Protocol.ISO9141_2)
        lossy.replyFilter = { line, reply -> if (line == "03") reply.substringBeforeLast('\r') else reply }
        val r = open(lossy).codes()
        assertEquals(3, r.stored.size)
        assertTrue(r.obd!!.incomplete)

        assertNull(ObdFaultReads.decodeCodes(3, listOf(byteArrayOf(0x43, 2, 1, 0x71)), can = true))
        assertNull(ObdFaultReads.decodeCodes(3, listOf(byteArrayOf(0x43)), can = true))
        assertNull(ObdFaultReads.decodeCodes(3, emptyList(), can = false))
        assertEquals(emptyList(), ObdFaultReads.decodeCodes(3, listOf(byteArrayOf(0x43, 0)), can = true))
    }

    @Test fun `every unit is asked, and one that does not tell is reported`() {
        val tcu = VirtualObdFaults(listOf(0x0700))
        val e = elm(engine(faults()), engine(tcu, 0x7E9))
        val r = open(e).codes()
        assertTrue("P0700" in r.stored && r.stored.size == 5 && !r.obd!!.incomplete)

        val mute = VirtualElmEcu(0x7E9, rest()) // takes part in OBD-II and answers nothing about codes
        assertTrue(open(elm(engine(faults()), mute)).codes().obd!!.incomplete)
    }

    @Test fun `29-bit cars, clones without addressing and cars on UDS`() {
        assertEquals(4, open(elm(engine(faults(), 0x18DAF110), protocol = Elm327Protocol.CAN_29BIT_500K)).codes().stored.size)
        val clone = Elm327Quirks(unknownCommands = listOf("ATSH", "ATCRA", "ATAL"))
        assertEquals(4, open(elm(engine(faults()), quirks = clone)).codes().stored.size)
        assertEquals(4, open(elm(engine(faults()), quirks = Elm327Quirks(headersStuckOff = true))).codes().stored.size)

        val uds = elm(VirtualElmEcu(0x7E8, rest(), obdOnUds = true, faults = faults()))
        val s = open(uds)
        val r = s.codes()
        assertEquals(listOf("P0171-1C", "P0301-1C", "P0420-1C", "U0123-1C"), r.stored)
        assertEquals(listOf("P0455-1C"), r.obd!!.pending)
        assertNull(r.obd!!.lamp)
        assertEquals(FaultClearResult.NotSent(FaultProblem.NOT_SUPPORTED), s.clear(r.clearable))
        assertEquals(0, uds.sent(0x04) + uds.sent(0x14))
    }

    @Test fun `Subaru's CAN generation answers the standard services, J1939 is only listened to`() {
        val s = ObdProduct.synthetic(ObdProduct.catalog(ObdProduct.SSM_OVER_CAN)).open().also { closing += it }
        assertEquals(listOf("P0301"), s.codes().stored)
        assertNull(ObdProduct.synthetic(ObdProduct.catalog(ObdProduct.J1939)).open().also { closing += it }.faults)
    }

    // ---- clearing ---------------------------------------------------------------------------

    @Test fun `clears each unit with codes once`() {
        val f = faults()
        val without = VirtualObdFaults()
        val e = elm(engine(f), engine(without, 0x7E9))
        val s = open(e)
        assertEquals(FaultClearResult.Accepted, s.clear(s.codes().clearable))
        assertEquals(1 to 0, f.clears to without.clears)
        assertEquals("ATI", e.executedLines.last(), "an empty line must not repeat the clear")
        assertFalse(s.alive)

        val both = listOf(faults(), VirtualObdFaults(listOf(0x0700)))
        val t = open(elm(engine(both[0]), engine(both[1], 0x7E9)))
        assertEquals(FaultClearResult.Accepted, t.clear(t.codes().clearable))
        assertEquals(listOf(1, 1), both.map { it.clears })

        val k = faults()
        val old = open(elm(engine(k, 0x10), protocol = Elm327Protocol.ISO9141_2))
        assertEquals(FaultClearResult.Accepted, old.clear(old.codes().clearable))
        assertEquals(1, k.clears)
    }

    @Test fun `nothing is sent unless every condition is met`() {
        fun refused(problem: FaultProblem, profile: Obd2VehicleProfile = rest(), confirmed: Set<String>? = null, change: VirtualElm327.() -> Unit = {}) {
            val e = elm(engine(faults(), profile = profile))
            val s = open(e)
            val shown = confirmed ?: s.codes().clearable
            e.change()
            assertEquals(FaultClearResult.NotSent(problem), s.clear(shown), "$problem")
            assertEquals(0, e.sent(0x04))
        }
        refused(FaultProblem.NOT_AT_REST, rest(rpm = 750))
        refused(FaultProblem.NOT_AT_REST, rest(speed = 1))
        refused(FaultProblem.MOTION_UNKNOWN) { replyFilter = { line, r -> if (line == "010C") "NO DATA" else r } }
        refused(FaultProblem.MOTION_UNKNOWN) { replyFilter = { line, r -> if (line == "010D") "NO DATA" else r } }
        refused(FaultProblem.CODES_CHANGED, confirmed = setOf("P0171"))
        refused(FaultProblem.ECU_NO_ANSWER) { replyFilter = { line, r -> if (line == "03") "NO DATA" else r } }
        // Permanent codes alone cannot be cleared.
        val only = open(elm(engine(VirtualObdFaults(permanent = listOf(0x0301)))))
        assertEquals(FaultClearResult.NotSent(FaultProblem.CODES_CHANGED), only.clear(only.codes().clearable))

        val lossy = elm(engine(faults(), 0x10), protocol = Elm327Protocol.ISO9141_2)
        lossy.replyFilter = { line, reply -> if (line == "03") reply.substringBeforeLast('\r') else reply }
        val s = open(lossy)
        assertEquals(FaultClearResult.NotSent(FaultProblem.INCOMPLETE), s.clear(s.codes().clearable))
        val blind = elm(engine(faults()), quirks = Elm327Quirks(noEcho = true))
        val unverified = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15, echoInterlock = EchoInterlock.OFF)
        val b = ObdProduct.elm327Any(ObdProduct.catalog(null), auth, true, unverified) { blind }.open().also { closing += it }
        assertEquals(FaultClearResult.NotSent(FaultProblem.NOT_SUPPORTED), b.clear(b.codes().clearable))
        assertEquals(0, lossy.sent(0x04) + blind.sent(0x04))
    }

    @Test fun `a refusal is told from an unknown result, and nothing is repeated`() {
        fun result(change: (VirtualElm327, VirtualObdFaults) -> Unit): Pair<FaultClearResult, Int> {
            val f = faults()
            val e = elm(engine(f))
            val s = open(e)
            val shown = s.codes().clearable
            change(e, f)
            return s.clear(shown) to f.clears
        }
        assertEquals(FaultClearResult.NotSent(FaultProblem.ECU_REFUSED) to 1, result { _, f -> f.clearRefusal = 0x22 })
        assertEquals(FaultClearResult.Unknown to 1, result { _, f -> f.clearRefusal = 0x78 })
        assertEquals(FaultClearResult.Unknown to 1, result { _, f -> f.silentClear = true })
        // A character lost on the way to the adapter: seen in the echo before the line is executed.
        assertEquals(FaultClearResult.NotSent(FaultProblem.LINK_REFUSED) to 0, result { e, _ ->
            e.inputFilter = { b -> if (b.contentEquals("04".toByteArray())) "4".toByteArray() else b }
        })
        // One of two units clears.
        val units = listOf(faults(), VirtualObdFaults(listOf(0x0700)).apply { clearRefusal = 0x22 })
        val s = open(elm(engine(units[0]), engine(units[1], 0x7E9)))
        assertEquals(FaultClearResult.Unknown, s.clear(s.codes().clearable))
    }

    @Test fun `the ordinary paths still refuse to clear`() {
        val anything = Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7E0)
        for (p in listOf(byteArrayOf(4), byteArrayOf(4, 0), byteArrayOf(3, 0), byteArrayOf(2, 0x0C), byteArrayOf(2, 0x0C, 1), byteArrayOf(0x14, -1, -1, 0x33), byteArrayOf(0x19, 2, 8), byteArrayOf(1, 5), byteArrayOf())) {
            assertNotNull(ObdFaultReads.ELM_POLICY.check(p, anything), p.toList().toString())
            assertNotNull(ObdFaultReadPolicy().check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0, p))))
        }
        assertNull(ObdFaultReadPolicy().check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0, byteArrayOf(3)))))
        assertNotNull(ObdFaultReadPolicy().check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7DF, byteArrayOf(3)))))
    }

    // ---- OpenPort ---------------------------------------------------------------------------

    private val bus = VirtualCanBus()
    private var pin16: Int? = 12_600
    private lateinit var usb: FakeOpenPortCanUsb

    private fun openPort(set: String? = null): ObdSession {
        usb = FakeOpenPortCanUsb(FakeOpenPortCanAdapter(bus, options = FakeOpenPortCanAdapter.Options(identification = "main code version : 1.17.4877"))).also { it.pin16 = { pin16 } }
        return ObdProduct.openPortCan(ObdProduct.catalog(set), auth, SystemClock) { usb.open() }.open().also { closing += it }
    }

    private fun unit(f: VirtualObdFaults, n: Int = 0, profile: Obd2VehicleProfile = rest()) =
        VirtualObd2Ecu(bus, profile, physicalRequestId = 0x7E0 + n, responseId = 0x7E8 + n).also { it.faults = f; closing += it }

    @Test fun `the same over an OpenPort, engine and transmission`() {
        val f = faults()
        val tcu = VirtualObdFaults(listOf(0x0700, 0x0730, 0x0741))
        val engine = unit(f)
        unit(tcu, 1)
        val s = openPort()
        val r = s.codes()
        assertEquals(listOf("P0171", "P0301", "P0420", "P0700", "P0730", "P0741", "U0123"), r.stored)
        assertEquals(listOf("P0301"), r.obd!!.permanent)
        assertEquals("P0301", r.obd!!.freezeFrame!!.code)
        assertEquals(0.0, s.read(listOf("ecu.engine_speed")).single().value)
        assertEquals(FaultClearResult.Accepted, s.clear(r.clearable))
        assertEquals(1 to 1, f.clears to tcu.clears)
        val lines = usb.lines.map { it.substringBefore(' ') }
        for ((i, l) in lines.withIndex()) if (l == "att6") assertEquals("atr", lines[i - 1], "pin 16 before every request")
        assertContentEquals(byteArrayOf(4), engine.requests.last { it[0].toInt() == 4 })
        // Used up: the codes are gone, and another try starts from the beginning.
        assertEquals(FaultClearResult.NotSent(FaultProblem.CODES_CHANGED), s.clear(r.clearable))
        assertEquals(1, f.clears)
    }

    @Test fun `an OpenPort without a transmission unit, at the wrong moment`() {
        val f = faults()
        val e = unit(f)
        val s = openPort()
        val shown = s.codes().also { assertFalse(it.obd!!.incomplete) }.clearable
        e.profile = rest(rpm = 700)
        assertEquals(FaultClearResult.NotSent(FaultProblem.NOT_AT_REST), s.clear(shown))
        e.profile = rest()
        f.clearRefusal = 0x22
        assertEquals(FaultClearResult.NotSent(FaultProblem.ECU_REFUSED), s.clear(shown))
        f.clearRefusal = null
        f.silentClear = true
        assertEquals(FaultClearResult.Unknown, s.clear(shown))
        f.stored = listOf(0x0301); f.pending = emptyList(); f.silentClear = false
        // The voltage leaves the window after the last check of the procedure.
        var asked = 0
        val clears = f.clears
        assertEquals(FaultClearResult.NotSent(FaultProblem.LINK_REFUSED), s.faults!!.clearFaults(setOf("P0301"), { if (++asked == 2) pin16 = 9_000; true }) { true })
        assertEquals(clears, f.clears)
        assertFalse(s.alive)
    }

    @Test fun `freeze frame names are those of the items`() {
        val r = open(elm(engine(faults()))).codes()
        val names = ObdProduct.catalog(null).items.map { it.name }
        assertTrue(r.obd!!.freezeFrame!!.values.all { v: FreezeValue -> v.name in names })
    }
}
