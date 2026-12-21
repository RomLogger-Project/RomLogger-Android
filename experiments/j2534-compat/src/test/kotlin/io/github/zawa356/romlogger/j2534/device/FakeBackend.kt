package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.kline.VirtualClock

/** Scriptable backend for device-layer tests: queued RX messages, recorded TX, counters. */
class FakeBackend(
    private val clock: VirtualClock,
    private val protocols: Set<Int> = setOf(J2534Protocol.ISO9141, J2534Protocol.ISO15765, J2534Protocol.CAN),
    var policy: TransmitPolicy? = TransmitPolicies.PERMISSIVE_VIRTUAL_ONLY,
) : J2534Backend, TransmitPolicyProvider {
    override val name = "fake"
    var openFails: J2534Exception? = null
    var closeThrows = false
    var vbatt: Int? = 12_345
    var openCalls = 0
    var closeCalls = 0
    val channels = mutableListOf<Ch>()

    override fun open() { openCalls++; openFails?.let { throw it } }
    override fun firmwareVersion() = "fake-fw 1.0"
    override fun readVbattMillivolts() = vbatt
    override fun supportsProtocol(protocolId: Int) = protocolId in protocols
    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        if (baudRate == 1234) throw J2534Exception(J2534Status.ERR_INVALID_BAUDRATE, "bad baud")
        return Ch(protocolId).also { channels += it }
    }
    override fun transmitPolicy(protocolId: Int): TransmitPolicy = policy ?: TransmitPolicies.DENY_ALL
    override fun close() { closeCalls++; if (closeThrows) throw IllegalStateException("boom") }

    inner class Ch(override val protocolId: Int) : BackendChannel {
        /** (availableAtMs, msg) */
        val rx = ArrayDeque<Pair<Long, PassThruMsg>>()
        val tx = mutableListOf<PassThruMsg>()
        val applied = mutableListOf<Pair<Int, Int>>()
        var transmitFails: J2534Exception? = null
        var receiveFails: J2534Exception? = null
        var applyResult = J2534Status.STATUS_NOERROR
        var fcResult = J2534Status.STATUS_NOERROR
        val fcStarted = mutableListOf<Int>()
        val fcStopped = mutableListOf<Int>()
        var closeCalls = 0
        var clearRxCalls = 0
        var closeThrows = false

        fun queue(vararg data: Int, at: Long = clock.now) {
            rx.addLast(at to PassThruMsg(protocolId, data = ByteArray(data.size) { data[it].toByte() }))
        }

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) { transmitFails?.let { throw it }; tx += msg }
        override fun receive(timeoutMs: Int): PassThruMsg? {
            receiveFails?.let { throw it }
            val deadline = clock.now + timeoutMs
            val head = rx.firstOrNull()
            if (head != null && head.first <= deadline) {
                if (head.first > clock.now) clock.advance(head.first - clock.now)
                return rx.removeFirst().second
            }
            clock.advance(timeoutMs.toLong())
            return null
        }
        override fun applyConfig(parameter: Int, value: Int): Int { applied += parameter to value; return applyResult }
        override fun startFlowControlFilter(filterId: Int, mask: PassThruMsg, pattern: PassThruMsg, flowControl: PassThruMsg): Int {
            if (fcResult == J2534Status.STATUS_NOERROR) fcStarted += filterId
            return fcResult
        }
        override fun stopFlowControlFilter(filterId: Int) { fcStopped += filterId }
        override fun clearRx() { clearRxCalls++; rx.clear() }
        override fun close() { closeCalls++; if (closeThrows) throw IllegalStateException("ch boom") }
    }
}
