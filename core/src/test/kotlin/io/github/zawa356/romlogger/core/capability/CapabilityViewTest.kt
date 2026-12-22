package io.github.zawa356.romlogger.core.capability

import io.github.zawa356.romlogger.core.capability.CapabilityAvailability.DEFINED
import io.github.zawa356.romlogger.core.capability.CapabilityAvailability.POSSIBLY_SUPPORTED
import io.github.zawa356.romlogger.core.capability.CapabilityAvailability.UNKNOWN
import io.github.zawa356.romlogger.core.capability.CapabilityAvailability.UNSUPPORTED
import io.github.zawa356.romlogger.core.capability.CapabilityAvailability.VERIFIED_READABLE
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Server is told about each product item. Synthetic definition and invented ROM IDs only. */
class CapabilityViewTest {
    private val rpm = StandardParameters.ENGINE_SPEED.parameterId
    private val speed = StandardParameters.VEHICLE_SPEED.parameterId
    private val knock = StandardParameters.KNOCK_CORRECTION.parameterId
    private val knownRom = SyntheticProductDefinition.ROM_ID_HEX
    private val here = "https://a.example|dev|veh"

    private fun catalog(edit: (String) -> String = { it }): ProductCatalog =
        (DefinitionCatalogStore(InMemoryDefinitionFiles(), SystemClock).import("d.xml",
            edit(SyntheticProductDefinition.bytes().decodeToString()).toByteArray()) as ImportResult.Imported).catalog

    private fun init(rom: String = knownRom, caps: ByteArray = ByteArray(96) { -1 }) =
        SsmInitResponse(byteArrayOf(1, 2, 3), rom.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), caps)

    private fun CapabilityView.of(id: String) = parameters.single { it.parameterId == id }.availability

    @Test fun definitionOnlyIsDefinedAndNeverReadable() {
        val v = CapabilityViews.of(catalog(), null)
        assertEquals(StandardParameters.ECU_ALL.map { it.parameterId }.toSet(), v.parameters.map { it.parameterId }.toSet())
        assertEquals(DEFINED, v.of(rpm))
        assertEquals(UNKNOWN, v.of(knock), "ECU-specific address is decided by the connected ECU")
        assertFalse(v.ecuConfirmed)
        assertNull(v.ecuIdentity)
        for (p in v.parameters) StandardParameters.byId(p.parameterId)!!.let { assertEquals(it.name to it.unit, p.name to p.unit) }
    }

    @Test fun anItemMissingFromTheDefinitionIsUnsupported() {
        assertEquals(UNSUPPORTED, CapabilityViews.of(catalog { it.replace("name=\"Engine Speed\"", "name=\"Other\"") }, null).of(rpm))
    }

    @Test fun connectedEcuDecidesSupportAndOnlyMeasuredReadsAreVerified() {
        val cat = catalog()
        val fp = cat.summary.fingerprint
        val o = EcuCapabilityObserver()
        o.beginRun(here)
        val caps = ByteArray(96) { -1 }.also { it[0] = (it[0].toInt() and 0xFD).toByte() } // vehicle speed bit clear
        o.onEcuIdentified("k1", init(caps = caps), fp, synthetic = false)
        val before = CapabilityViews.of(cat, o.current(here, fp))
        assertEquals(listOf(POSSIBLY_SUPPORTED, UNSUPPORTED, POSSIBLY_SUPPORTED), listOf(before.of(rpm), before.of(speed), before.of(knock)))
        o.onRead(rpm)
        val after = CapabilityViews.of(cat, o.current(here, fp))
        assertEquals(VERIFIED_READABLE, after.of(rpm))
        assertTrue(after.ecuConfirmed)
        assertFalse(after.toString().contains(knownRom), "the ROM ID never leaves the observer")
    }

    @Test fun ecuSpecificItemWithoutAnAddressForThisEcuIsUnsupported() {
        val cat = catalog()
        val o = EcuCapabilityObserver().apply { beginRun(here); onEcuIdentified("k2", init("0102030405"), cat.summary.fingerprint, false) }
        assertEquals(UNSUPPORTED, CapabilityViews.of(cat, o.current(here, cat.summary.fingerprint)).of(knock))
    }

    @Test fun syntheticEcuIsNeverEvidenceOfARealRead() {
        val cat = catalog()
        val fp = cat.summary.fingerprint
        val o = EcuCapabilityObserver().apply { beginRun(here); onEcuIdentified("k", init(), fp, synthetic = true, verifiedBefore = setOf(rpm)); onRead(rpm) }
        val v = CapabilityViews.of(cat, o.current(here, fp))
        assertTrue(v.parameters.none { it.availability == VERIFIED_READABLE })
        assertEquals("synthetic", v.ecuIdentity)
        assertTrue(v.parameters.single { it.parameterId == rpm }.evidence.contains("synthetic"))
    }

    @Test fun anotherEcuDefinitionOrRegistrationDropsTheEvidence() {
        val cat = catalog()
        val fp = cat.summary.fingerprint
        val o = EcuCapabilityObserver().apply { beginRun(here); onEcuIdentified("k1", init(), fp, false); onRead(rpm) }
        assertNull(o.current("https://a.example|dev2|veh2", fp), "read before the re-registration")
        assertNull(o.current(here, "other-definition"))
        val first = CapabilityViews.of(cat, o.current(here, fp))
        o.onEcuIdentified("k2", init(), fp, false)
        val second = CapabilityViews.of(cat, o.current(here, fp))
        assertEquals(POSSIBLY_SUPPORTED, second.of(rpm))
        assertNotEquals(first.ecuIdentity, second.ecuIdentity)
    }

    @Test fun reconnectingToTheSameEcuKeepsAndRestoresItsReads() {
        val cat = catalog()
        val fp = cat.summary.fingerprint
        val o = EcuCapabilityObserver().apply { beginRun(here); onEcuIdentified("k1", init(), fp, false); onRead(rpm) }
        o.onEcuIdentified("k1", init(), fp, false, verifiedBefore = setOf(speed))
        val v = CapabilityViews.of(cat, o.current(here, fp))
        assertEquals(listOf(VERIFIED_READABLE, VERIFIED_READABLE), listOf(v.of(rpm), v.of(speed)))
    }

    @Test fun aRunStartedUnregisteredIsNotAttributedToALaterRegistration() {
        val o = EcuCapabilityObserver().apply { beginRun(null); onEcuIdentified("k1", init(), "fp", false) }
        assertNull(o.current(here, "fp"))
    }
}
