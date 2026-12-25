package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.e2e.LiveAdmin.Companion.s
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionHost
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionState
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionSync
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Definition delivery against a disposable REAL Server (live-server-up.sh): registered with the Server's
 * CLI (contract §4.2), taken with the product's own [ServerDefinitionSync]. Self-made definitions only.
 * Skipped without a live Server or when that Server has no definition delivery.
 */
class LiveDefinitionDeliveryE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val temp = mutableListOf<File>()
    private val dbs = mutableListOf<JdbcSqlDriver>()

    @AfterTest fun cleanup() { dbs.forEach { it.close() }; temp.forEach { it.delete() } }

    private fun temp(suffix: String) = File.createTempFile("live-def", suffix).also { temp += it }

    /** The distributed form: inline DTD, CRLF, about 2 MiB. */
    private fun xml(version: String) = ("""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE logger [
<!ELEMENT logger ANY>
]>
<logger version="$version"><protocols><protocol id="SSM"><parameters>
<parameter id="A1" name="Engine Speed"><address length="2">0x000010</address><conversions><conversion units="rpm" expr="x/4" storagetype="uint16"/></conversions></parameter>
</parameters></protocol></protocols></logger>
""" + "<!-- 合成データ -->\n".repeat(80_000)).replace("\n", "\r\n").toByteArray()

    private fun scope(d: LiveAdmin.Device) = ConnectionScope(url!!, d.token, d.deviceId, d.vehicleId, ConnectionScopes.originOf(url))

    private inner class Phone(device: LiveAdmin.Device) {
        val files = InMemoryDefinitionFiles()
        val store = DefinitionCatalogStore(files, SystemClock)
        val sync = ServerDefinitionSync(JdbcSqlDriver(temp(".db").path).also { dbs += it }, { scope(device) }, OkHttpAgentApi.factory(),
            object : ServerDefinitionHost {
                override fun idle() = true
                override fun activeFingerprint() = store.active()?.summary?.fingerprint
                override fun import(fileLabel: String, bytes: ByteArray, wanted: () -> Boolean) = store.import(fileLabel, bytes)
            }, "live-test", SystemClock)
        val active get() = store.active()?.summary?.fingerprint
        fun check(): ServerDefinitionState { sync.runOnce(force = true); return sync.status.value.state }
    }

    @Test fun registeredOnceTakenByEveryPairedDeviceOfThatVehicleOnly() {
        assumeTrue("no live Server", url != null && adminCmd != null)
        val admin = LiveAdmin(adminCmd!!, url!!)
        val device = admin.newDevice("Synthetic definition vehicle")
        val phone = Phone(device)
        val first = phone.check()
        assumeTrue("Server without definition delivery", first != ServerDefinitionState.UNSUPPORTED_BY_SERVER)
        assertEquals(ServerDefinitionState.NOT_REGISTERED, first)

        fun register(bytes: ByteArray) = admin.json("product_v1.logger_definition", "register", "--vehicle-id", device.vehicleId,
            "--file", temp(".xml").apply { writeBytes(bytes) }.path, "--label", "synthetic.xml")
        val a = xml("a"); val b = xml("b")
        val shaA = LoggerDefinitionParser.sha256Hex(a); val shaB = LoggerDefinitionParser.sha256Hex(b)

        assertEquals(shaA, register(a).s("sha256"))
        assertEquals(ServerDefinitionState.UP_TO_DATE, phone.check())
        assertContentEquals(a, phone.files.read(DefinitionCatalogStore.xmlName(shaA)))
        assertEquals("synthetic.xml", phone.store.active()!!.summary.fileLabel)
        assertEquals("already_registered", register(a).s("status"))

        register(b)
        assertEquals(ServerDefinitionState.UP_TO_DATE, phone.check())
        assertEquals(shaB, phone.active)
        val api = OkHttpAgentApi.factory().create(scope(device))
        val old = assertIs<ApiResult.HttpError>(api.downloadDefinition(shaA, a.size.toLong()) { false })
        assertEquals(404 to "DEFINITION_NOT_FOUND", old.httpStatus to old.error?.error?.code)

        // Paired again: no new registration needed. Another vehicle sees nothing.
        val replacement = Phone(admin.newDevice("Synthetic definition vehicle", device.vehicleId))
        assertEquals(ServerDefinitionState.UP_TO_DATE, replacement.check())
        assertEquals(shaB, replacement.active)
        val stranger = admin.newDevice("Another synthetic vehicle")
        assertEquals(ServerDefinitionState.NOT_REGISTERED, Phone(stranger).check())
        val foreign = assertIs<ApiResult.HttpError>(
            OkHttpAgentApi.factory().create(scope(stranger)).downloadDefinition(shaB, b.size.toLong()) { false })
        assertEquals(404, foreign.httpStatus)

        admin.run("product_v1.logger_definition", "remove", "--vehicle-id", device.vehicleId, "--confirm-sha256", shaB)
        assertEquals(ServerDefinitionState.NOT_REGISTERED, phone.check())
        assertEquals(shaB, phone.active)

        admin.revoke(device.deviceId)
        assertEquals(ServerDefinitionState.NOT_AUTHORIZED, phone.check())
        assertEquals(shaB, phone.active)
    }
}
