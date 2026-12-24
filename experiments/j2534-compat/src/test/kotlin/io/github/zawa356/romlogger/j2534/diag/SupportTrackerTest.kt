package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scripted cycles (no I/O): the decision rules of [SupportTracker] in isolation. */
class SupportTrackerTest {
    private val a = obdKey(0x0C)
    private val b = obdKey(0x0D)
    private val c = obdKey(0x11)
    private val truth = mapOf(a to 1726.0, b to 60.0, c to 20.0)

    @Test fun `isolated silence becomes possibly unsupported only after N cycles and the minimum span`() {
        val t = SupportTracker()
        fun cycle(now: Long) = t.observe(listOf(value(a, 1726.0), value(b, 60.0), miss(c, MissingReason.TIMEOUT)), now)
        assertEquals(MissingReason.TIMEOUT, cycle(0).samples.reasonOf(c))
        assertEquals(MissingReason.TIMEOUT, cycle(100).samples.reasonOf(c))
        // Third cycle in a row, but only 200 ms: one short disturbance could explain it.
        assertEquals(MissingReason.TIMEOUT, cycle(200).samples.reasonOf(c))
        val r = cycle(2_000)
        assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, r.samples.reasonOf(c))
        assertEquals(SupportEvidence.NO_EVIDENCE, r.samples.of(c).reading.evidence)
        assertEquals(LinkState.UP, r.diagnostics.linkState)
        assertNoFabrication(r.samples, truth)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, t.evidenceOf(a.id))
    }

    @Test fun `silence of everything is a link matter, never per-parameter unsupported`() {
        val t = SupportTracker()
        fun cycle(now: Long) = t.observe(listOf(a, b, c).map { miss(it, MissingReason.TIMEOUT) }, now)
        val first = cycle(0)
        assertEquals(LinkState.UNKNOWN, first.diagnostics.linkState)
        assertTrue(first.samples.all { it.missingReasonOrNull == MissingReason.TIMEOUT })
        for (now in listOf(1_000L, 2_000L, 3_000L, 10_000L)) {
            val r = cycle(now)
            assertEquals(LinkState.DOWN, r.diagnostics.linkState)
            assertTrue(r.samples.all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
        }
        // The outage did not count as isolated silence: c needs three isolated cycles again.
        val after = t.observe(listOf(value(a, 1726.0), value(b, 60.0), miss(c, MissingReason.TIMEOUT)), 11_000)
        assertEquals(MissingReason.TIMEOUT, after.samples.reasonOf(c))
    }

    @Test fun `congestion - different parameters time out in different cycles and none is called unsupported`() {
        val t = SupportTracker()
        // Cycle 0: all answer. Then slow answers hit c, b, c, a+c (response slower than the poll period).
        t.observe(listOf(value(a, 1726.0), value(b, 60.0), value(c, 20.0)), 0)
        val silentPerCycle = listOf(setOf(c), setOf(b), setOf(c), setOf(a, c), setOf(c), setOf(c), setOf(c))
        silentPerCycle.forEachIndexed { i, silent ->
            val r = t.observe(listOf(a, b, c).map { if (it in silent) miss(it, MissingReason.TIMEOUT) else value(it, truth.getValue(it)) }, 1_000L * (i + 1))
            for (k in silent) {
                assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(k), "cycle ${i + 1}")
                // Known to exist: the earlier answer is kept as evidence, not as a value.
                assertEquals(SupportEvidence.OBSERVED_RESPONSE, r.samples.of(k).reading.evidence)
                assertNull(r.samples.of(k).valueOrNull)
            }
            assertNoFabrication(r.samples, truth)
        }
    }

    @Test fun `silence next to unusable frames is not counted (signal degradation)`() {
        val t = SupportTracker()
        repeat(6) { i ->
            val r = t.observe(listOf(value(a, 1726.0), miss(b, MissingReason.MALFORMED_FRAME), miss(c, MissingReason.TIMEOUT)), 1_000L * i)
            assertEquals(LinkState.DEGRADED, r.diagnostics.linkState)
            assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(c))
            assertEquals(MissingReason.MALFORMED_FRAME, r.samples.reasonOf(b))
        }
    }

    @Test fun `ECU statements are definitive and a later success upgrades the evidence`() {
        val t = SupportTracker()
        t.declare(c.id, supported = false)
        t.declare(b.id, supported = true)
        var r = t.observe(listOf(value(a, 1726.0), miss(b, MissingReason.TIMEOUT), miss(c, MissingReason.NOT_SUPPORTED_BY_ECU, SupportEvidence.ECU_DECLARED_UNSUPPORTED)), 0)
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, r.samples.reasonOf(c))
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, r.samples.of(c).reading.evidence)
        // Declared supported but silent: stays a timeout however often it repeats.
        repeat(5) { i -> r = t.observe(listOf(value(a, 1726.0), miss(b, MissingReason.TIMEOUT)), 1_000L * (i + 1)) }
        assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(b))
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, r.samples.of(b).reading.evidence)
        // A negative response that is not a support statement changes nothing about support.
        r = t.observe(listOf(value(a, 1726.0), miss(b, MissingReason.NEGATIVE_RESPONSE)), 7_000)
        assertEquals(MissingReason.NEGATIVE_RESPONSE, r.samples.reasonOf(b))
        // The ECU answers c after all (e.g. the bitmap was wrong): observed response wins.
        r = t.observe(listOf(value(a, 1726.0), value(c, 20.0)), 8_000)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, r.samples.of(c).reading.evidence)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, t.evidenceOf(c.id))
    }

    @Test fun `possibly unsupported is withdrawn by a success and no earlier value is ever returned`() {
        val t = SupportTracker(SupportTracker.Config(isolatedSilenceCycles = 2, isolatedSilenceMinSpanMs = 0))
        t.observe(listOf(value(a, 1726.0), miss(c, MissingReason.TIMEOUT)), 0)
        assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, t.observe(listOf(value(a, 1726.0), miss(c, MissingReason.TIMEOUT)), 1).samples.reasonOf(c))
        assertEquals(20.0, t.observe(listOf(value(a, 1726.0), value(c, 20.0)), 2).samples.of(c).valueOrNull)
        // Silent again: the tracker holds evidence, not the value 20.0.
        repeat(4) { i ->
            val r = t.observe(listOf(value(a, 1700.0 + i), miss(c, MissingReason.TIMEOUT)), 3L + i)
            assertNull(r.samples.of(c).valueOrNull)
            assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(c))
            assertEquals(1700.0 + i, r.samples.of(a).valueOrNull, "values pass through unchanged")
        }
        // Non-finite input is refused rather than passed on.
        assertEquals(MissingReason.DECODE_FAILED, t.observe(listOf(value(a, Double.NaN)), 10).samples.reasonOf(a))
    }

    @Test fun `link hint and link reasons override silence, reset forgets the session`() {
        val t = SupportTracker()
        val absent = t.observe(listOf(a, b).map { miss(it, MissingReason.TIMEOUT) }, 0, LinkState.ADAPTER_ABSENT)
        assertTrue(absent.samples.all { it.missingReasonOrNull == MissingReason.ADAPTER_ABSENT })
        // Link dropped mid-cycle: a was read, b reports the drop, c (silent) is attributed to the link.
        val drop = t.observe(listOf(value(a, 1726.0), miss(b, MissingReason.LINK_DOWN), miss(c, MissingReason.TIMEOUT)), 1)
        assertEquals(LinkState.DOWN, drop.diagnostics.linkState)
        assertEquals(MissingReason.LINK_DOWN, drop.samples.reasonOf(c))
        assertEquals(1726.0, drop.samples.of(a).valueOrNull)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, t.evidenceOf(a.id))
        t.reset()
        assertEquals(SupportEvidence.NO_EVIDENCE, t.evidenceOf(a.id))
    }

    @Test fun `summary carries counts and fixed texts only`() {
        val t = SupportTracker()
        val r = t.observe(
            listOf(value(a, 1726.0), miss(b, MissingReason.DECODE_FAILED, SupportEvidence.OBSERVED_RESPONSE), miss(c, MissingReason.TIMEOUT)),
            42,
        )
        val d = r.diagnostics
        assertEquals(42, d.capturedAtMs)
        assertTrue(d.synthetic)
        assertEquals(3, d.requested)
        assertEquals(1, d.values)
        assertEquals(2, d.missing)
        assertEquals(mapOf(MissingReason.TIMEOUT to 1, MissingReason.DECODE_FAILED to 1), d.missingByReason)
        assertEquals(2, d.evidence[SupportEvidence.OBSERVED_RESPONSE])
        assertEquals(3, d.explanations.size)
        val text = d.explanations.joinToString("\n")
        for (k in listOf(a, b, c)) assertFalse(text.contains(k.id) || text.contains(k.name), "no parameter identifiers in explanations")
        assertFalse(text.contains("1726"), "no values in explanations")
        // Every reason has an explanation text.
        assertEquals(MissingReason.values().toSet(), SupportTracker.REASON_TEXT.keys)
    }
}
