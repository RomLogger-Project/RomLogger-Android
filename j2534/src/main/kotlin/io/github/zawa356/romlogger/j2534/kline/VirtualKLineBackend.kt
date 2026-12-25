package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.device.TransmitPolicies
import io.github.zawa356.romlogger.j2534.device.TransmitPolicyProvider

/**
 * SYNTHETIC K-line adapter wired to a [VirtualSsmEcu] (no hardware, no vehicle).
 * ISO9141 at 4800 bps only. Time passes through [clock]/[sleeper] (use [VirtualClock] in
 * tests). The line model is small: the ECU answer arrives in the chunks and at the times
 * the ECU chose, and a transmit takes ~2.08 ms per byte **plus P4_MIN between bytes**
 * ([LineModel]). P4_MIN starts at the J2534 default (5 ms) and is changed by SET_CONFIG, as
 * on a real adapter; a request that is stretched too far is not answered by the virtual ECU.
 *
 * Why (vehicle capture, X270 USBPcap 2026-12-22, clone adapter fw 1.17.4877, car stationary):
 * with no timing configuration the 6-byte init was answered but a 16-byte 0xA8 read took
 * 109.5 ms to send and got 0/10 answers; P4_MIN=0 alone gave 10/10. Earlier versions of this
 * backend ignored P4_MIN, so the synthetic tests passed where the car failed.
 *
 * Other timing parameters (P1_MAX, P3_MIN, …) are accepted by [BackendChannel.applyConfig]
 * but not modelled (stated, not hidden: see [unmodelledConfig]). The capture shows they
 * matter too (P4_MIN=0 alone: 63.7 ms; with P1_MAX=1 and P3_MIN=1: 34.1 ms for 16 bytes);
 * that part is NOT reproduced here.
 *
 * Transmit policy defaults to the product [SsmRequestAllowlist]; [permissive] exists only
 * to push malformed requests into the virtual ECU in tests.
 */
