package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MockSourcesTest {
    private fun collect(factory: (Ticker) -> MockSourceBase, ids: List<String>, hz: Double, durationMs: Long): List<RawObservation> {
        val ticker = ManualTicker(0)
        val src = factory(ticker)
        val out = ArrayList<RawObservation>()
        src.start(AcquisitionRequest(ids, hz)) { o -> out += o }
        ticker.advanceTo(durationMs)
        src.stop()
        return out
    }

    @Test fun mocksAreSyntheticAndChannelled() {
        val t = ManualTicker()
        listOf(MockEcuSource(t) to ChannelKind.ECU, MockGnssSource(t) to ChannelKind.GNSS, MockImuSource(t) to ChannelKind.IMU)
            .forEach { (s, ch) ->
                assertEquals(Provenance.SYNTHETIC, s.provenance)
                assertEquals(ch, s.channel)
                assertEquals(SourceStatus.IDLE, s.state.value.status)
            }
    }

    @Test fun deterministicForSameSeed() {
        val ids = SP.ECU_ALL.map { it.parameterId }
        val a = collect({ MockEcuSource(it, 42L) }, ids, 10.0, 1_000)
        val b = collect({ MockEcuSource(it, 42L) }, ids, 10.0, 1_000)
        assertEquals(11, a.size)
        assertEquals(a, b)
        assertTrue(a.all { o -> o.values.size == ids.size && o.provenance == Provenance.SYNTHETIC && o.channel == ChannelKind.ECU })
        val rpm = a.map { o -> o.values.first { it.parameterId == SP.ENGINE_SPEED.parameterId }.value }
        assertTrue(rpm.all { it in 500.0..7000.0 })
    }

    @Test fun gnssStaysAroundNullIsland() {
        val obs = collect({ MockGnssSource(it) }, SP.GNSS_ALL.map { it.parameterId }, 1.0, 120_000)
        assertEquals(121, obs.size)
        obs.forEach { o ->
            val lat = o.values.first { it.parameterId == SP.GNSS_LAT.parameterId }.value
            val lon = o.values.first { it.parameterId == SP.GNSS_LON.parameterId }.value
            assertTrue(abs(lat) < 0.01 && abs(lon) < 0.01, "lat=$lat lon=$lon")
            val b = o.values.first { it.parameterId == SP.GNSS_BEARING.parameterId }.value
            assertTrue(b >= 0.0 && b < 360.0)
        }
    }

    @Test fun imuHasGravityOnZ() {
        val obs = collect({ MockImuSource(it) }, SP.IMU_ALL.map { it.parameterId }, 20.0, 1_000)
        assertEquals(21, obs.size)
        assertTrue(obs.all { o -> abs(o.values.first { it.parameterId == SP.ACC_Z.parameterId }.value - 9.81) < 0.5 })
    }

    @Test fun faultInjectionReportsMissingWithoutSubstitutes() {
        val ticker = ManualTicker()
        val src = MockEcuSource(ticker)
        val out = ArrayList<RawObservation>()
        val ids = listOf(SP.ENGINE_SPEED.parameterId, SP.BOOST.parameterId, "ecu.unknown_param")
        src.start(AcquisitionRequest(ids, 10.0)) { out += it }
        src.faultMissing = setOf(SP.BOOST.parameterId)
        ticker.advanceTo(0)
        val o = out.single()
        assertEquals(listOf(SP.ENGINE_SPEED.parameterId), o.values.map { it.parameterId })
        assertEquals(mapOf(SP.BOOST.parameterId to "fault_injected", "ecu.unknown_param" to "not_supported_by_mock"),
            o.missing.associate { it.parameterId to it.reason })

        src.faultSilent = true
        ticker.advanceTo(500)
        assertEquals(1, out.size)
        src.faultSilent = false
        src.injectState(SourceStatus.UNAVAILABLE, "injected")
        ticker.advanceTo(1_000)
        assertEquals(1, out.size)
        assertEquals(SourceStatus.UNAVAILABLE, src.state.value.status)
        src.injectState(SourceStatus.RUNNING)
        ticker.advanceTo(1_100)
        assertTrue(out.size > 1)
        src.stop()
        val n = out.size
        ticker.advanceTo(5_000)
        assertEquals(n, out.size)
        assertEquals(SourceStatus.IDLE, src.state.value.status)
    }
}
