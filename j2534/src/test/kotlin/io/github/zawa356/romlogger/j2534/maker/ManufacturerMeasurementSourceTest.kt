package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Source → transport → ISO15765 backend → virtual bus → virtual unit, plus scripted attribution cases. */
class ManufacturerMeasurementSourceTest {
    private val def = SyntheticManufacturerVehicle.definition()
    private val bus = VirtualCanBus()
    private val engine = VirtualManufacturerEcu(bus, SyntheticManufacturerVehicle.engineRecords())
    private val gearbox = VirtualManufacturerEcu(bus, SyntheticManufacturerVehicle.gearboxRecords(), 0x18DA1EF1, 0x18DAF11E)
    private val backends = mutableListOf<VirtualCanBackend>()

    @After
    fun tearDown() {
        backends.forEach { it.close() }
        engine.close()
        gearbox.close()
    }

    private fun source(optIn: ReviewedAllowlist = def.optIn("test"), timeoutMs: Int = 200) =
        ManufacturerMeasurementSource(def, synthetic = true, optIn = optIn, responseTimeoutMs = timeoutMs) { ecu ->
            val backend = VirtualCanBackend(bus).also { it.open(); backends += it }
            val channel = backend.connect(J2534Protocol.ISO15765, if (ecu.extended) J2534ConnectFlags.CAN_29BIT_ID else 0, 500_000)
            assertEquals(J2534Status.STATUS_NOERROR, BackendChannelObd2Transport.installFilter(channel, ids = ecu.canIds()))
            BackendChannelObd2Transport(channel, ecu.canIds(), ManufacturerReadOnlyPolicy(def, optIn))
        }

    private fun key(name: String): ParameterKey = def.parameters.single { it.id == "mfr.synthetic.$name" }.key
    private fun ManufacturerMeasurementSource.one(name: String): MeasurementSample = poll(listOf(key(name)), 1).single()
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun hex(list: List<ByteArray>) = synchronized(list) { list.map { r -> r.joinToString("") { "%02X".format(it) } } }

