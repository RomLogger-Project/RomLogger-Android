package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticFaultMemory
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Everything here is SYNTHETIC: no adapter, no ECU. */
class FaultCodeSessionTest {
    private val clock = ManualClock()
    private val catalog = catalogOf(SyntheticProductDefinition.bytes().decodeToString())
    private val maf = "P0101 SYNTHETIC MAF RANGE"
    private val cat = "P0420 SYNTHETIC CATALYST EFFICIENCY"
    private val shown = setOf(maf, cat)
    private val frame = listOf(0x80, 0x10, 0xF0, 0x05, 0xB8, 0x00, 0x00, 0x60, 0x40, 0xDD).map { it.toByte() }.toByteArray()

    private fun catalogOf(xml: String) =
        DefinitionProductCatalog.build(LoggerDefinitionParser().parse(xml.byteInputStream()), "synthetic", 0L, true)

    private fun session(t: VehicleTransport, c: DefinitionProductCatalog = catalog) =
        FaultCodeSession(t, c, assertNotNull(FaultCodeReader.of(c.definition)), clock).also { assertNotNull(it.connect()) }

    /** Engine off, car standing, the codes of [SyntheticFaultMemory]; records every byte sequence sent. */
    private fun ecu() = FakeVehicleTransport(clock).apply {
        acceptsWrites = true
        capabilities = SyntheticSsmEcu.DEFAULT_CAPABILITIES
        romId = ByteArray(5) { 0x5E }
        putMemory(0x0E1300, 1, 0, 0xFF); putMemory(0x0E1310, 1, 2, 0xFF)
    }

