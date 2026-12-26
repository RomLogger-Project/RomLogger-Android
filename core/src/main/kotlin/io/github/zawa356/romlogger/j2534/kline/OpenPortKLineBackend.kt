package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.AdapterSetting
import io.github.zawa356.romlogger.core.vehicle.AdapterSettingResult
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFacts
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.openport.KLineSetting
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseAck
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseReport
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCommand
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortDiagnostics
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortException
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortIdentity
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortLink
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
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
 * The K-line of an OpenPort 2.0 as a J2534 backend; the only code that opens it. The app reaches it
 * through [io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession].
 *
 * Which J2534 call sends what (every line is an [OpenPortCommand], a closed set):
 * | call | adapter |
 * |---|---|
 * | PassThruOpen | newlines, `ati`, `atr 16`, `ata` |
 * | PassThruConnect | `atr 16` (voltage rule), `ato3 512 4800 0` |
 * | SET_CONFIG | `ats3 <id> <value>`, only the pairs of [KLineSetting] |
 * | PassThruStartMsgFilter | `atf3`, pass-all, once per channel; filtering itself is the device layer's |
 * | PassThruWriteMsgs | `att3` |
 * | PassThruDisconnect | `atc3` |
 * | PassThruClose | `ata`, then USB |
 *
 * Safety:
 * - Only ISO9141, 4800 bps, ISO9141_NO_CHECKSUM.
 * - Without [vehicle] the channel opens only while pin 16 shows that no vehicle is connected
 *   ([VEHICLE_ABSENT_MAX_MV]). With it, only inside the voltage window of [FieldVehicleLimits] and as long
 *   as the authorization holds; once revoked nothing is sent but the short reads that make an ECU answering
 *   continuously go quiet. An unreadable voltage opens nothing either way.
 * - Requests: see [Mode]. Clearing trouble codes is not reachable through the J2534 API, only by
 *   [clearFaultMemory] with its single-use permit.
 *
 * The ECU of the owner's car does not answer address reads unless P4_MIN = 0 was set (2026-12-22), so a
 * client must send SET_CONFIG before it reads. Settings with other values are ERR_INVALID_IOCTL_VALUE,
 * other timing parameters ERR_NOT_SUPPORTED, WAIT_P3_MIN_ONLY too. The timeout of WriteMsgs is not used:
 * a write ends within the fixed limits of [OpenPortTimeouts].
 *
 * Owner-thread only, like [OpenPortLink].
 */
