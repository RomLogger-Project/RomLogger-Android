package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.AdapterSetting
import io.github.zawa356.romlogger.core.vehicle.AdapterSettingResult
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFacts
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseReport
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortDiagnostics
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortException
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortIdentity
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.device.TransmitPolicies
import io.github.zawa356.romlogger.j2534.device.TransmitPolicyProvider
import java.io.IOException

/** Opens the adapter's USB bulk pipe (Android: a UsbDeviceConnection wrapper). */
fun interface UsbBulkIoFactory {
    fun open(): UsbBulkIo
}

/**
 * J2534 backend over the product OpenPort 2.0 transport ([OpenPortSession]), unchanged.
 *
 * - Only ISO9141 at 4800 bps 8N1 with ISO9141_NO_CHECKSUM (the product always opens
 *   `ato3` with NO_CHECKSUM; the product decides the adapter flags). Any other protocol/baud/flags is refused.
 * - Transmit policy is the product [SsmRequestAllowlist] (0xBF init, 0xA8 single read),
 *   always; [OpenPortSession] checks it a second time. There is no way to relax it.
 * - The product adapter-only guard stays: the K-line channel is refused when pin 16 reads
 *   more than [OpenPortSession.VEHICLE_ABSENT_MAX_MV] mV (surfaced as ERR_FAILED text).
 * - READ_VBATT returns the pin 16 value from identify (the product exposes no separate
 *   read; the value is not refreshed).
 * - Timing parameters: the product transport itself sends the K-line settings when it opens
 *   the channel (`ats3`: P1_MAX = 1, P3_MIN = 1, P4_MIN = 0, DATA_BITS, PARITY; required since
 *   the vehicle check of 2026-12-22 showed that the ECU does not answer address reads with the
 *   default P4_MIN). This backend sends nothing of its own. SET_CONFIG for P1_MAX / P3_MIN /
 *   P4_MIN therefore succeeds only when the requested value is exactly what the product sent
 *   ([PRODUCT_TIMING]) AND the adapter accepted that setting in this session
 *   ([EcuLinkFacts.settings]). Another value is ERR_INVALID_IOCTL_VALUE (it cannot be applied);
 *   a setting the adapter refused or did not answer is ERR_FAILED (no success that did not
 *   happen). Every other timing parameter stays ERR_NOT_SUPPORTED.
 * - TxFlags: WAIT_P3_MIN_ONLY is refused with ERR_NOT_SUPPORTED (the product transport has
 *   no per-message timing control, so it cannot be honoured). The WriteMsgs timeout is not
 *   applied per call either: a write returns when the product link's fixed timeouts
 *   ([OpenPortTimeouts]: `att` transmit budget + grace) end (PR #52 review P2-1).
 * - CLEAR_RX_BUFFER drains through the public product [VehicleTransport.read] until the
 *   K-line has been quiet for [CLEAR_QUIET_MS] (bounded by [CLEAR_MAX_MS]); it reports
 *   ERR_FAILED when no quiet window is seen and ERR_DEVICE_NOT_CONNECTED when the link is
 *   gone, never a success it did not achieve (PR #52 review P1-2; see [Channel.clearRx]).
 * - PassThruDisconnect closes the whole session (`atc3`, `ata`, USB close) because the
 *   product session releases the channel only on close; a later connect opens a new
 *   session through [ioFactory] and identifies again.
 *
 * Owner-thread only, like [OpenPortSession].
 */