    private fun authorization(): DailyRunAuthorization {
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()).also { it.set(true) }, clock) { "f" }
        return assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization
    }

    private fun open(device: FakeOpenPortDevice, auth: DailyRunAuthorization = authorization()) =
        DailyVehicleTransportFactory(auth, clock) { device.also { it.batteryMillivolts = 12_400 } }.open()

    private fun FakeVehicleTransport.writes() = requests.filter { it[4] == 0xB8.toByte() }

    // ---- reading ------------------------------------------------------------------------

    @Test fun readsCurrentAndStoredCodesAndNeverCountsAnAbsentAddress() {
        val r = assertIs<FaultReadResult.Read>(session(ecu()).read()).readout
        assertEquals(FaultReadout(listOf(maf), listOf(maf, cat), unreadable = 1), r)
    }

    @Test fun silenceOrAnEcuWithoutTheseAddressesIsNotAnEmptyResult() {
        val e = ecu(); val s = session(e)
        e.silentResponses = 1
        assertEquals(FaultProblem.ECU_NO_ANSWER, assertIs<FaultReadResult.Failed>(s.read()).problem)
        for (a in listOf(0x0E1300, 0x0E1310)) e.putMemory(a, 0xFF, 0xFF, 0xFF)
        assertIs<FaultReadResult.Failed>(s.read())
    }

    @Test fun manyCodesAreReadInRequestsOf40AndAFailureInTheMiddleFailsAll() {
        val rows = (0 until 77).joinToString("") { n ->
            (0..7).joinToString("") { b -> "<dtcode id=\"D$n$b\" name=\"P${1000 + n * 8 + b} X\" tmpaddr=\"0x%06X\" memaddr=\"0x%06X\" bit=\"$b\"/>".format(0x100 + n, 0x200 + n) }
        }
        val c = catalogOf(SyntheticProductDefinition.bytes().decodeToString().replace(Regex("(?s)<dtcodes>.*</dtcodes>"), "<dtcodes>$rows</dtcodes>"))
        val e = ecu().apply { putMemory(0x100 + 76, 0x80); putMemory(0x200, 0x01) }
        val s = session(e, c)
        val before = e.requests.size
        assertEquals(FaultReadout(listOf("P${1000 + 76 * 8 + 7} X"), listOf("P1000 X")), assertIs<FaultReadResult.Read>(s.read()).readout)
        assertEquals(listOf(40, 40, 40, 34), e.requests.drop(before).map { (it.size - 7) / 3 })
        assertTrue(e.requests.all { SsmRequestAllowlist.check(it) == null })
        var n = 0
        e.silentWhen = { ++n == 2 }
        assertIs<FaultReadResult.Failed>(s.read())
        assertEquals(2, n, "nothing more is asked after a failure")
    }

    @Test fun unusableEntriesAndTheNoFaultEntryAreLeftOut() {
        val rows = """<dtcode id="a" name="P0000 PASS CODE" tmpaddr="0x1" memaddr="0x2" bit="0"/>
            <dtcode id="b" name="P0001 A" tmpaddr="zz" memaddr="0x2" bit="0"/><dtcode id="c" name="P0002 B" tmpaddr="0x1" memaddr="0x2" bit="8"/>
            <dtcode id="d" name="P0003 C" tmpaddr="0x1" bit="1"/><dtcode id="e" name="P0004 D" tmpaddr="0x1" memaddr="0x2" bit="7"/>"""
        val d = LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().decodeToString()
            .replace(Regex("(?s)<dtcodes>.*</dtcodes>"), "<dtcodes>$rows</dtcodes>").byteInputStream())
        assertEquals(listOf("P0004 D"), d.faultCodes.map { it.name })
        assertEquals(0, d.skippedParameters)
        assertNull(FaultCodeReader.of(d.copy(faultCodes = emptyList())))
    }

    // ---- clearing -----------------------------------------------------------------------

    @Test fun clearsOverTheAdapterWithExactlyTheOneFixedFrame() {
        val e = ecu(); val d = FakeOpenPortDevice(clock, e)
        val t = open(d)
        var saved: FaultReadout? = null
        assertEquals(FaultClearResult.Accepted, session(t).clearFaults(shown, { true }) { saved = it; assertTrue(e.writes().isEmpty(), "saved first"); true })
        assertEquals(shown, saved!!.all)
        assertContentEquals(frame, e.writes().single())
        assertTrue(e.requests.filter { it[4] != 0xB8.toByte() }.all { SsmRequestAllowlist.check(it) == null })
        // Right before it: engine speed and vehicle speed.
        assertEquals(2 + 3 * 3, e.requests[e.requests.size - 2][3].toInt())
        t.close()
    }

    @Test fun nothingIsSentWhenAConditionIsNotMet() {
        fun refused(problem: FaultProblem, confirmed: Set<String> = shown, allowed: () -> Boolean = { true }, save: Boolean = true, change: FakeVehicleTransport.() -> Unit = {}) {
            val e = ecu(); val s = session(open(FakeOpenPortDevice(clock, e)))
            e.change()
            assertEquals(FaultClearResult.NotSent(problem), s.clearFaults(confirmed, allowed) { save })
            assertTrue(e.writes().isEmpty(), "$problem")
        }
        refused(FaultProblem.NOT_ALLOWED, allowed = { false })
        var asked = 0
        refused(FaultProblem.NOT_ALLOWED, allowed = { asked++ == 0 }) // switched off meanwhile
        refused(FaultProblem.CODES_CHANGED, confirmed = setOf(maf))
        refused(FaultProblem.CODES_CHANGED, confirmed = emptySet()) { putMemory(0x0E1300, 0, 0); putMemory(0x0E1310, 0, 0) }
        refused(FaultProblem.NOT_SAVED, save = false)
        refused(FaultProblem.ECU_NO_ANSWER) { silentResponses = 99 }
        refused(FaultProblem.NOT_AT_REST) { putMemory(0x0E1000, 0x0B, 0xB8) } // 750 rpm
        refused(FaultProblem.NOT_AT_REST) { putMemory(0x0E1002, 1) }
        refused(FaultProblem.NOT_AT_REST) { putMemory(0x0E1002, 0xFF) }
        refused(FaultProblem.MOTION_UNKNOWN) { silentWhen = { it.size == 7 + 3 * 3 } }
    }

    @Test fun missingSpeedItemRefuses() {
        val c = catalogOf(SyntheticProductDefinition.bytes().decodeToString().replace("name=\"Vehicle Speed\"", "name=\"Something\""))
        val e = ecu()
        assertEquals(FaultClearResult.NotSent(FaultProblem.MOTION_UNKNOWN), session(e, c).clearFaults(shown, { true }) { true })
        assertTrue(e.rejected.isEmpty() && e.writes().isEmpty())
    }

    @Test fun withoutAConfirmationTheResultIsUnknownAndItIsNotSentAgain() {
        val silent = ecu().apply { silentWhen = { it[4] == 0xB8.toByte() } }
        assertEquals(FaultClearResult.Unknown, session(open(FakeOpenPortDevice(clock, silent))).clearFaults(shown, { true }) { true })
        assertEquals(1, silent.writes().size)

        // The adapter never confirms the transmission: it may have been sent.
        val e = ecu(); val d = FakeOpenPortDevice(clock, e); val s = session(open(d))
        var asked = 0
        assertEquals(FaultClearResult.Unknown, s.clearFaults(shown, { if (asked++ == 1) d.dropNextReplyFor.add("o"); true }) { true })
        assertEquals(1, e.writes().size)
    }

    @Test fun aRevokedLinkSendsNothing() {
        val auth = authorization(); val e = ecu(); val s = session(open(FakeOpenPortDevice(clock, e), auth))
        var asked = 0
        assertEquals(FaultClearResult.NotSent(FaultProblem.LINK_REFUSED), s.clearFaults(shown, { if (asked++ == 1) auth.revoke(); true }) { true })
        assertTrue(e.writes().isEmpty())
    }

    @Test fun thePermitWorksOnceAndNoOtherWayExists() {
        val e = ecu(); val t = open(FakeOpenPortDevice(clock, e)); val permit = FaultClearPermit()
        t.clearFaultMemory(permit)
        assertFailsWith<VehicleSafetyRefusedException> { t.clearFaultMemory(permit) }
        assertFailsWith<java.io.IOException> { t.write(frame, 100) } // the measurement path still refuses the same bytes
        assertEquals(1, e.writes().size)
        assertNotNull(SsmRequestAllowlist.check(frame))
        // An adapter that is not connected to a vehicle, and links without support, refuse.
        val bench = OpenPortSession(FakeOpenPortDevice(clock, ecu()), clock).openSsmTransport()
        assertFailsWith<VehicleSafetyRefusedException> { bench.clearFaultMemory(FaultClearPermit()) }
        assertFailsWith<VehicleSafetyRefusedException> { AllowlistedSsmTransport(ecu()).clearFaultMemory(FaultClearPermit()) }
    }

    @Test fun theSyntheticEcuForgetsItsCodesAndWithTheEngineRunningRefuses() {
        val memory = SyntheticFaultMemory()
        assertEquals(FaultClearResult.NotSent(FaultProblem.NOT_AT_REST),
            session(SyntheticSsmEcu(clock, faults = memory)).clearFaults(shown, { true }) { true })
        assertEquals(FaultClearResult.Accepted, session(SyntheticSsmEcu(clock, atRest = true, faults = memory)).clearFaults(shown, { true }) { true })
        assertEquals(FaultReadout(emptyList(), emptyList(), 1), assertIs<FaultReadResult.Read>(session(SyntheticSsmEcu(clock, faults = memory)).read()).readout)
    }
}
