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
 * tests). The line model is minimal: transmit takes ~2.08 ms per byte, the ECU answer
 * arrives in the chunks and at the times the ECU chose. Timing parameters are accepted
 * by [BackendChannel.applyConfig] but not modelled (stated, not hidden: see
 * [unmodelledConfig]).
 *
 * Transmit policy defaults to the product [SsmRequestAllowlist]; [permissive] exists only
 * to push malformed requests into the virtual ECU in tests.
 */
class VirtualKLineBackend @JvmOverloads constructor(
    val ecu: VirtualSsmEcu,
    private val clock: Clock,
    private val sleeper: Sleeper,
    private val permissive: Boolean = false,
) : J2534Backend, TransmitPolicyProvider {
    override val name = "virtual-kline"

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

        private fun checkUp() {
            if (closedCh) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
            if (linkDown) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "virtual link dropped")
        }

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
            checkUp()
            sleeper.sleep((msg.data.size * SsmKLine.MS_PER_BYTE_X100 + 99) / 100L)
            transmitted += msg.data.copyOf()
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