class VirtualKLineBackend @JvmOverloads constructor(
    val ecu: VirtualSsmEcu,
    private val clock: Clock,
    private val sleeper: Sleeper,
    private val permissive: Boolean = false,
    private val lineModel: LineModel = LineModel(),
) : J2534Backend, TransmitPolicyProvider {
    override val name = "virtual-kline"

    /**
     * Transmit timing of the virtual line.
     *
     * [ecuMaxIdleInRequestMs] is an **ASSUMPTION, not a measurement**: the virtual ECU ignores
     * a request whose inter-byte idle time adds up to more than this. The real ECU's rule and
     * threshold are unknown; the capture only brackets it for this car (answered with ~25 ms
     * and ~30 ms of extra time, silent with ~76 ms). 50 ms sits between those observations.
     * Null switches the model off (every request is answered regardless of its timing).
     */
    data class LineModel(
        /** P4_MIN after connect in 0.5 ms units (J2534 default 10 = 5 ms). */
        val defaultP4MinHalfMs: Int = 10,
        val ecuMaxIdleInRequestMs: Long? = 50,
    )

    /** Requests the virtual ECU did not see as a frame because they were sent too slowly. */
    var requestsLostToSlowTransmit = 0
        private set

    /** Line time of the last transmit in ms (bytes + inter-byte P4_MIN). */
    var lastTransmitMs = 0L
        private set

    /** Pin 16 reading the virtual adapter reports (null: cannot measure). */
    var vbattMillivolts: Int? = 12_000

    /** Make [open] fail with this status (tests). */
    var failOpenWith: Int? = null

    var openCalls = 0
        private set
    var closeCalls = 0
        private set
    var channelCloseCalls = 0
        private set

    /** Payloads that reached the virtual line (after every policy). */
    val transmitted = mutableListOf<ByteArray>()

    /** SET_CONFIG parameters accepted without a line model (diagnostics). */
    val unmodelledConfig = mutableMapOf<Int, Int>()

    private var opened = false
    private var closed = false
    private var current: Channel? = null

    /** Receive diagnostics of the current or last channel. */
    var lastRxDiagnostics: KLineRxDiagnostics? = null
        private set

    override fun open() {
        openCalls++
        failOpenWith?.let { throw J2534Exception(it, "virtual open failure") }
        if (closed) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "backend closed")
        opened = true
    }

    override fun firmwareVersion(): String = "virtual-kline 0.1 (synthetic)"

    override fun readVbattMillivolts(): Int? = vbattMillivolts

    override fun supportsProtocol(protocolId: Int): Boolean = protocolId == J2534Protocol.ISO9141

    override fun transmitPolicy(protocolId: Int): TransmitPolicy = when {
        protocolId != J2534Protocol.ISO9141 -> TransmitPolicies.DENY_ALL
        permissive -> TransmitPolicies.PERMISSIVE_VIRTUAL_ONLY
        else -> TransmitPolicy { SsmRequestAllowlist.check(it.data) }
    }

    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        if (!opened || closed) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "backend not open")
        if (protocolId != J2534Protocol.ISO9141) throw J2534Exception(J2534Status.ERR_INVALID_PROTOCOL_ID, "ISO9141 only")
        if (baudRate != SsmKLine.BAUD) throw J2534Exception(J2534Status.ERR_INVALID_BAUDRATE, "SSM K-line runs at 4800 only")
        if (current != null) throw J2534Exception(J2534Status.ERR_CHANNEL_IN_USE, "one K-line channel")
        return Channel().also { current = it }
    }

    override fun close() {
        if (closed) return
        closed = true
        closeCalls++
        current?.close()
    }

    private inner class Channel : BackendChannel {
        override val protocolId = J2534Protocol.ISO9141
        private val framer = SsmRxFramer()
        private val pending = ArrayDeque<Pair<Long, ByteArray>>()
        private var linkDown = false
        private var closedCh = false
        private var p4MinHalfMs = lineModel.defaultP4MinHalfMs

        private fun checkUp() {
            if (closedCh) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
            if (linkDown) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "virtual link dropped")
        }

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
            checkUp()
            val idleMs = (msg.data.size - 1).coerceAtLeast(0) * p4MinHalfMs / 2L
            lastTransmitMs = (msg.data.size * SsmKLine.MS_PER_BYTE_X100 + 99) / 100L + idleMs
            sleeper.sleep(lastTransmitMs)
            transmitted += msg.data.copyOf()
            val maxIdle = lineModel.ecuMaxIdleInRequestMs
            if (maxIdle != null && idleMs > maxIdle) {
                // The bytes were on the line, but too spread out for the ECU to take them as one request.
                requestsLostToSlowTransmit++
                return
            }
            val now = clock.nowMs()
            when (val r = ecu.answer(msg.data)) {
                VirtualSsmEcu.Reply.Silent -> Unit
                VirtualSsmEcu.Reply.Disconnect -> linkDown = true
                is VirtualSsmEcu.Reply.Bytes -> r.chunks.forEachIndexed { i, c ->
                    pending.addLast(now + r.delayMs + i * r.gapMs to c)
                }
            }
        }

        override fun receive(timeoutMs: Int): PassThruMsg? {
            if (closedCh) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
            val deadline = clock.nowMs() + timeoutMs
            while (true) {
                while (pending.isNotEmpty() && pending.first().first <= clock.nowMs()) framer.feed(pending.removeFirst().second)
                framer.next()?.let { lastRxDiagnostics = framer.diagnostics(); return it }
                lastRxDiagnostics = framer.diagnostics()
                if (linkDown) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "virtual link dropped")
                val now = clock.nowMs()
                val nextAt = pending.firstOrNull()?.first
                if (nextAt != null && nextAt <= deadline) { sleeper.sleep(nextAt - now); continue }
                if (deadline > now) sleeper.sleep(deadline - now)
                return null
            }
        }

        override fun applyConfig(parameter: Int, value: Int): Int = when (parameter) {
            J2534Config.DATA_RATE -> if (value == SsmKLine.BAUD) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.PARITY -> if (value == J2534Config.NO_PARITY) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.DATA_BITS -> if (value == J2534Config.DATA_BITS_8) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
            J2534Config.LOOPBACK -> J2534Status.STATUS_NOERROR // emulated by the device layer
            J2534Config.P4_MIN -> if (value in 0..0xFFFF) { p4MinHalfMs = value; J2534Status.STATUS_NOERROR } else J2534Status.ERR_INVALID_IOCTL_VALUE
            else -> { unmodelledConfig[parameter] = value; J2534Status.STATUS_NOERROR }
        }

        /**
         * Drops what has already arrived (up to now) and any partial frame. Bytes the ECU puts
         * on the line later are not affected: a real adapter cannot drop data it has not
         * received yet (PR #52 review P1-2; earlier versions also dropped future bytes).
         */
        override fun clearRx() {
            val now = clock.nowMs()
            pending.removeAll { it.first <= now }
            framer.clear()
        }

        override fun close() {
            if (closedCh) return
            closedCh = true
            channelCloseCalls++
            pending.clear()
            if (current === this) current = null
        }
    }
}
