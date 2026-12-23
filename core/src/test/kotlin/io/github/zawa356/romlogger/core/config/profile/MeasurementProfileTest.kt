package io.github.zawa356.romlogger.core.config.profile

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.IdGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MeasurementProfileTest {
    private val validator = MeasurementProfileValidator()
    private val base = BuiltInProfiles.byId("standard")!!
    private val defFp = "a".repeat(64)

    private fun counterIds(): IdGenerator { var n = 0; return IdGenerator { "00000000-0000-4000-8000-%012d".format(++n) } }
    private val fixedClock = Clock { 1_000L }

    @Test fun builtInsAreValidAndDistinct() {
        assertEquals(setOf("standard", "engine", "driving", "logger"), BuiltInProfiles.IDS)
        for (p in BuiltInProfiles.ALL) {
            assertTrue(validator.validate(p).isValid, "${p.profileId}: ${validator.validate(p).issues}")
            assertTrue(p.ecuParameters.all { StandardParameters.byId(it)?.channel == ChannelKind.ECU })
        }
    }

    @Test fun jsonRoundTripAndStrictDecode() {
        val text = MeasurementProfileJson.encode(base)
        assertTrue(text.contains("\"profile_id\":\"standard\""))
        assertEquals(base, MeasurementProfileJson.decode(text))
        assertFailsWith<IllegalArgumentException> { MeasurementProfileJson.decode(text.replace("\"version\"", "\"verzion\"")) }
        assertFailsWith<IllegalArgumentException> { MeasurementProfileJson.decode("{") }
        assertFailsWith<IllegalArgumentException> { MeasurementProfileJson.decode(" ".repeat(70_000)) }
    }

    @Test fun validatorReportsReasons() {
        val bad = base.copy(
            schemaVersion = 2, profileId = "Bad ID", version = 0, name = "",
            ecuParameters = listOf("ecu.boost", "ecu.boost", "ecu.nope", "gnss.latitude"),
            ecuTargetHz = 50.0, gnssHz = 0.1, imuHz = 500.0,
        )
        val codes = validator.validate(bad).codes()
        for (c in listOf(MeasurementProfileValidator.UNSUPPORTED_SCHEMA, MeasurementProfileValidator.INVALID_ID,
                MeasurementProfileValidator.INVALID_VERSION, MeasurementProfileValidator.INVALID_NAME,
                MeasurementProfileValidator.DUPLICATE_PARAMETER, MeasurementProfileValidator.UNKNOWN_PARAMETER,
                MeasurementProfileValidator.NOT_ECU_PARAMETER, MeasurementProfileValidator.RATE_OUT_OF_RANGE)) {
            assertTrue(c in codes, "$c missing from $codes")
        }
        assertEquals(3, codes.count { it == MeasurementProfileValidator.RATE_OUT_OF_RANGE })
    }

    @Test fun kLineParameterLimit() {
        val tooMany = base.copy(ecuParameters = (1..65).map { "p$it" })
        val catalogAll = object : io.github.zawa356.romlogger.core.definitions.ParameterCatalog {
            override fun find(parameterId: String) =
                io.github.zawa356.romlogger.core.model.ParameterDef(parameterId, parameterId, "", ChannelKind.ECU)
        }
        val v = MeasurementProfileValidator(catalogAll)
        assertEquals(listOf(MeasurementProfileValidator.TOO_MANY_ECU_PARAMETERS), v.validate(tooMany).codes())
        assertTrue(v.validate(tooMany.copy(ecuParameters = tooMany.ecuParameters.take(64))).isValid)
    }

    @Test fun noFixedEcuRateIsValid() {
        assertTrue(validator.validate(base.copy(ecuTargetHz = AcquisitionRequest.FASTEST)).isValid)
        assertFalse(validator.validate(base.copy(ecuTargetHz = 0.05)).isValid)
    }

    @Test fun disabledChannelRatesAreNotRangeChecked() {
        val p = base.copy(imuEnabled = false, imuHz = 500.0, gnssEnabled = false, gnssHz = 50.0)
        assertTrue(validator.validate(p).isValid)
        assertFalse(validator.validate(p.copy(imuHz = Double.NaN)).isValid)
        val empty = p.copy(ecuParameters = emptyList(), ecuTargetHz = -1.0)
        assertEquals(listOf(MeasurementProfileValidator.EMPTY_PROFILE, MeasurementProfileValidator.RATE_OUT_OF_RANGE).sorted(),
            validator.validate(empty).codes().sorted())
    }

    @Test fun validatesAgainstLoggerDefinitionCatalog() {
        val def = LoggerDefinitionParser().parse(javaClass.getResourceAsStream("/definitions/synthetic_logger_definition.xml")!!)
        val v = MeasurementProfileValidator(def.catalog("SSM"))
        assertTrue(v.validate(base.copy(ecuParameters = listOf("T1", "T2", "E1"))).isValid)
        assertEquals(listOf(MeasurementProfileValidator.UNKNOWN_PARAMETER), v.validate(base).codes().distinct())
        val f = ProfileRevisionFactory(counterIds(), fixedClock, def.catalog("SSM"))
        val rev = f.create(base.copy(ecuParameters = listOf("T1", "T2")), def.fingerprint)
        assertEquals(listOf("T1", "T2"), rev.parameters.take(2).map { it.parameterId })
        assertEquals("rpm", rev.parameters[0].unit)
    }

    @Test fun revisionContainsEcuThenEnabledSensorParameters() {
        val f = ProfileRevisionFactory(counterIds(), fixedClock)
        val rev = f.create(base, defFp)
        assertEquals("00000000-0000-4000-8000-000000000001", rev.profileRevisionId)
        assertEquals("standard", rev.profileId)
        assertEquals(1, rev.profileVersion)
        assertEquals(1_000L, rev.createdAtMs)
        assertEquals(base.ecuParameters + StandardParameters.GNSS_ALL.map { it.parameterId } + StandardParameters.IMU_ALL.map { it.parameterId },
            rev.parameters.map { it.parameterId })
        val engine = f.create(BuiltInProfiles.byId("engine")!!, defFp)
        assertTrue(engine.parameters.none { it.channel == ChannelKind.IMU })
        assertFailsWith<InvalidProfileException> { f.create(base.copy(ecuParameters = listOf("ecu.nope")), defFp) }
    }

    @Test fun revisionIdOnlyChangesWithContent() {
        val f = ProfileRevisionFactory(counterIds(), fixedClock)
        val r1 = f.create(base, defFp)
        assertEquals(64, r1.fingerprint.length)
        assertEquals(f.contentHash(base, defFp), r1.fingerprint)
        assertSame(r1, f.createOrReuse(base, defFp, r1))
        assertSame(r1, f.createOrReuse(MeasurementProfileJson.decode(MeasurementProfileJson.encode(base)), defFp, r1))

        val r2 = f.createOrReuse(base.copy(ecuTargetHz = 4.0), defFp, r1)
        assertNotEquals(r1.profileRevisionId, r2.profileRevisionId)
        assertNotEquals(r1.fingerprint, r2.fingerprint)
        val r3 = f.createOrReuse(base, "b".repeat(64), r1)
        assertNotEquals(r1.profileRevisionId, r3.profileRevisionId, "definition change -> new revision")
        val reordered = base.copy(ecuParameters = base.ecuParameters.reversed())
        assertNotEquals(f.contentHash(base, defFp), f.contentHash(reordered, defFp))
        // Rate of a disabled channel is not content.
        val noImu = base.copy(imuEnabled = false)
        assertEquals(f.contentHash(noImu, defFp), f.contentHash(noImu.copy(imuHz = 33.0), defFp))
    }

    @Test fun repositoryProtectsBuiltInsAndRejectsInvalid() {
        val repo = InMemoryProfileRepository()
        assertEquals(4, repo.list().size)
        assertTrue(repo.isBuiltIn("standard"))

        val builtInEdit = repo.save(base.copy(ecuTargetHz = 2.0))
        assertIs<ProfileSaveResult.Rejected>(builtInEdit)
        assertTrue(InMemoryProfileRepository.BUILT_IN_READ_ONLY in builtInEdit.result.codes())
        assertFalse(repo.delete("standard"))

        val mine = base.copy(profileId = "my-track", name = "My Track")
        assertIs<ProfileSaveResult.Saved>(repo.save(mine))
        assertEquals(mine, repo.get("my-track"))
        assertIs<ProfileSaveResult.Saved>(repo.save(mine), "identical re-save is idempotent")
        val sameVersionChange = repo.save(mine.copy(ecuTargetHz = 3.0))
        assertIs<ProfileSaveResult.Rejected>(sameVersionChange)
        assertTrue(InMemoryProfileRepository.VERSION_NOT_INCREASED in sameVersionChange.result.codes())
        assertIs<ProfileSaveResult.Saved>(repo.save(mine.copy(ecuTargetHz = 3.0, version = 2)))

        assertIs<ProfileSaveResult.Rejected>(repo.save(mine.copy(profileId = "x", ecuParameters = listOf("ecu.nope"))))
        assertEquals(null, repo.get("x"))
        assertEquals(5, repo.list().size)
        assertTrue(repo.delete("my-track"))
        assertEquals(4, repo.list().size)
    }
}
