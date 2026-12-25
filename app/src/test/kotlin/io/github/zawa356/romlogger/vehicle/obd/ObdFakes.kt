package io.github.zawa356.romlogger.vehicle.obd

import io.github.zawa356.romlogger.bluetooth.BtDevice
import io.github.zawa356.romlogger.bluetooth.BtLinkKind
import io.github.zawa356.romlogger.bluetooth.BtProblem
import io.github.zawa356.romlogger.bluetooth.ObdBluetooth
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.product.MakerSet
import io.github.zawa356.romlogger.j2534.product.ObdCatalog
import io.github.zawa356.romlogger.j2534.product.ObdItem
import io.github.zawa356.romlogger.j2534.product.ObdSession
import io.github.zawa356.romlogger.j2534.product.ObdSessionFactory
import io.github.zawa356.romlogger.j2534.product.ObdValue
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.concurrent.CountDownLatch

const val RPM = "ecu.engine_speed"
const val COOLANT = "ecu.coolant_temp"
const val IAM = "ecu.iam"
const val MAKER_ITEM = "ecu.mfr_test"

/** Invented items and values; no vehicle data. */
class FakeObdCatalog(override val makerSetId: String? = null) : ObdCatalog {
    override val items = listOf(
        ObdItem(RPM, "Engine Speed", "rpm", DefinitionConfidence.STANDARD, true),
        ObdItem(COOLANT, "Coolant", "°C", DefinitionConfidence.STANDARD, true),
        ObdItem(IAM, "IAM", "", DefinitionConfidence.STANDARD, false),
    ) + listOfNotNull(ObdItem(MAKER_ITEM, "Test（推定）", "V", DefinitionConfidence.PREDICTED, true).takeIf { makerSetId != null })
    override val vocabulary = object : ParameterCatalog {
        override fun find(parameterId: String) = items.firstOrNull { it.parameterId == parameterId }?.let { ParameterDef(it.parameterId, it.name, it.unit, ChannelKind.ECU) }
    }
    override val fingerprint = "f0" + (makerSetId ?: "generic")
}

class FakeObdSession(private val reader: (String) -> ObdValue = { ObdValue(it, 1.0, null) }) : ObdSession {
    override val info = "ELM327 v2.2 / CAN"
    @Volatile override var alive = true
    override var endReason: String? = null
    @Volatile var closed = 0
    override fun read(parameterIds: List<String>): List<ObdValue> {
        if (blockRead) { ended.await(); return parameterIds.map { ObdValue(it, null, "ecu_no_response") } }
        return parameterIds.map(reader)
    }
    /** Reads block until [close], like a request the ECU does not answer. */
    @Volatile var blockRead = false
    var onClose: () -> Unit = {}
    private val ended = CountDownLatch(1)
    override fun close() { onClose(); closed++; ended.countDown() }
}

class FakeObdBluetooth(@Volatile var trouble: BtProblem? = null, @Volatile var bonded: List<BtDevice> = emptyList()) : ObdBluetooth {
    val opened = java.util.concurrent.CopyOnWriteArrayList<BtLinkKind>()
    @Volatile var blockOpen = false
    @Volatile var failOpen = false
    @Volatile var link: () -> ByteStreamLink = { FakeLink() }
    val opening = CountDownLatch(1)
    @Volatile var found: List<BtDevice> = emptyList()
    override fun problem() = trouble
    override fun paired() = if (trouble == null) bonded else emptyList()
    override fun scan(seconds: Int) = found
    override fun open(address: String, kind: BtLinkKind, guard: LinkGuard): ByteStreamLink {
        opened += kind
        if (failOpen) throw IOException("cannot reach $address")
        val cut = CountDownLatch(1)
        guard.track(AutoCloseable { cut.countDown() })
        opening.countDown()
        if (blockOpen) { cut.await(); throw IOException("closed") }
        return link()
    }
}

class FakeLink : ByteStreamLink {
    override val kind = "fake"
    override fun write(bytes: ByteArray) {}
    override fun read(buffer: ByteArray, timeoutMs: Int) = 0
    override fun close() {}
}

/** Sessions of [session]; opens the link like the real one. */
class FakeObdBackend(private val session: () -> FakeObdSession = { FakeObdSession() }) : ObdBackend {
    val sessions = java.util.concurrent.CopyOnWriteArrayList<FakeObdSession>()
    override fun makerSets() = listOf(MakerSet("test", "テスト", "2005-2009", 3, 7))
    override fun catalog(makerSetId: String?): ObdCatalog {
        require(makerSetId == null || makerSetId == "test")
        return FakeObdCatalog(makerSetId)
    }
    override fun ssmOverCan(definition: ProductCatalog?): ObdCatalog = throw UnsupportedOperationException()
    @Volatile var authorization: VehicleOpenAuthorization? = null
    @Volatile var opens = 0
    @Volatile var openFailure: () -> Exception? = { null }
    private fun factory(open: () -> Unit) = ObdSessionFactory { open(); session().also { sessions += it } }
    override fun elm327(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, openLink: () -> ByteStreamLink) =
        factory { this.authorization = authorization; openLink() }
    override fun openPortCan(catalog: ObdCatalog, authorization: VehicleOpenAuthorization, clock: Clock, openUsb: () -> UsbBulkIo) =
        factory { this.authorization = authorization; opens++; openFailure()?.let { throw it }; openUsb() }
    override fun synthetic(catalog: ObdCatalog, atRest: Boolean) = factory {}
    override fun definitionSources() = "# 定義の出典\n\n- test"
    override fun identifyElm327(link: ByteStreamLink) = "ELM327 v2.2\r"
}