class OpenPortKLineBackend @JvmOverloads constructor(
    private val ioFactory: UsbBulkIoFactory,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
) : J2534Backend, TransmitPolicyProvider {
    override val name = "openport2"

    private var session: OpenPortSession? = null
    private var identity: OpenPortIdentity? = null
    private var channel: Channel? = null
    private var closed = false

    /** Close report of the most recently closed session (atc3/ata outcome). */
    var lastCloseReport: OpenPortCloseReport? = null
        private set

    /** Diagnostics of the current session, or of the last one when none is open. */
    var lastDiagnostics: OpenPortDiagnostics? = null
        private set
        get() = session?.diagnostics() ?: field

    /** Text of the last adapter-level failure, including the product's failed step. */
    var lastFailure: String? = null
        private set

    var sessionsOpened = 0
        private set

    /** K-line bytes discarded by CLEAR_RX_BUFFER drains (diagnostics, no payload kept). */
    var clearDrainedBytes = 0L
        private set

    override fun open() {
        if (closed) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "backend closed")
        newSession()
    }

    private fun newSession(): OpenPortSession {
        val io = try { ioFactory.open() } catch (e: Exception) {
            throw failure(S.ERR_DEVICE_NOT_CONNECTED, "USB open failed: ${e.javaClass.simpleName}")
        }
        val s = OpenPortSession(io, clock, timeouts)
        sessionsOpened++
        session = s
        try {
            identity = s.identify()
        } catch (e: OpenPortException) {
            val st = statusOf(e)
            val text = "identify failed at ${s.failedStep}: ${e.message}"
            endSession()
            throw failure(st, text)
        }
        return s
    }

    private fun endSession() {
        val s = session ?: return
        session = null
        try { s.close() } catch (_: RuntimeException) {}
        lastCloseReport = s.closeReport
        lastDiagnostics = s.diagnostics()
    }

    private fun failure(status: Int, text: String): J2534Exception {
        lastFailure = text
        return J2534Exception(status, text)
    }

    /** Maps a product transport failure to a J2534 status (adapter `are` codes pass through). */
    private fun statusOf(e: OpenPortException): Int {
        val msg = e.message.orEmpty()
        e.j2534Error?.let { if (it in S.ERR_NOT_SUPPORTED..S.ERR_INVALID_DEVICE_ID) return it }
        return when {
            msg.contains("disconnected") || msg.startsWith("USB write failed") -> S.ERR_DEVICE_NOT_CONNECTED
            msg.startsWith("no reply") -> S.ERR_TIMEOUT
            else -> S.ERR_FAILED
        }
    }

    override fun firmwareVersion(): String =
        identity?.firmware ?: throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter not identified")

    override fun readVbattMillivolts(): Int? = identity?.batteryMillivolts

    override fun supportsProtocol(protocolId: Int): Boolean = protocolId == J2534Protocol.ISO9141

    override fun transmitPolicy(protocolId: Int): TransmitPolicy =
        if (protocolId == J2534Protocol.ISO9141) SSM_READ_ONLY else TransmitPolicies.DENY_ALL

    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        if (closed) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "backend closed")
        if (protocolId != J2534Protocol.ISO9141) throw J2534Exception(S.ERR_INVALID_PROTOCOL_ID, "ISO9141 only")
        if (baudRate != SsmKLine.BAUD) throw J2534Exception(S.ERR_INVALID_BAUDRATE, "4800 only")
        if (flags and J2534ConnectFlags.ISO9141_NO_CHECKSUM == 0) {
            throw J2534Exception(S.ERR_INVALID_FLAGS, "ISO9141_NO_CHECKSUM required (adapter never adds a checksum)")
        }
        if (channel != null) throw J2534Exception(S.ERR_CHANNEL_IN_USE, "one K-line channel")
        val s = session ?: newSession()
        val transport = try {
            s.openSsmTransport()
        } catch (e: OpenPortException) {
            val st = statusOf(e)
            val text = "K-line open refused at ${s.failedStep}: ${e.message}"
            endSession()
            throw failure(st, text)
        }
        return Channel(transport).also { channel = it }
    }

    override fun close() {
        if (closed) return
        closed = true
        channel?.close()
        endSession()
    }

    private inner class Channel(private val transport: VehicleTransport) : BackendChannel {
        override val protocolId = J2534Protocol.ISO9141
        private val framer = SsmRxFramer()
        private val buf = ByteArray(512)
        private var closedCh = false
        private var gone = false

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
            if (closedCh) throw J2534Exception(S.ERR_INVALID_CHANNEL_ID, "channel closed")
            if (msg.txFlags and J2534TxFlags.WAIT_P3_MIN_ONLY != 0) {
                // The product link sends `att` at once and has no per-message P3 control.
                throw failure(S.ERR_NOT_SUPPORTED, "WAIT_P3_MIN_ONLY cannot be honoured by the OpenPort product transport")
            }
            // Defence in depth: the device already applied the same policy.
            SsmRequestAllowlist.check(msg.data)?.let { throw J2534Exception(S.ERR_INVALID_MSG, it) }
            try {
                transport.write(msg.data, timeoutMs)
            } catch (e: IOException) {
                val st = if (e is OpenPortException) statusOf(e) else S.ERR_FAILED
                if (st == S.ERR_DEVICE_NOT_CONNECTED) gone = true
                throw failure(st, "transmit failed: ${e.message}")
            }
        }

        override fun receive(timeoutMs: Int): PassThruMsg? {
            if (closedCh) throw J2534Exception(S.ERR_INVALID_CHANNEL_ID, "channel closed")
            val deadline = clock.nowMs() + timeoutMs
            var first = true
            while (true) {
                framer.next()?.let { return it }
                if (gone) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter gone or out of sync")
                val remaining = deadline - clock.nowMs()
                if (remaining <= 0 && !first) return null
                first = false
                val n = transport.read(buf, remaining.coerceAtLeast(0).toInt())
                when {
                    n < 0 -> { gone = true; throw failure(S.ERR_DEVICE_NOT_CONNECTED, "adapter gone or link out of sync") }
                    n > 0 -> framer.feed(buf, 0, n)
                    remaining <= 0 -> return framer.next()
                }
            }
        }

        override fun applyConfig(parameter: Int, value: Int): Int = when (parameter) {
            J2534Config.DATA_RATE -> if (value == SsmKLine.BAUD) S.STATUS_NOERROR else S.ERR_INVALID_IOCTL_VALUE
            J2534Config.PARITY -> if (value == J2534Config.NO_PARITY) S.STATUS_NOERROR else S.ERR_INVALID_IOCTL_VALUE
            J2534Config.DATA_BITS -> if (value == J2534Config.DATA_BITS_8) S.STATUS_NOERROR else S.ERR_INVALID_IOCTL_VALUE
            J2534Config.LOOPBACK -> S.STATUS_NOERROR // emulated by the device layer; adapter loopback stays off
            in PRODUCT_TIMING.keys -> productTiming(parameter, value)
            else -> S.ERR_NOT_SUPPORTED
        }

        /** See the class KDoc: success only for the value the product sent and the adapter accepted. */
        private fun productTiming(parameter: Int, value: Int): Int {
            val (name, productValue) = PRODUCT_TIMING.getValue(parameter)
            if (value != productValue) {
                lastFailure = "$name=$value cannot be applied: the product transport sets $name=$productValue only"
                return S.ERR_INVALID_IOCTL_VALUE
            }
            val applied = transport.linkFacts()?.settings?.firstOrNull { it.name == name }
            if (applied?.result != AdapterSettingResult.ACCEPTED) {
                lastFailure = "$name=$productValue was not applied by the adapter (${applied?.result ?: "not sent"})"
                return S.ERR_FAILED
            }
            return S.STATUS_NOERROR
        }

        /**
         * CLEAR_RX_BUFFER. The product link keeps received K-line bytes in its own queue and
         * the adapter may already have queued more on USB; neither is reachable except through
         * [VehicleTransport.read]. So this reads and discards until a read of
         * [CLEAR_DRAIN_SLICE_MS] returns nothing and no byte arrived for [CLEAR_QUIET_MS]:
         * - the product read hands out the link queue first and only returns 0 once it is
         *   empty and no K-line record arrived on USB for the slice, so a quiet window means
         *   both the link queue and everything the adapter delivered so far were discarded;
         * - bytes the ECU emits after the quiet window are not covered (no CLEAR_RX_BUFFER
         *   can drop data that has not arrived); [io.github.zawa356.romlogger.j2534.ssm.SsmOverJ2534]
         *   therefore treats any unverifiable frame as a sync loss instead of trusting this alone;
         * - a binary record split across USB packets completes within the window in practice
         *   (64-byte packets at 12 Mbit/s); a partial record still in the product decoder after
         *   the window is a stated residual.
         * Continuous traffic (no quiet window within [CLEAR_MAX_MS]) fails with ERR_FAILED.
         */
        override fun clearRx() {
            if (closedCh) throw J2534Exception(S.ERR_INVALID_CHANNEL_ID, "channel closed")
            framer.clear()
            if (gone) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter gone or out of sync")
            val start = clock.nowMs()
            var lastData = start
            var reads = 0
            while (true) {
                val n = transport.read(buf, CLEAR_DRAIN_SLICE_MS)
                val now = clock.nowMs()
                when {
                    n < 0 -> { gone = true; throw failure(S.ERR_DEVICE_NOT_CONNECTED, "CLEAR_RX_BUFFER: adapter gone or link out of sync") }
                    n > 0 -> { clearDrainedBytes += n; lastData = now }
                    now - lastData >= CLEAR_QUIET_MS -> break
                }
                if (now - start >= CLEAR_MAX_MS || ++reads >= CLEAR_MAX_READS) {
                    framer.clear()
                    throw failure(S.ERR_FAILED, "CLEAR_RX_BUFFER: K-line not quiet for ${CLEAR_QUIET_MS}ms within ${CLEAR_MAX_MS}ms")
                }
            }
            framer.clear()
        }

        override fun close() {
            if (closedCh) return
            closedCh = true
            if (channel === this) channel = null
            endSession()
        }
    }

    companion object {
        /**
         * The K-line timing the product transport sends on every channel open (0.5 ms units), by
         * J2534 parameter id. Kept equal to the product's `KLineSetting` (whose values are not
         * visible from this module); `OpenPortKLineBackendTest` pins it to the `ats3` lines the
         * product really writes.
         */
        @JvmField
        val PRODUCT_TIMING: Map<Int, Pair<AdapterSetting.Name, Int>> = mapOf(
            J2534Config.P1_MAX to (AdapterSetting.Name.P1_MAX to 1),
            J2534Config.P3_MIN to (AdapterSetting.Name.P3_MIN to 1),
            J2534Config.P4_MIN to (AdapterSetting.Name.P4_MIN to 0),
        )

        /** CLEAR_RX_BUFFER succeeds only after this long without a received K-line byte (~10 byte times at 4800 bps). */
        const val CLEAR_QUIET_MS = 20
        /** Upper bound of one CLEAR_RX_BUFFER drain. */
        const val CLEAR_MAX_MS = 500
        private const val CLEAR_DRAIN_SLICE_MS = 10
        private const val CLEAR_MAX_READS = 1000
        private val SSM_READ_ONLY = TransmitPolicy { SsmRequestAllowlist.check(it.data) }
    }
}
