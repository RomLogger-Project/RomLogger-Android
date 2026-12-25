package io.github.zawa356.romlogger.core.vehicle.adapter

import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.LiveEcuGate
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.UnsupportedEcuSource
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortEcuTransportFactory
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmDirection
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import kotlinx.coroutines.CoroutineScope
import java.io.IOException

/**
 * The only vehicle-side link this app opens: SSM2 on K-Line (ISO 9141), 4800 bps 8N1,
 * no init sequence. There is deliberately no way to pass other protocols, baud rates or
 * adapter commands from outside; adapter configuration stays inside the adapter.
 */
object SsmKLineLink {
    const val BAUD = 4800
    const val DATA_BITS = 8
    const val STOP_BITS = 1
    const val PARITY_NONE = true
}

/**
 * Boundary between "which USB box is attached" and "bytes to the ECU".
 *
 * An adapter turns a detected device into a [VehicleTransportFactory] for [SsmKLineLink]
 * only. Implementations that talk to hardware must wrap their transport in
 * [AllowlistedSsmTransport] so that nothing but read-only SSM requests reach the ECU.
 */
sealed interface VehicleAdapter {
    val kind: VehicleAdapterKind

    /**
     * Provenance of everything read through this adapter; null when the adapter produces
     * no data at all (unsupported), so it is never labelled as measured by default.
     */
    val provenance: Provenance?

    /** Synthetic in-process ECU; the default for development and CI. */
    class Mock(val memorySeed: Long = 1L, private val clock: Clock = SystemClock) : VehicleAdapter {
        override val kind = VehicleAdapterKind.MOCK
        override val provenance: Provenance = Provenance.SYNTHETIC
        internal fun transportFactory(): VehicleTransportFactory =
            VehicleTransportFactory { AllowlistedSsmTransport(MockSsmTransport(clock, memorySeed)) }
    }

    /** Detected (or selected) but no accepted transport implementation. */
    class Unsupported(override val kind: VehicleAdapterKind, val reason: String) : VehicleAdapter {
        override val provenance: Provenance? = null
    }
}

/**
 * Decides which adapter is used. Sprint 2: only [VehicleAdapterKind.MOCK] has a
 * transport. OpenPort 2.0 and KKL stay UNSUPPORTED until the owner decides the
 * implementation route and licence (docs/research/s2-openport-adoption.md §7).
 */
object VehicleAdapterRegistry {
    const val REASON_OPENPORT2 =
        "OpenPort 2.0 を検出しましたが、Android 用トランスポートは未採用のため通信しません " +
            "(OpenPort 2.0 transport not adopted yet; no bytes are sent)"
    const val REASON_KKL =
        "KKL ケーブルを検出しましたが、USB シリアル依存は未承認のため通信しません " +
            "(KKL transport not approved yet; no bytes are sent)"
    const val REASON_UNKNOWN = "車両インターフェイスとして未知の USB 機器です (unknown USB device)"

    fun forKind(kind: VehicleAdapterKind, clock: Clock = SystemClock): VehicleAdapter = when (kind) {
        VehicleAdapterKind.MOCK -> VehicleAdapter.Mock(clock = clock)
        VehicleAdapterKind.OPENPORT2 -> VehicleAdapter.Unsupported(kind, REASON_OPENPORT2)
        VehicleAdapterKind.KKL_FTDI -> VehicleAdapter.Unsupported(kind, REASON_KKL)
        VehicleAdapterKind.UNKNOWN -> VehicleAdapter.Unsupported(kind, REASON_UNKNOWN)
    }

    fun forDevice(device: UsbDeviceDescriptor): VehicleAdapter =
        forKind(UsbAdapterCatalog.classify(device.vendorId, device.productId))

    /**
     * ECU acquisition source for [adapter]. Mock gives a SYNTHETIC [SsmEcuSource] that runs
     * the real SSM request/response path; unsupported adapters give an
     * [UnsupportedEcuSource] with the reason and never emit values.
     */
    fun ecuSource(
        adapter: VehicleAdapter,
        catalog: Map<String, SsmParameterAddress>,
        scope: CoroutineScope,
        clock: Clock = SystemClock,
        config: SsmEcuSourceConfig = SsmEcuSourceConfig(),
    ): AcquisitionSource = when (adapter) {
        is VehicleAdapter.Mock -> SsmEcuSource(adapter.transportFactory(), catalog, scope, clock, config, adapter.provenance)
        is VehicleAdapter.Unsupported -> UnsupportedEcuSource(adapter.reason)
    }

