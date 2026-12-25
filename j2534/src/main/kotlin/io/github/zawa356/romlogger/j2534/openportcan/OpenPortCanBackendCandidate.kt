package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.device.TransmitPolicyProvider
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Candidate [J2534Backend] for CAN / ISO15765 over an [OpenPortCanWire] (Issue #50, J2-B).
 *
 * **Research candidate — it has never talked to an adapter.** It is built on a
 * [FakeOpenPortCanAdapter] ([overFake]) or on the byte-level [OpenPortUsbCanWire] ([overUsb]),
 * which brings its own write guard and opens channels only while no vehicle is connected, or in
 * its vehicle mode ([overVehicle], used by the product) only inside the voltage window. The
 * constructor that takes any wire is private, and nothing here refers to the product's
 * `OpenPortSession`.
 *
 * Modelled choice: **segmentation is done by the adapter**, not by the host. That is what
 * the public sources say about OpenPort 2.0 (see `docs/research/j2534-compat/openport-can.md`
 * §3); it is unconfirmed on our own hardware. Consequently this class does not use
 * `IsoTpLink` itself — the host side only
 * - validates what it hands over (protocol, id width, sizes, bit rate, flags),
 * - installs a pass-all adapter filter on a raw CAN channel (the adapter reports nothing
 *   without a filter; J2534 pass/block filtering stays in the device layer) and forwards
 *   FLOW_CONTROL filters,
 * - turns adapter records into J2534 messages: transmit indication, START_OF_MESSAGE, and
 *   the message parts concatenated into one message.
 *
 * Not offered because the adapter behaviour is unconfirmed (explicit errors, no pretence):
 * LOOPBACK = 1, CAN_ID_BOTH, ISO15765 extended addressing.
 *
 * As a [TransmitPolicyProvider] it states the read-only [Obd2ReadOnlyPolicy] for both
 * protocols; `PassThruDevice` enforces it before anything reaches the wire.
 */
class OpenPortCanBackendCandidate private constructor(
    private val wire: OpenPortCanWire,
    private val options: Options,
    override val name: String,
    private val policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
) : J2534Backend, TransmitPolicyProvider {

    data class Options(
        /** Checked on the host: the sources say the adapter does not check the bit rate itself. */
        val supportedBitRates: Set<Int> = setOf(125_000, 250_000, 500_000),
        /** Adapter transmit budget when the caller passes timeout 0 (the adapter needs a positive one). */
        val defaultTransmitBudgetMs: Int = 1_000,
    )

    private val channels = CopyOnWriteArrayList<WireChannel>()
    private var identification = ""

    @Volatile
    private var opened = false

    override fun transmitPolicy(protocolId: Int): TransmitPolicy = policy

    override fun open() {
        identification = wire.open()
        opened = true
    }

    override fun firmwareVersion(): String = identification

    override fun readVbattMillivolts(): Int? = wire.readBatteryMillivolts()

    override fun supportsProtocol(protocolId: Int): Boolean =
        protocolId == J2534Protocol.CAN || protocolId == J2534Protocol.ISO15765

    override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel {
        if (!opened) throw J2534Exception(J2534Status.ERR_DEVICE_NOT_CONNECTED, "backend not open")
        if (!supportsProtocol(protocolId)) {
            throw J2534Exception(J2534Status.ERR_NOT_SUPPORTED, "$name does not implement ${J2534Protocol.name(protocolId)}")
        }
        if (flags and J2534ConnectFlags.CAN_29BIT_ID.inv() != 0) {
            throw J2534Exception(J2534Status.ERR_INVALID_FLAGS, "connect flags 0x%X: only CAN_29BIT_ID is modelled (CAN_ID_BOTH unconfirmed)".format(flags))
        }
        if (baudRate !in options.supportedBitRates) {
            throw J2534Exception(J2534Status.ERR_INVALID_BAUDRATE, "bit rate $baudRate not in ${options.supportedBitRates}")
        }
        wire.openChannel(protocolId, flags, baudRate)
        val extended = flags and J2534ConnectFlags.CAN_29BIT_ID != 0
        try {
            if (protocolId == J2534Protocol.CAN) {
                val zero = ByteArray(J2534CanData.ID_BYTES)
                wire.startFilter(protocolId, J2534Filter.PASS_FILTER, if (extended) J2534TxFlags.CAN_29BIT_ID else 0, zero, zero, null)
            }
        } catch (e: J2534Exception) {
            runCatching { wire.closeChannel(protocolId) }
            throw e
        }
        return WireChannel(protocolId, baudRate, extended).also { channels += it }
    }

    override fun close() {
        opened = false
        for (c in channels) c.close()
        channels.clear()
        wire.close()
    }

    private inner class WireChannel(
        override val protocolId: Int,
        private val baudRate: Int,
        private val extended: Boolean,
    ) : BackendChannel {
        private val fcFilters = HashMap<Int, Int>() // device filter id → adapter filter id

        /** Joins message parts when the wire does not; same rules as on the USB path. */
        private val assembler = OpenPortCanAssembler(protocolId).takeIf { protocolId == J2534Protocol.ISO15765 && !wire.deliversWholeMessages }

        @Volatile
        private var closed = false

        override fun transmit(msg: PassThruMsg, timeoutMs: Int) {
            checkOpen()
            // Defence in depth: the device layer already checked this; the backend refuses on its own too.
            policy.check(msg)?.let { throw J2534Exception(J2534Status.ERR_INVALID_MSG, "transmit policy: $it") }
            if (msg.protocolId != protocolId) {
                throw J2534Exception(J2534Status.ERR_MSG_PROTOCOL_ID, "message protocol ${J2534Protocol.name(msg.protocolId)} on a ${J2534Protocol.name(protocolId)} channel")
            }
            if (msg.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) {
                throw J2534Exception(J2534Status.ERR_NOT_SUPPORTED, "ISO15765 extended addressing is not modelled")
            }
            val iso = protocolId == J2534Protocol.ISO15765
            val payloadSize = msg.data.size - J2534CanData.ID_BYTES
            if (payloadSize < (if (iso) 1 else 0) || payloadSize > (if (iso) MAX_ISOTP_PAYLOAD else CanFrame.MAX_DLC)) {
                throw J2534Exception(J2534Status.ERR_INVALID_MSG, "message of ${msg.data.size} bytes does not fit ${J2534Protocol.name(protocolId)}")
            }
            val ext = msg.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
            if (ext != extended) {
                throw J2534Exception(J2534Status.ERR_INVALID_MSG, "${if (ext) "29" else "11"}-bit message on a channel connected for ${if (extended) "29" else "11"}-bit ids")
            }
            J2534CanData.checkId(J2534CanData.readId(msg.data), ext)
            assembler?.abandonPartials()
            wire.transmit(protocolId, msg.txFlags, msg.data, if (timeoutMs > 0) timeoutMs else options.defaultTransmitBudgetMs)
        }

        override fun receive(timeoutMs: Int): PassThruMsg? {
            checkOpen()
            val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0) * 1_000_000L
            while (true) {
                val leftMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                val r = wire.poll(protocolId, leftMs.toInt()) ?: return null
                toMessage(r)?.let { return it }
                if (System.nanoTime() >= deadline) return null
            }
        }

        /** One adapter record → at most one J2534 message (null while a message is still incomplete). */
        private fun toMessage(reported: OpenPortCanRecord): PassThruMsg? {
            if (reported.protocolId != protocolId || reported.data.size < J2534CanData.ID_BYTES) return null
            val r = (if (assembler == null) reported else assembler.accept(asEvent(reported))) ?: return null
            val ext = if (r.extendedId) J2534RxStatus.CAN_29BIT_ID else 0
            val ts = (r.timestampUs and 0xFFFF_FFFFL).let { if (it == 0L) 1L else it }
            fun msg(status: Int, data: ByteArray) = PassThruMsg(protocolId, status or ext, 0, ts, data)
            return when (r.kind) {
                Kind.RAW_FRAME -> msg(0, r.data)
                Kind.TX_DONE -> msg(J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION, r.data.copyOfRange(0, J2534CanData.ID_BYTES))
                Kind.MESSAGE_START -> msg(J2534RxStatus.START_OF_MESSAGE, r.data.copyOfRange(0, J2534CanData.ID_BYTES))
                Kind.MESSAGE_END -> msg(0, r.data)
                Kind.MESSAGE_PART -> null // never left over by the assembler
            }
        }

        private fun asEvent(r: OpenPortCanRecord): OpenPortCanEvent.Record {
            val status = when (r.kind) {
                Kind.RAW_FRAME, Kind.MESSAGE_PART -> OpenPortCanAssembler.DATA
                Kind.TX_DONE -> OpenPortCanAssembler.TX_DONE
                Kind.MESSAGE_START -> OpenPortCanAssembler.START
                Kind.MESSAGE_END -> OpenPortCanAssembler.END
            }
            return OpenPortCanEvent.Record(protocolId, status or (if (r.extendedId) OpenPortCanAssembler.STATUS_29BIT else 0), r.timestampUs, r.data)
        }

        override fun applyConfig(parameter: Int, value: Int): Int = when (parameter) {
            // Echo of own transmissions through this adapter is unconfirmed → not offered.
            J2534Config.LOOPBACK -> if (value == 0) J2534Status.STATUS_NOERROR else J2534Status.ERR_NOT_SUPPORTED
            J2534Config.DATA_RATE -> if (value == baudRate) J2534Status.STATUS_NOERROR else J2534Status.ERR_NOT_SUPPORTED
            J2534Config.ISO15765_BS, J2534Config.ISO15765_STMIN, J2534Config.BS_TX, J2534Config.STMIN_TX, J2534Config.ISO15765_WFT_MAX ->
                if (protocolId != J2534Protocol.ISO15765) {
                    J2534Status.ERR_NOT_SUPPORTED
                } else {
                    try {
                        wire.setConfig(protocolId, parameter, value)
                        J2534Status.STATUS_NOERROR
                    } catch (e: J2534Exception) {
                        e.status
                    }
                }
            else -> J2534Status.ERR_NOT_SUPPORTED
        }

        override fun startFlowControlFilter(filterId: Int, mask: PassThruMsg, pattern: PassThruMsg, flowControl: PassThruMsg): Int {
            if (closed) return J2534Status.ERR_INVALID_CHANNEL_ID
            if (protocolId != J2534Protocol.ISO15765) return J2534Status.ERR_NOT_SUPPORTED
            for (m in listOf(mask, pattern, flowControl)) {
                if (m.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) return J2534Status.ERR_NOT_SUPPORTED
                if (m.data.size != J2534CanData.ID_BYTES) return J2534Status.ERR_INVALID_MSG
            }
            if ((flowControl.txFlags and J2534TxFlags.CAN_29BIT_ID != 0) != extended) return J2534Status.ERR_INVALID_MSG
            return try {
                fcFilters[filterId] = wire.startFilter(protocolId, J2534Filter.FLOW_CONTROL_FILTER, flowControl.txFlags, mask.data, pattern.data, flowControl.data)
                J2534Status.STATUS_NOERROR
            } catch (e: J2534Exception) {
                e.status
            }
        }

        override fun stopFlowControlFilter(filterId: Int) {
            val adapterId = fcFilters.remove(filterId) ?: return
            try {
                wire.stopFilter(protocolId, adapterId)
            } catch (e: J2534Exception) {
                throw IllegalStateException(e.message, e)
            }
        }

        /** No adapter command for this is confirmed, so the host reads the channel empty (bounded). */
        override fun clearRx() {
            assembler?.abandonPartials()
            try {
                var n = 0
                while (n++ < MAX_DRAIN_RECORDS) toMessage(wire.poll(protocolId, 0) ?: break) // dropped, but still tracked
            } catch (_: J2534Exception) {
                // link gone: the next transmit/receive reports it
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            fcFilters.clear()
            runCatching { wire.closeChannel(protocolId) }
        }

        private fun checkOpen() {
            if (closed) throw J2534Exception(J2534Status.ERR_INVALID_CHANNEL_ID, "channel closed")
        }
    }

    companion object {
        /** Product path: [wire] in vehicle mode; [policy] must be the one the wire was given. */
        @JvmSynthetic
        internal fun overVehicle(wire: OpenPortUsbCanWire, policy: TransmitPolicy): OpenPortCanBackendCandidate {
            require(wire.mode == OpenPortUsbCanWire.Mode.VEHICLE_READ_ONLY) { "not a vehicle wire" }
            return OpenPortCanBackendCandidate(wire, Options(supportedBitRates = setOf(OpenPortUsbCanWire.VEHICLE_BIT_RATE)), "openport-can(vehicle)", policy)
        }

        private const val MAX_ISOTP_PAYLOAD = 4095
        private const val MAX_DRAIN_RECORDS = 4096

        /** On the synthetic adapter. */
        @JvmStatic
        @JvmOverloads
        fun overFake(fake: FakeOpenPortCanAdapter, options: Options = Options()): OpenPortCanBackendCandidate =
            OpenPortCanBackendCandidate(fake, options, "openport-can-candidate(fake wire)")

        /** On any wire of this module's tests; not public so that no other wire can reach an adapter. */
        @JvmSynthetic
        internal fun overParts(wire: OpenPortCanWire): OpenPortCanBackendCandidate =
            OpenPortCanBackendCandidate(wire, Options(), "openport-can-candidate(test wire)")

        /** On the USB byte form (unconfirmed on hardware). Sending also needs the wire's own mode to allow it. */
        @JvmStatic
        @JvmOverloads
        fun overUsb(wire: OpenPortUsbCanWire, options: Options = Options()): OpenPortCanBackendCandidate =
            OpenPortCanBackendCandidate(wire, options, "openport-can-candidate(usb, unconfirmed)")
    }
}