class OpenPortKLineBackend @JvmOverloads constructor(
    private val ioFactory: UsbBulkIoFactory,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
    private val mode: Mode = Mode.SSM_FRAMES,
) : J2534Backend, TransmitPolicyProvider {

    enum class Mode(internal val refusal: (ByteArray) -> String?) {
        /** One message per complete SSM answer; single reads of the engine ECU only ([SsmSingleReadAllowlist]). */
        SSM_FRAMES(SsmSingleReadAllowlist::check),

        /**
         * Messages are the received bytes in the pieces the adapter delivers, for a client that finds the
         * answers itself and knows how to stop a continuous one. All reads of [SsmRequestAllowlist]:
         * continuous, blocks, transmission control unit.
         */
        BYTE_STREAM(SsmRequestAllowlist::check),
    }

    override val name = "openport2"

    /** Set before connect to open the channel on a vehicle; null = adapter only. */
    var vehicle: VehicleOpenAuthorization? = null

    private var link: OpenPortLink? = null
    private var channel: Channel? = null
    private var closed = false
    private var channelAck: OpenPortCloseAck? = null
    private val settings = LinkedHashMap<KLineSetting, AdapterSetting>()
    private var requestsSent = 0
    private var maxSendMs = 0L

    /** What [open] learned; the parts are filled step by step, also when a later step fails. */
    var identity: OpenPortIdentity? = null
        private set
    var partialFirmware: String? = null
        private set
    var partialBatteryMillivolts: Int? = null
        private set

    /** Pin 16 read right before the last vehicle connect (null = none yet or unreadable). */
    var lastVehicleMillivolts: Int? = null
        private set

    /** Name of the step that failed last (e.g. "identify:ata"), or null. */
    var failedStep: String? = null
        private set

    /** How `atc3`/`ata` ended; null before [close]. */
    var closeReport: OpenPortCloseReport? = null
        private set

    /** Text of the last failure. */
    var lastFailure: String? = null
        private set
    private var failure: Exception? = null

    /** K-line bytes discarded by CLEAR_RX_BUFFER (no payload kept). */
    var clearDrainedBytes = 0L
        private set

    /** Open and every command so far answered. */
    val usable: Boolean get() = !closed && link?.let { !it.gone && !it.outOfSync } == true

    fun diagnostics(): OpenPortDiagnostics {
        val l = link ?: return OpenPortDiagnostics(failedStep, emptyList(), 0, 0, 0)
        return OpenPortDiagnostics(failedStep, l.recentUnmatched(), l.strayReplies, l.droppedRecords, l.discardedBytes,
            l.adapterNumbersReplies, l.staleRepliesDropped, l.outOfSync)
    }

    fun linkFacts() = EcuLinkFacts(settings.values.toList(), requestsSent, maxSendMs,
        link?.receivedDataBytes ?: 0, link?.droppedByStatus().orEmpty())

    /** The exception behind the last failed call: a J2534 status cannot carry its [OpenPortException.fault]. */
    internal fun takeFailure(): Exception? = failure.also { failure = null }

    private fun failed(e: Exception, step: String? = null, status: Int = statusOf(e)): J2534Exception {
        if (step != null) failedStep = step
        failure = e
        val text = (if (step != null) "$step: " else "") + e.message
        lastFailure = text
        return J2534Exception(status, text)
    }

    private inline fun <T> step(name: String, block: () -> T): T =
        try { block() } catch (e: OpenPortException) { throw failed(e, name) }

    /** Adapter `are` codes pass through. */
    private fun statusOf(e: Exception): Int {
        (e as? OpenPortException)?.j2534Error?.let { if (it in S.ERR_NOT_SUPPORTED..S.ERR_INVALID_DEVICE_ID) return it }
        return when {
            link?.gone == true -> S.ERR_DEVICE_NOT_CONNECTED
            link?.outOfSync == true -> S.ERR_TIMEOUT
            else -> S.ERR_FAILED
        }
    }

    private fun requireLink(): OpenPortLink =
        link?.takeUnless { closed } ?: throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "backend closed")

    /** Sends nothing towards the vehicle. */
    override fun open() {
        if (closed || link != null) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "backend closed or already open")
        val io = try { ioFactory.open() } catch (e: Exception) {
            throw failed(e, status = S.ERR_DEVICE_NOT_CONNECTED)
        }
        val l = OpenPortLink(io, clock, timeouts).also { link = it }
        step("identify:resync") { l.resync() }
        val firmware = step("identify:ati") { l.execute(OpenPortCommand.Identify) }.rest.trim()
        partialFirmware = firmware
        val mv = step("identify:atr16") { readBatteryMillivolts(l) }
        partialBatteryMillivolts = mv
        step("identify:ata") { l.execute(OpenPortCommand.CloseAll) }
        identity = OpenPortIdentity(firmware, mv)
    }

    override fun firmwareVersion(): String =
        identity?.firmware ?: throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter not identified")

    /** As read by [open]; not refreshed. */
    override fun readVbattMillivolts(): Int? = identity?.batteryMillivolts

    override fun supportsProtocol(protocolId: Int): Boolean = protocolId == J2534Protocol.ISO9141

    override fun transmitPolicy(protocolId: Int): TransmitPolicy =
        if (protocolId == J2534Protocol.ISO9141) TransmitPolicy { mode.refusal(it.data) } else TransmitPolicies.DENY_ALL

    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        val l = requireLink()
        if (protocolId != J2534Protocol.ISO9141) throw J2534Exception(S.ERR_INVALID_PROTOCOL_ID, "ISO9141 only")
        if (baudRate != SsmKLine.BAUD) throw J2534Exception(S.ERR_INVALID_BAUDRATE, "4800 only")
        if (flags and J2534ConnectFlags.ISO9141_NO_CHECKSUM == 0) {
            throw J2534Exception(S.ERR_INVALID_FLAGS, "ISO9141_NO_CHECKSUM required (adapter never adds a checksum)")
        }
        if (channel != null) throw J2534Exception(S.ERR_CHANNEL_IN_USE, "one K-line channel")
        requireVoltage(l)
        step("open:ato3") { l.execute(OpenPortCommand.OpenSsmKLine) }
        settings.clear()
        return Channel(l, vehicle).also { channel = it }
    }

    private fun requireVoltage(l: OpenPortLink) {
        val authorization = vehicle
        if (authorization?.isRevoked == true) throw failed(OpenPortException("field authorization revoked"), "open:field_authorization")
        val mv = step("open:atr16") { readBatteryMillivolts(l) }
        if (authorization == null) {
            if (mv == null) throw failed(OpenPortException("pin 16 voltage unreadable; refusing to open K-line (adapter-only)"), "open:vbatt_unreadable")
            if (mv > VEHICLE_ABSENT_MAX_MV) {
                throw failed(OpenPortException("pin 16 reads $mv mV: a vehicle may be connected; refusing (adapter-only)"), "open:vbatt_too_high")
            }
            return
        }
        lastVehicleMillivolts = mv
        if (mv == null) throw failed(OpenPortException("pin 16 voltage unreadable; refusing to open K-line (vehicle mode fails closed)"), "open:vbatt_unreadable")
        if (!FieldVehicleLimits.isVehicleVoltage(mv)) {
            throw failed(OpenPortException("pin 16 reads $mv mV: outside the vehicle window; refusing"), "open:vbatt_out_of_vehicle_range")
        }
    }

    /**
     * Pin 16 voltage from `arr 16 <mV> [<seq>]`, or null if the reply has any other shape or
     * an implausible value (the caller then refuses to open the channel). The link has
     * already checked the token count and the number, if any.
     */
    private fun readBatteryMillivolts(l: OpenPortLink): Int? {
        val arr = try {
            l.execute(OpenPortCommand.ReadBatteryVoltage)
        } catch (e: OpenPortException) {
            // Unplug or timeout: the link cannot be used further. Only `are` means "unreadable".
            if (l.gone || l.outOfSync) throw e
            return null
        }
        val t = arr.tokens
        if (t.size !in 2..3 || t[0] != OpenPortCommand.PIN_VBATT.toString()) return null
        return t[1].toIntOrNull()?.takeIf { it in 0..MAX_PLAUSIBLE_MV }
    }

    /**
     * Sends the one fixed request that clears the trouble codes, using up [permit]. Only on a channel to a
     * vehicle whose authorization is still valid. Not part of the J2534 API.
     */
    internal fun clearFaultMemory(permit: FaultClearPermit) {
        val a = channel?.authorization
        if (closed || a == null || a.isRevoked || a.isStopping) {
            throw VehicleSafetyRefusedException("no valid vehicle authorization; not sent")
        }
        permit.use()
        requireLink().execute(OpenPortCommand.ClearFaultMemory)
        requestsSent++
    }

    /** `atc3` (if open) and `ata`, best effort (also after a timeout), then USB; see [closeReport]. */
    override fun close() {
        if (closed) return
        channel?.close()
        closed = true
        val l = link ?: return
        closeReport = OpenPortCloseReport(channelAck, cleanup(l, OpenPortCommand.CloseAll))
        l.close()
    }

    private fun cleanup(l: OpenPortLink, command: OpenPortCommand): OpenPortCloseAck {
        if (l.gone) return OpenPortCloseAck.NOT_SENT
        val trusted = !l.outOfSync
        return try {
            l.execute(command, cleanup = true)
            if (trusted && !l.outOfSync) OpenPortCloseAck.ACKED else OpenPortCloseAck.UNCONFIRMED
        } catch (e: OpenPortException) {
            if (e.j2534Error != null && trusted) OpenPortCloseAck.REFUSED else OpenPortCloseAck.FAILED
        }
    }

    private inner class Channel(private val link: OpenPortLink, val authorization: VehicleOpenAuthorization?) : BackendChannel {
        override val protocolId = J2534Protocol.ISO9141
        private val framer = SsmRxFramer()
        private val buf = ByteArray(512)
        private var filtered = false
        private var closedCh = false

        /** Stop reads still allowed after a revocation; 0 = no continuous read was sent. */
        private var stopReadsLeft = 0

        private fun requireOpen() {
            if (closedCh) throw J2534Exception(S.ERR_INVALID_CHANNEL_ID, "channel closed")
        }

        override fun startPassFilter() {
            requireOpen()
            if (filtered) return
            step("open:atf3") { link.execute(OpenPortCommand.PassAllFilter) }
            filtered = true
            link.discardKLineData()
        }

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
            requireOpen()
            if (msg.txFlags and J2534TxFlags.WAIT_P3_MIN_ONLY != 0) {
                // The adapter sends at once; there is no control of P3 per message.
                throw J2534Exception(S.ERR_NOT_SUPPORTED, "WAIT_P3_MIN_ONLY cannot be honoured by this adapter")
            }
            // Defence in depth: the device layer already applied the same policy.
            mode.refusal(msg.data)?.let { throw J2534Exception(S.ERR_INVALID_MSG, it) }
            if (authorization?.isRevoked == true) {
                if (stopReadsLeft == 0 || !SsmRequestAllowlist.isStopRead(msg.data)) {
                    throw failed(IOException("field authorization revoked; not sent"), status = S.ERR_FAILED)
                }
                stopReadsLeft--
            } else if (SsmRequestAllowlist.isContinuous(msg.data)) {
                stopReadsLeft = MAX_STOP_READS
            }
            val t0 = clock.nowMs()
            try {
                link.execute(OpenPortCommand.TransmitSsm(msg.data))
            } catch (e: OpenPortException) {
                throw failed(e)
            }
            requestsSent++
            maxSendMs = maxOf(maxSendMs, clock.nowMs() - t0)
        }

        /** Bytes received; throws once the adapter is gone or left a command unanswered. */
        private fun readBytes(timeoutMs: Int): Int {
            // An unanswered transmit: nothing that arrives now can be trusted, the owner must reconnect.
            val n = if (link.outOfSync) -1 else try { link.readKLine(buf, timeoutMs) } catch (_: OpenPortException) { -1 }
            if (n < 0) throw J2534Exception(S.ERR_DEVICE_NOT_CONNECTED, "adapter gone or link out of sync")
            return n
        }

        override fun receive(timeoutMs: Int): PassThruMsg? {
            requireOpen()
            if (mode == Mode.BYTE_STREAM) {
                val n = readBytes(timeoutMs)
                return if (n == 0) null else PassThruMsg(protocolId = J2534Protocol.ISO9141, data = buf.copyOf(n))
            }
            val deadline = clock.nowMs() + timeoutMs
            var first = true
            while (true) {
                framer.next()?.let { return it }
                val remaining = deadline - clock.nowMs()
                if (remaining <= 0 && !first) return null
                first = false
                val n = readBytes(remaining.coerceAtLeast(0).toInt())
                if (n > 0) framer.feed(buf, 0, n) else if (remaining <= 0) return framer.next()
            }
        }

        override fun applyConfig(parameter: Int, value: Int): Int {
            requireOpen()
            val setting = KLineSetting.entries.firstOrNull { it.id == parameter } ?: return when (parameter) {
                J2534Config.DATA_RATE -> if (value == SsmKLine.BAUD) S.STATUS_NOERROR else S.ERR_INVALID_IOCTL_VALUE
                J2534Config.LOOPBACK -> S.STATUS_NOERROR // emulated by the device layer; adapter loopback stays off
                else -> S.ERR_NOT_SUPPORTED
            }
            if (value != setting.value) {
                lastFailure = "$setting=$value is not offered, only ${setting.value}"
                return S.ERR_INVALID_IOCTL_VALUE
            }
            if (settings[setting]?.result != AdapterSettingResult.ACCEPTED) apply(setting)
            return S.STATUS_NOERROR
        }

        private fun apply(s: KLineSetting) {
            fun note(r: AdapterSettingResult, code: Int? = null) { settings[s] = AdapterSetting(s.factName, r, code) }
            try {
                link.execute(OpenPortCommand.SetKLineSetting(s))
                note(AdapterSettingResult.ACCEPTED)
            } catch (e: OpenPortException) {
                if (link.gone) throw failed(e, SETTINGS_STEP)
                if (link.outOfSync) {
                    note(AdapterSettingResult.NO_REPLY)
                    throw failed(OpenPortException("$s: ${e.message}" + (link.lastStrayShape?.let { "; other reply: $it" } ?: "")), SETTINGS_STEP)
                }
                // The client decides whether it can do without the setting.
                note(AdapterSettingResult.REFUSED, e.j2534Error)
                throw failed(OpenPortException("$s: ${e.message}", e.j2534Error))
            }
        }

        /**
         * CLEAR_RX_BUFFER: reads and discards until nothing arrived for [CLEAR_QUIET_MS], because the
         * adapter may already have queued more on USB. ERR_FAILED while the line does not go quiet
         * within [CLEAR_MAX_MS], ERR_DEVICE_NOT_CONNECTED when the link is gone. Bytes the ECU sends
         * after the quiet window are not covered.
         */
        override fun clearRx() {
            requireOpen()
            framer.clear()
            val start = clock.nowMs()
            var lastData = start
            var reads = 0
            while (true) {
                val n = readBytes(CLEAR_DRAIN_SLICE_MS)
                val now = clock.nowMs()
                if (n > 0) { clearDrainedBytes += n; lastData = now } else if (now - lastData >= CLEAR_QUIET_MS) return
                if (now - start >= CLEAR_MAX_MS || ++reads >= CLEAR_MAX_READS) {
                    throw J2534Exception(S.ERR_FAILED, "CLEAR_RX_BUFFER: K-line not quiet for ${CLEAR_QUIET_MS}ms within ${CLEAR_MAX_MS}ms")
                }
            }
        }

        override fun close() {
            if (closedCh) return
            closedCh = true
            channel = null
            channelAck = cleanup(link, OpenPortCommand.CloseSsmKLine)
        }
    }

    companion object {
        /** Above this, pin 16 looks powered by a vehicle (USB alone reads ~0.1 V publicly). */
        const val VEHICLE_ABSENT_MAX_MV = 3_000

        /** [failedStep] when the K-line settings could not be applied. */
        const val SETTINGS_STEP = "open:ats3"

        /** CLEAR_RX_BUFFER succeeds only after this long without a received K-line byte (~10 byte times at 4800 bps). */
        const val CLEAR_QUIET_MS = 20
        /** Upper bound of one CLEAR_RX_BUFFER drain. */
        const val CLEAR_MAX_MS = 500
        private const val CLEAR_DRAIN_SLICE_MS = 10
        private const val CLEAR_MAX_READS = 1000
        private const val MAX_PLAUSIBLE_MV = 60_000
        private const val MAX_STOP_READS = 3
    }
}
