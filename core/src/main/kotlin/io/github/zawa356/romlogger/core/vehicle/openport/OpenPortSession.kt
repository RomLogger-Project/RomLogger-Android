package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmKLineLink
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.SConfig
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.device.PassThruDeviceOptions
import io.github.zawa356.romlogger.j2534.kline.OpenPortKLineBackend
import java.io.IOException

/**
 * The app's K-line client of the J2534 layer: identify the adapter, open ISO9141 at 4800 bps for SSM and
 * hand it out as a [VehicleTransport]. Everything goes through [PassThruApi]; what each call sends, and
 * the voltage and authorization rules, are in [OpenPortKLineBackend].
 *
 * Owner thread only, [close] included.
 */
class OpenPortSession(
    private val io: UsbBulkIo,
    clock: Clock,
    timeouts: OpenPortTimeouts = OpenPortTimeouts(),
) : AutoCloseable {
    private val adapter = OpenPortKLineBackend({ io }, clock, timeouts, OpenPortKLineBackend.Mode.BYTE_STREAM)
    // One wait per ReadMsgs: the link below already cuts it into USB reads.
    private val api: PassThruApi = PassThruDevice({ adapter }, clock, PassThruDeviceOptions(receiveSliceMs = Int.MAX_VALUE))
    private var deviceId = NONE
    private var requiredStep: String? = null
    @Volatile
    private var closed = false

    val identity: OpenPortIdentity? get() = adapter.identity

    /** Filled step by step during [identify], also when a later step fails. */
    val partialFirmware: String? get() = adapter.partialFirmware
    val partialBatteryMillivolts: Int? get() = adapter.partialBatteryMillivolts

    /** The adapter refused a setting the ECU cannot be read without: trying again gives the same answer. */
    val requiredSettingRefused: Boolean get() = requiredStep != null

    /** How `atc3`/`ata` ended; null before the adapter was left. */
    val closeReport: OpenPortCloseReport? get() = adapter.closeReport

    /** Pin 16 read right before the last vehicle open attempt (null = none yet or unreadable). */
    val lastVehicleMillivolts: Int? get() = adapter.lastVehicleMillivolts

    /** Name of the step that failed last (e.g. "identify:ata"), or null. */
    val failedStep: String? get() = requiredStep ?: adapter.failedStep

    /** Unmatched replies and noise counters for bench diagnostics (no ECU data). */
    fun diagnostics(): OpenPortDiagnostics = adapter.diagnostics().copy(failedStep = failedStep)

    /** Throws the adapter's own exception for a failed call, so that its cause stays known. */
    private fun check(status: Int) {
        if (status != J2534Status.STATUS_NOERROR) throw failure()
    }

    private fun failure(): Exception = adapter.takeFailure() ?: OpenPortException(api.passThruGetLastError())

    /** Sends nothing towards the vehicle. On failure the adapter is already left ([closeReport]). */
    fun identify(): OpenPortIdentity {
        if (closed) throw OpenPortException("session closed")
        if (closeReport != null) throw OpenPortException("adapter already left after a failure; reconnect required")
        if (deviceId == NONE) {
            val id = IntArray(1)
            check(api.passThruOpen(null, id))
            deviceId = id[0]
        }
        return checkNotNull(identity)
    }

    /** For an adapter that is NOT connected to a vehicle. */
    fun openSsmTransport(): VehicleTransport = open(null)

    /** For an adapter connected to a vehicle, as long as [authorization] holds. */
    fun openSsmTransportForVehicle(authorization: VehicleOpenAuthorization): VehicleTransport = open(authorization)

    private fun open(authorization: VehicleOpenAuthorization?): VehicleTransport {
        // A revoked run does not even talk to the adapter; the backend checks again before the channel opens.
        if (identity == null && authorization?.isRevoked == true) throw OpenPortException("field authorization revoked")
        identify()
        adapter.vehicle = authorization
        val id = IntArray(1)
        check(api.passThruConnect(deviceId, J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, SsmKLineLink.BAUD, id))
        val channel = id[0]
        try {
            for (s in KLineSetting.entries) {
                val status = api.passThruIoctl(channel, J2534Ioctl.SET_CONFIG, arrayOf(SConfig(s.id, s.value)), null)
                if (status == J2534Status.STATUS_NOERROR) continue
                val e = failure()
                // A refused optional setting is only noted (linkFacts).
                if (adapter.usable && s != KLineSetting.P4_MIN) continue
                if (adapter.usable) requiredStep = SETTINGS_STEP
                throw e
            }
            val any = PassThruMsg(J2534Protocol.ISO9141, data = byteArrayOf(0))
            check(api.passThruStartMsgFilter(channel, J2534Filter.PASS_FILTER, any, any, null, IntArray(1)))
        } catch (e: Exception) {
            api.passThruDisconnect(channel)
            throw e
        }
        return Transport(channel)
    }

    /** Leaves the channel and the adapter, best effort, and closes USB (only that if it was never identified). Idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        // A failed identify already closed everything.
        if (deviceId != NONE) api.passThruClose(deviceId) else if (closeReport == null) io.close()
    }

    /**
     * write() accepts only read-only SSM requests (checked again here and below) and returns once the adapter
     * has sent them; read() returns received K-line bytes only (no loopback, no indications), 0 on timeout,
     * -1 once the link cannot be used any more.
     */
    private inner class Transport(private val channel: Int) : VehicleTransport {
        private val one = arrayOfNulls<PassThruMsg>(1)
        private val count = IntArray(1)
        private var rest = ByteArray(0)

        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            if (closed) throw IOException("session closed")
            SsmRequestAllowlist.check(bytes)?.let { throw IOException("refused: $it") }
            count[0] = 1
            check(api.passThruWriteMsgs(channel, arrayOf(PassThruMsg(J2534Protocol.ISO9141, data = bytes)), count, timeoutMs))
            return bytes.size
        }

        override fun clearFaultMemory(permit: FaultClearPermit) = adapter.clearFaultMemory(permit)

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            // After an unanswered transmit report "gone" so the owner reconnects.
            if (closed || !adapter.usable && rest.isNotEmpty()) return -1
            if (rest.isEmpty()) {
                count[0] = 1
                when (api.passThruReadMsgs(channel, one, count, timeoutMs)) {
                    J2534Status.STATUS_NOERROR -> rest = one[0]!!.data
                    J2534Status.ERR_TIMEOUT, J2534Status.ERR_BUFFER_EMPTY -> return 0
                    else -> return -1
                }
            }
            val n = minOf(buffer.size, rest.size)
            rest.copyInto(buffer, endIndex = n)
            rest = rest.copyOfRange(n, rest.size)
            return n
        }

        override fun linkFacts() = adapter.linkFacts()

        override fun close() = this@OpenPortSession.close()
    }

    companion object {
        /** See [OpenPortKLineBackend.VEHICLE_ABSENT_MAX_MV]. */
        const val VEHICLE_ABSENT_MAX_MV = OpenPortKLineBackend.VEHICLE_ABSENT_MAX_MV

        /** [failedStep] when the K-line settings could not be applied. */
        const val SETTINGS_STEP = OpenPortKLineBackend.SETTINGS_STEP
        private const val NONE = -1
    }
}