    /**
     * Future live wiring point for OpenPort 2.0 (S4-A1; not called by the app yet).
     * With [gate] closed (this build: [LiveEcuGate.build]) it returns an
     * [UnsupportedEcuSource] and [openUsb] is never invoked. With an open gate it returns a
     * MEASURED [SsmEcuSource] over [OpenPortEcuTransportFactory], which keeps the S3 pin 16
     * adapter-only check, the allowlist and fail-stop.
     */
    fun openPortEcuSource(
        gate: LiveEcuGate,
        openUsb: () -> UsbBulkIo,
        catalog: Map<String, SsmParameterAddress>,
        scope: CoroutineScope,
        clock: Clock = SystemClock,
        config: SsmEcuSourceConfig = SsmEcuSourceConfig(),
    ): AcquisitionSource =
        if (!gate.isOpen) {
            UnsupportedEcuSource(gate.reason)
        } else {
            SsmEcuSource(OpenPortEcuTransportFactory(gate, clock, openUsb = openUsb), catalog, scope, clock, config, Provenance.MEASURED)
        }
}

/**
 * Defence in depth in front of any transport: every write must be exactly one valid
 * tester-to-ECU SSM frame whose command is in [SsmProtocol.ALLOWED_REQUEST_COMMANDS]:
 * the reads named at [SsmRequestAllowlist]. Anything else is refused with [IOException] before it
 * reaches the delegate.
 */
class AllowlistedSsmTransport(private val delegate: VehicleTransport) : VehicleTransport {
    override fun write(bytes: ByteArray, timeoutMs: Int): Int {
        SsmRequestAllowlist.check(bytes)?.let { throw IOException("refused: $it") }
        return delegate.write(bytes, timeoutMs)
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int = delegate.read(buffer, timeoutMs)

    override fun clearFaultMemory(permit: FaultClearPermit) = delegate.clearFaultMemory(permit)

    override fun linkFacts() = delegate.linkFacts()

    override fun close() = delegate.close()
}

/**
 * The read-only SSM request rule shared by [AllowlistedSsmTransport] and adapter encoders
 * (e.g. the OpenPort transmit command): exactly one valid tester-to-ECU frame, 0xBF with
 * no further data, 0xA8 (answered once or continuously) with 1..[SsmProtocol.MAX_ADDRESSES_PER_REQUEST]
 * complete 24-bit addresses, or 0xA0 for at most [SsmProtocol.MAX_BLOCK_LENGTH] bytes. The addresses
 * themselves come from the owner's logger definition (SsmReader builds requests from bound items only).
 */
object SsmRequestAllowlist {
    /** Null when [bytes] is allowed, otherwise the reason it is refused. */
    fun check(bytes: ByteArray): String? {
        val frame = when (val r = SsmFrame.parse(bytes)) {
            is SsmOutcome.Ok -> r.value
            is SsmOutcome.Failed -> return "not a single valid SSM frame (${r.error.kind})"
        }
        if (frame.direction != SsmDirection.TESTER_TO_ECU) return "not a tester-to-ECU frame"
        if (frame.command !in SsmProtocol.ALLOWED_REQUEST_COMMANDS) {
            return "command 0x%02X not in read-only allowlist".format(frame.command)
        }
        val data = frame.data()
        when (frame.command) {
            SsmProtocol.CMD_INIT -> if (data.size != 1) return "init request with extra data"
            SsmProtocol.CMD_READ_ADDRESSES -> {
                val addresses = (data.size - 2) / 3
                if (data.size < 5 || (data.size - 2) % 3 != 0 ||
                    addresses > SsmProtocol.MAX_ADDRESSES_PER_REQUEST ||
                    (data[1].toInt() and 0xFF) !in setOf(SsmProtocol.READ_MODE_SINGLE, SsmProtocol.READ_MODE_CONTINUOUS)
                ) {
                    return "malformed or oversized address read"
                }
            }
            SsmProtocol.CMD_READ_BLOCK ->
                if (data.size != 6 || data[1].toInt() != 0 || (data[5].toInt() and 0xFF) >= SsmProtocol.MAX_BLOCK_LENGTH) {
                    return "malformed or oversized block read"
                }
        }
        return null
    }

    /** A request that makes the ECU answer again and again. */
    fun isContinuous(bytes: ByteArray): Boolean = mode(bytes) == SsmProtocol.READ_MODE_CONTINUOUS

    /** The shortest read, used to end continuous answers (see SsmReader.stopContinuous). */
    fun isStopRead(bytes: ByteArray): Boolean =
        mode(bytes) == SsmProtocol.READ_MODE_SINGLE && ((SsmFrame.parse(bytes) as SsmOutcome.Ok).value.data().size - 2) / 3 == 1

    private fun mode(bytes: ByteArray): Int? {
        val frame = (SsmFrame.parse(bytes) as? SsmOutcome.Ok)?.value ?: return null
        return if (frame.command == SsmProtocol.CMD_READ_ADDRESSES) frame.data()[1].toInt() and 0xFF else null
    }
}
