package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.product.KLineCapacity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S13: the rules that decide about going back, without any link. */
class SwitchQualityTest {
    private var nowMs = 0L

    /** [cycles] cycles every [periodMs], [ok] values and [failed] unanswered items each. */
    private fun measure(requestedHz: Double, periodMs: Long, cycles: Int, ok: Int = 4, failed: Int = 0): LinkQuality? {
        val m = EcuLinkQualityMeter(requestedHz) { nowMs * 1_000_000 }
        repeat(cycles) {
            nowMs += periodMs
            m.onObservation(RawObservation(ChannelKind.ECU, Provenance.SYNTHETIC, nowMs, List(ok) { i -> ParamValue("p$i", 1.0) },
                List(failed) { i -> MissingValue("f$i", SsmMissingReasons.NO_RESPONSE) }))
        }
        return m.summary()
    }

    @Test fun judgesAgainstTheOwnRequestedRate() {
        val before = measure(5.0, 200, 40)
        assertTrue(SwitchQualityRule.isNormal(before))
        assertNull(SwitchQualityRule.degradation(before, measure(1.0, 1_000, 5)), "slower as requested")
        assertNull(SwitchQualityRule.degradation(before, measure(5.0, 300, 20)), "somewhat slower is not clear")
        assertEquals(SwitchQualityRule.RATE, SwitchQualityRule.degradation(before, measure(5.0, 500, 12)))
        assertEquals(SwitchQualityRule.READ_FAILURES, SwitchQualityRule.degradation(before, measure(5.0, 200, 20, ok = 2, failed = 2)))
    }

    /** A plan without a rate: the switch is judged against what single reads achieve, not skipped. */
    @Test fun aPlanWithoutARateIsJudgedToo() {
        val ids = List(4) { "p$it" }
        val b = SsmDefinitionBinding(ids.associateWith { SsmParameterAddress.contiguous(it, 0x10, 1) { 0.0 } }, emptyMap())
        val hz = KLineCapacity.expectedHz(b, ids, AcquisitionRequest.FASTEST)
        assertNotNull(EcuLinkQualityMeter.window(hz))
        val before = measure(hz, 40, 200)
        assertEquals(SwitchQualityRule.READ_FAILURES, SwitchQualityRule.degradation(before, measure(hz, 100, 60, ok = 1, failed = 3)))
        assertNull(SwitchQualityRule.degradation(before, measure(hz, 60, 80)))
        assertFailsWith<IllegalArgumentException> { EcuLinkQualityMeter(AcquisitionRequest.FASTEST) }
    }

    @Test fun decidesNothingWithoutANormalMeasurementBefore() {
        val bad = measure(5.0, 1_000, 10)
        assertNull(SwitchQualityRule.degradation(null, bad))
        assertNull(SwitchQualityRule.degradation(measure(5.0, 200, 5), bad), "too short to know")
        assertNull(SwitchQualityRule.degradation(measure(5.0, 400, 20), bad), "was not normal before")
        assertNull(EcuLinkQualityMeter.window(0.2), "too slow to judge in time")
    }

    @Test fun returnsOnlyWhenEverythingIsConfirmed() {
        fun r(f: String, open: Boolean = true, usb: Boolean = true, auth: Boolean = true) = SwitchRestoreRule.refusal(f, open, usb, auth)
        assertNull(r(EcuReadinessReasons.INIT_FAILED))
        assertNull(r(SwitchQualityRule.RATE))
        for (f in listOf(EcuReadinessReasons.STOPPED, EcuReadinessReasons.LINK_REFUSED, EcuReadinessReasons.NOT_PERSISTED)) assertNotNull(r(f), f)
        assertNotNull(r(EcuReadinessReasons.NO_VALUE, open = false))
        assertNotNull(r(EcuReadinessReasons.NO_VALUE, usb = false))
        assertNotNull(r(EcuReadinessReasons.NO_VALUE, auth = false))
    }

    @Test fun oneReturnPerSwitchThatTookTheLinkOver() {
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore(DailyVehicleLimits.SAFETY_ACK_VERSION)), ManualClock()) { "r" }
        val a = (access.authorizeRun(RunStartTrigger.MANUAL, false) as DailyVehicleAccess.Result.Authorized).authorization
        assertNull(a.claimInitial(a.newGeneration()))
        assertNull(a.grantRestore(), "no switch happened")
        assertNotNull(a.claimSwitch(a.grantSwitch()!!, a.newGeneration()), "old link was not reading")
        assertNull(a.grantRestore(), "so there is no normal state to go back to")
        fun switch() = assertNull(a.claimSwitch(a.grantSwitch()!!.also { it.confirmPreviousLinkHealthy() }, a.newGeneration()))
        switch()
        val back = assertNotNull(a.grantRestore())
        assertNull(a.grantRestore(), "once")
        assertNull(a.claimSwitch(back, a.newGeneration()))
        assertNull(a.grantRestore(), "a restored link grants no further return")
        switch()
        a.revoke()
        assertNull(a.grantRestore(), "stopped")
    }
}