    @Test
    fun readsAllItemsInTheOrderAsked() {
        val s = source()
        val expected = mapOf("atf" to 85.0, "gear" to 3.0, "coolant_temp" to 85.0, "knock" to -3.0, "rpm" to 2500.0, "boost" to 180.0, "oil_temp" to 90.0)
        val keys = expected.keys.map { key(it) }
        val samples = s.poll(keys + keys.first(), 42)
        assertEquals(keys + keys.first(), samples.map { it.key })
        (expected.values + 85.0).forEachIndexed { i, v -> assertEquals(v, samples[i].valueOrNull ?: Double.NaN, 1e-9, samples[i].key.id) }
        assertTrue(samples.all { it.synthetic && it.capturedAtMs == 42L && it.key.confidence == DefinitionConfidence.SYNTHETIC })
        // rpm and gear share one record; its length is open, so it is never combined with others.
        assertEquals(listOf("22400340024001", "224010", "2105"), hex(engine.requests))
        assertEquals(listOf("225001"), hex(gearbox.requests))
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, s.catalog()[key("rpm")])
    }

    @Test
    fun nothingIsSentWithoutOptIn() {
        val s = source(ReviewedAllowlist.NONE)
        assertTrue(s.poll(s.keys, 1).all { it.missingReasonOrNull == MissingReason.REFUSED_BY_POLICY })
        assertTrue(engine.requests.isEmpty() && gearbox.requests.isEmpty() && backends.isEmpty())
        val part = source(def.optIn("test", setOf("mfr.synthetic.boost")))
        assertEquals(listOf(180.0, null), part.poll(listOf(key("boost"), key("oil_temp")), 1).map { it.valueOrNull })
        assertEquals(listOf("224002"), hex(engine.requests))
    }

    @Test
    fun syntheticDefinitionCannotClaimAVehicle() {
        assertFailsWith<IllegalArgumentException> { ManufacturerMeasurementSource(def, synthetic = false) { null } }
    }

    @Test
    fun foreignKeyAndMissingTransport() {
        val s = ManufacturerMeasurementSource(def, synthetic = true, optIn = def.optIn("test")) { null }
        val foreign = key("boost").copy(id = "mfr.other.x")
        assertEquals(listOf(MissingReason.NOT_DEFINED, MissingReason.NOT_ATTEMPTED), s.poll(listOf(foreign, key("boost")), 1).map { it.missingReasonOrNull })
    }

    @Test
    fun negativeResponses() {
        val expected = mapOf(
            0x11 to (MissingReason.NOT_SUPPORTED_BY_ECU to 1), 0x12 to (MissingReason.NOT_SUPPORTED_BY_ECU to 1), 0x31 to (MissingReason.NOT_SUPPORTED_BY_ECU to 1),
            0x33 to (MissingReason.NEGATIVE_RESPONSE to 1), 0x7F to (MissingReason.NEGATIVE_RESPONSE to 1), 0x7E to (MissingReason.NEGATIVE_RESPONSE to 1),
            0x22 to (MissingReason.NEGATIVE_RESPONSE to 2), 0x21 to (MissingReason.NEGATIVE_RESPONSE to 2),
        )
        for ((nrc, want) in expected) {
            engine.requests.clear()
            engine.negativeOverrides = mapOf((0x22 to 0x4001) to nrc)
            val s = source()
            repeat(2) { assertEquals(want.first, s.one("oil_temp").missingReasonOrNull, "%02X".format(nrc)) }
            assertEquals(want.second, engine.requests.size, "requests for %02X".format(nrc))
            assertEquals(want.first == MissingReason.NOT_SUPPORTED_BY_ECU, s.catalog()[key("oil_temp")] == SupportEvidence.ECU_DECLARED_UNSUPPORTED)
            engine.negativeOverrides = emptyMap()
            s.resetSession()
            assertEquals(90.0, s.one("oil_temp").valueOrNull)
        }
        assertTrue(hex(engine.requests).all { it.startsWith("22") }, "never a session or security request")
    }

    @Test
    fun responsePendingExtendsTheWaitButNotForever() {
        engine.responsePendingCount = 2
        assertEquals(180.0, source().one("boost").valueOrNull)
        engine.responsePendingCount = 4
        assertEquals(MissingReason.TIMEOUT, source().one("boost").missingReasonOrNull)
    }

    @Test
    fun wrongLengthAndImplausibleValuesAreMissing() {
        for (delta in listOf(-1, 1)) {
            engine.lengthErrors = mapOf(0x4002 to delta)
            assertEquals(MissingReason.DECODE_FAILED, source().one("boost").missingReasonOrNull)
        }
        engine.lengthErrors = mapOf(0x4010 to -4) // 20 bytes: still enough
        assertEquals(2500.0, source().one("rpm").valueOrNull)
        engine.lengthErrors = mapOf(0x4010 to -5)
        assertEquals(MissingReason.DECODE_FAILED, source().one("rpm").missingReasonOrNull)
        engine.lengthErrors = emptyMap()
        engine.records = engine.records + ((0x22 to 0x4002) to b(0xFF, 0xFF))
        val s = source().one("boost")
        assertEquals(MissingReason.DECODE_FAILED, s.missingReasonOrNull)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, s.reading.evidence)
        assertNull(s.valueOrNull)
    }

    @Test
    fun wrongLengthInACombinedAnswerShiftsNothing() {
        val names = listOf("oil_temp", "boost", "knock")
        engine.lengthErrors = mapOf(0x4001 to 1)
        assertTrue(source().poll(names.map { key(it) }, 1).all { it.missingReasonOrNull == MissingReason.DECODE_FAILED })
        engine.lengthErrors = mapOf(0x4003 to -1)
        assertTrue(source().poll(names.map { key(it) }, 1).all { it.missingReasonOrNull == MissingReason.DECODE_FAILED })
    }

    @Test
    fun combinedRequestFallsBackToSingleOnes() {
        engine.maxIdentifiers = 1
        val s = source()
        repeat(2) { assertEquals(listOf(90.0, 180.0), s.poll(listOf(key("oil_temp"), key("boost")), 1).map { it.valueOrNull }) }
        assertEquals(listOf("2240014002", "224001", "224002", "224001", "224002"), hex(engine.requests))
    }

    @Test
    fun identifierLeftOutOfACombinedAnswerIsOnlyAHint() {
        engine.records = engine.records - (0x22 to 0x4002)
        val r = source().poll(listOf(key("oil_temp"), key("boost")), 1)
        assertEquals(90.0, r[0].valueOrNull)
        assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, r[1].missingReasonOrNull)
    }

    @Test
    fun sensorFlaggedAsNotFittedIsMissingWithReason() {
        val s = source()
        repeat(2) {
            val (fitted, absent) = s.poll(listOf(key("egt_1"), key("egt_2")), 1)
            assertEquals(410.0, fitted.valueOrNull)
            assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, absent.missingReasonOrNull)
            assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, absent.reading.evidence)
        }
        assertEquals(2, engine.requests.size)
        engine.lengthErrors = mapOf(0xF478 to -1)
        assertEquals(MissingReason.DECODE_FAILED, s.one("egt_2").missingReasonOrNull, "a wrong length is reported first")
    }

    @Test
    fun silenceIsATimeoutNotUnsupported() {
        engine.silent = true
        val s = source(timeoutMs = 60)
        assertEquals(MissingReason.TIMEOUT, s.one("boost").missingReasonOrNull)
        assertEquals(SupportEvidence.DEFINITION_ONLY, s.catalog()[key("boost")])
    }

    @Test
    fun answerForAnotherIdentifierIsNotUsed() {
        engine.echoInstead = 0x4002
        val r = source(timeoutMs = 60).poll(listOf(key("rpm"), key("coolant_temp")), 1)
        assertTrue(r.all { it.missingReasonOrNull == MissingReason.UNEXPECTED_RESPONSE }, "$r")
    }

    @Test
    fun lateAnswerOfAnotherIdentifierIsDropped() {
        engine.lateIdentifiers = setOf(0x4002)
        val s = source(timeoutMs = 80)
        assertEquals(MissingReason.TIMEOUT, s.one("boost").missingReasonOrNull)
        assertEquals(2500.0, s.one("rpm").valueOrNull) // the held 0x4002 answer arrives first
        engine.lateIdentifiers = emptySet()
        assertEquals(180.0, s.one("boost").valueOrNull)
    }

    // --- scripted: exact arrival order without timing --------------------------------------

    /** Every send selects the answers that the following receives return. */
    private class Scripted(private val script: List<List<ByteArray>>) : Obd2Transport {
        var sent = 0
        private var queue = ArrayDeque<ByteArray>()
        override fun send(request: ByteArray, functional: Boolean) {
            assertEquals(false, functional)
            queue = ArrayDeque(script.getOrElse(sent++) { emptyList() })
        }
        override fun receive(timeoutMs: Int): ByteArray? = queue.removeFirstOrNull()
    }

    private fun scripted(vararg script: List<ByteArray>, nanoTime: () -> Long = System::nanoTime) =
        Scripted(script.toList()).let { t -> t to ManufacturerMeasurementSource(def, synthetic = true, optIn = def.optIn("test"), nanoTime = nanoTime) { t } }

    @Test
    fun sameIdentifierAfterATimeoutIsAmbiguousOnce() {
        val (_, s) = scripted(emptyList(), listOf(b(0x62, 0x40, 0x02, 0x07, 0x08)), listOf(b(0x62, 0x40, 0x02, 0x07, 0x12)))
        assertEquals(MissingReason.TIMEOUT, s.one("boost").missingReasonOrNull)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, s.one("boost").missingReasonOrNull)
        assertEquals(181.0, s.one("boost").valueOrNull)
    }

    @Test
    fun negativeAfterATimeoutIsNotPinnedOnTheNextIdentifier() {
        val (t, s) = scripted(emptyList(), listOf(b(0x7F, 0x22, 0x31)), listOf(b(0x62, 0x40, 0x01, 130)))
        s.one("boost")
        val r = s.one("oil_temp")
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, r.missingReasonOrNull)
        assertEquals(SupportEvidence.DEFINITION_ONLY, s.catalog()[key("oil_temp")])
        assertEquals(90.0, s.one("oil_temp").valueOrNull, "still requested")
        assertEquals(3, t.sent)
    }

    @Test
    fun negativeOfTheOtherServiceIsNoAnswer() {
        val (_, s) = scripted(listOf(b(0x7F, 0x21, 0x31), b(0x62, 0x40, 0x02, 0x07, 0x08)))
        assertEquals(180.0, s.one("boost").valueOrNull)
    }

    @Test
    fun afterTheWindowAnAnswerCountsAgain() {
        var now = 0L
        val (_, s) = scripted(emptyList(), listOf(b(0x62, 0x40, 0x02, 0x07, 0x08)), nanoTime = { now })
        assertEquals(MissingReason.TIMEOUT, s.one("boost").missingReasonOrNull)
        now += 2_001_000_000L
        assertEquals(180.0, s.one("boost").valueOrNull)
    }

    @Test
    fun malformedFrames() {
        for (frame in listOf(b(), b(0x62), b(0x62, 0x40), b(0x7F, 0x22), b(0x7F, 0x22, 0x31, 0))) {
            assertEquals(MissingReason.MALFORMED_FRAME, scripted(listOf(frame)).second.one("boost").missingReasonOrNull, frame.size.toString())
        }
        assertEquals(MissingReason.DECODE_FAILED, scripted(listOf(b(0x62, 0x40, 0x02))).second.one("boost").missingReasonOrNull)
    }

    @Test
    fun transportFailures() {
        fun failing(status: Int) = ManufacturerMeasurementSource(def, synthetic = true, optIn = def.optIn("test")) {
            object : Obd2Transport {
                override fun send(request: ByteArray, functional: Boolean): Unit = throw Obd2TransportException(status, "x")
                override fun receive(timeoutMs: Int): ByteArray? = null
            }
        }
        assertEquals(MissingReason.REFUSED_BY_POLICY, failing(J2534Status.ERR_INVALID_MSG).one("boost").missingReasonOrNull)
        assertEquals(MissingReason.LINK_DOWN, failing(J2534Status.ERR_DEVICE_NOT_CONNECTED).one("boost").missingReasonOrNull)
    }
}
