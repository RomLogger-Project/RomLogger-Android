package io.github.zawa356.romlogger.core.enrollment

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.sync.SyncTestFixture
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Re-enrollment to another device/vehicle must not re-attribute or send records of runs
 * recorded under the previous assignment (they stay PENDING locally). Synthetic data only.
 */
class EnrollmentAttributionTest {
    private val fx = SyncTestFixture()
    private val newServer = FakeAgentServer()
    private val settings = EnrollmentControllerTest.MemSettings()
    private val tokens = EnrollmentControllerTest.LoggingTokens()
    private val creds = ScopedCredentials(settings, tokens)

    @AfterTest fun close() { fx.close(); newServer.close() }

    @Test fun oldRunsStayLocalAfterEnrollingAnotherAssignment() {
        creds.saveSettings(AppSettings(serverBaseUrl = fx.server.baseUrl, deviceId = fx.server.deviceId, vehicleId = fx.server.vehicleId))
        creds.saveToken(fx.server.token)
        val oldRun = fx.newRun()
        val oldIds = fx.addEcu(oldRun, 5).map { it.recordId }

        // Enrollment result (the Server issues a new device for the new vehicle).
        creds.applyEnrollment(newServer.baseUrl, newServer.deviceId, newServer.vehicleId, "合成車両B", newServer.token)
        val newRun = fx.newRun(deviceId = newServer.deviceId, vehicleId = newServer.vehicleId)
        val newIds = fx.addEcu(newRun, 3).map { it.recordId }

        val engine = io.github.zawa356.romlogger.core.sync.SyncEngine(fx.spool, OkHttpAgentApi.factory(), creds::current, fx.clock, UuidGenerator)
        fx.drain(engine)

        assertEquals(newIds.toSet(), newServer.sentRecordIds().toSet())
        assertTrue(fx.server.sentRecordIds().isEmpty())
        assertEquals(fx.server.deviceId, fx.spool.run(oldRun.runId)!!.deviceId)
        assertEquals(oldIds.size.toLong(), fx.spool.stats().pendingRecords)
    }
}
