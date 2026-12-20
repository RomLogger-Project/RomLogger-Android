package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class WireMapperTest {
    private fun obs(channel: ChannelKind = ChannelKind.ECU, prov: Provenance = Provenance.MEASURED,
                    elig: SyncEligibility = SyncEligibility.SENDABLE, values: List<ParamValue> = listOf(ParamValue("ecu.x", 1.5)),
                    segment: String? = uuid()) =
        StoredRecord(uuid(), uuid(), segment, 7, RecordKind.OBSERVATION, channel, prov, 1791799201234, uuid(), values,
            eligibility = elig)

    @Test fun ecuMeasuredAndSynthetic() {
        val m = WireMapper.toWire(obs()) as WireMapper.Mapping.Mapped
        assertEquals("observation", m.record.kind)
        assertEquals("ecu", m.record.sourceKind)
        assertEquals("2026-10-12T10:00:01.234Z", m.record.capturedAt)
        assertEquals(7L, m.record.sequence)
        val s = WireMapper.toWire(obs(prov = Provenance.SYNTHETIC)) as WireMapper.Mapping.Mapped
        assertEquals("synthetic", s.record.sourceKind)
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireRecord.serializer(), m.record)).jsonObject.keys
        assertEquals(FakeAgentServer.OBS_KEYS, keys)
    }

    @Test fun localOnlyIsNeverMapped() {
        // Pre-S2 GNSS/IMU records were stored LOCAL_ONLY; they are never reclassified or sent.
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(ChannelKind.GNSS, elig = SyncEligibility.LOCAL_ONLY)))
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(ChannelKind.IMU, elig = SyncEligibility.LOCAL_ONLY)))
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(elig = SyncEligibility.LOCAL_ONLY)))
    }

    private val gnssValues = listOf(ParamValue("gnss.latitude", 0.001), ParamValue("gnss.longitude", -0.002),
        ParamValue("gnss.speed", 12.5), ParamValue("gnss.bearing", 359.9))
    private val imuValues = listOf(ParamValue("imu.accel_z", 9.81), ParamValue("imu.gyro_x", -0.01))

    @Test fun deviceSensorSourceKinds() {
        val g = (WireMapper.toWire(obs(ChannelKind.GNSS, values = gnssValues)) as WireMapper.Mapping.Mapped).record
        assertEquals("device_sensor", g.sourceKind)
        assertEquals(gnssValues.map { it.parameterId }, g.values!!.map { it.parameterId })
        val i = (WireMapper.toWire(obs(ChannelKind.IMU, values = imuValues)) as WireMapper.Mapping.Mapped).record
        assertEquals("device_sensor", i.sourceKind)
        val gs = (WireMapper.toWire(obs(ChannelKind.GNSS, Provenance.SYNTHETIC, values = gnssValues)) as WireMapper.Mapping.Mapped).record
        assertEquals("synthetic", gs.sourceKind)
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireRecord.serializer(), g)).jsonObject.keys
        assertEquals(FakeAgentServer.OBS_KEYS, keys)
    }

    @Test fun sensorValuesOutsideTheServerContractAreQuarantinedLocally() {
        fun gnss(vararg v: Pair<String, Double>) = obs(ChannelKind.GNSS, values = v.map { ParamValue(it.first, it.second) })
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(gnss("gnss.latitude" to 91.0, "gnss.longitude" to 0.0)))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(gnss("gnss.bearing" to 360.0)))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(gnss("gnss.speed" to -0.1)))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(gnss("gnss.latitude" to 0.0))) // INCOMPLETE_POSITION
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(gnss("gnss.lat" to 0.0, "gnss.lon" to 0.0))) // pre-S2 IDs
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(ChannelKind.IMU, values = listOf(ParamValue("imu.acc_x", 1.0)))))
        // Boundaries the Server accepts.
        assertIs<WireMapper.Mapping.Mapped>(WireMapper.toWire(gnss("gnss.latitude" to -90.0, "gnss.longitude" to 180.0,
            "gnss.bearing" to 0.0, "gnss.bearing_accuracy" to 360.0, "gnss.altitude" to -50.0)))
        // Values without position are fine (missing lat AND lon).
        assertIs<WireMapper.Mapping.Mapped>(WireMapper.toWire(gnss("gnss.speed" to 0.0)))
    }

    @Test fun structurallyInvalidObservations() {
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(values = emptyList())))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(segment = null)))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(values = listOf(ParamValue("a", 1.0), ParamValue("a", 2.0)))))
    }

    @Test fun eventMapping() {
        val e = StoredRecord(uuid(), uuid(), null, 3, RecordKind.EVENT, ChannelKind.AGENT, Provenance.SYNTHETIC, 0, null,
            eventType = "logging_start", dataJson = """{"a":1}""", eligibility = SyncEligibility.SENDABLE)
        val m = (WireMapper.toWire(e) as WireMapper.Mapping.Mapped).record
        assertEquals("agent", m.sourceKind)
        assertNull(m.sequence)
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1))), m.data)
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireRecord.serializer(), m)).jsonObject.keys
        assertEquals(FakeAgentServer.EVENT_REQUIRED, keys)
        val noData = (WireMapper.toWire(e.copy(dataJson = null, kind = RecordKind.GAP)) as WireMapper.Mapping.Mapped).record
        assertEquals("gap", noData.kind)
        assertEquals(JsonObject(emptyMap()), noData.data)
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(e.copy(dataJson = "nope")))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(e.copy(eventType = null)))
    }

    @Test fun profileOnlyEcuParametersForEcuAndLegacyMixedRevisions() {
        val rev = ProfileRevision(uuid(), "p", 1, "fp", listOf(StandardParameters.ENGINE_SPEED, StandardParameters.GNSS_LAT,
            StandardParameters.ACC_X), 0)
        val req = WireMapper.toProfileRequest(rev, "d", "v")!!
        assertEquals(listOf("ecu.engine_speed"), req.parameters.map { it.parameterId })
        assertEquals("fp", req.loggerDefinitionFingerprint)
        assertNull(req.sensorKind)
        // ECU requests stay byte-compatible with pre-#68 Servers: no sensor_kind key at all.
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireProfileRevisionRequest.serializer(), req)).jsonObject.keys
        assertEquals(FakeAgentServer.PROFILE_REQUIRED, keys)
        assertNull(WireMapper.toProfileRequest(rev.copy(parameters = emptyList()), "d", "v"))
    }

    @Test fun singleSensorRevisionsCarrySensorKind() {
        val g = WireMapper.toProfileRequest(ProfileRevision(uuid(), "p", 1, "fp", StandardParameters.GNSS_ALL, 0), "d", "v")!!
        assertEquals("gnss", g.sensorKind)
        assertEquals(SensorWireContract.CATALOG.getValue(ChannelKind.GNSS).keys.toList(), g.parameters.map { it.parameterId })
        val i = WireMapper.toProfileRequest(ProfileRevision(uuid(), "p", 1, "fp", StandardParameters.IMU_ALL, 0), "d", "v")!!
        assertEquals("imu", i.sensorKind)
        val json = Json.parseToJsonElement(WireJson.batch.encodeToString(WireProfileRevisionRequest.serializer(), i)).jsonObject
        assertEquals(JsonPrimitive("imu"), json["sensor_kind"])
    }

    @Test fun standardParametersMatchTheServerCatalogExactly() {
        for ((channel, all) in listOf(ChannelKind.GNSS to StandardParameters.GNSS_ALL, ChannelKind.IMU to StandardParameters.IMU_ALL)) {
            val catalog = SensorWireContract.CATALOG.getValue(channel)
            assertEquals(catalog.keys, all.map { it.parameterId }.toSet(), "$channel IDs")
            all.forEach { assertNull(SensorWireContract.definitionProblem(channel, it.parameterId, it.unit), it.parameterId) }
        }
        StandardParameters.ECU_ALL.forEach { assertNull(SensorWireContract.definitionProblem(ChannelKind.ECU, it.parameterId, it.unit)) }
        assertEquals("SENSOR_UNIT_MISMATCH imu.accel_x", SensorWireContract.definitionProblem(ChannelKind.IMU, "imu.accel_x", "m/s2"))
        assertEquals("RESERVED_PARAMETER_ID gnss.speed", SensorWireContract.definitionProblem(ChannelKind.ECU, "gnss.speed", "m/s"))
    }
}
