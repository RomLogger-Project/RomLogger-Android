package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortCloseAck
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol.CAN
import io.github.zawa356.romlogger.j2534.api.J2534Protocol.ISO15765
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.kline.UsbBulkIoFactory
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanCommandGuard
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanDialect
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanGuardIo
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire

/**
 * The `can-adapter` mode, independent of Android: items a1–a6 and the reopen part of a8 of
 * `docs/research/j2534-compat/openport-can.md` §8 (a), on an adapter that is **not** connected to
 * a vehicle. Both sessions are always closed.
 *
 * Nothing is ever transmitted (a7): the wire runs in [OpenPortUsbCanWire.Mode.NO_TRANSMIT], and
 * a second no-transmit guard sits directly on the USB pipe and counts what passed. No channel is
 * opened when pin 16 is unreadable or above [OpenPortSession.VEHICLE_ABSENT_MAX_MV]; the wire
 * reads it again before each channel.
 *
 * An item the adapter refuses is recorded and the run goes on; once the link itself is unusable
 * the remaining items are NOT_RUN and only the reopen is still tried.
 */
class CanAdapterProbe(private val hasPermission: Boolean, private val ioFactory: UsbBulkIoFactory, private val clock: Clock) {

    data class Step(val item: String, val name: String, val result: String, val detail: String, val ms: Long) {
        fun toJson(): String = Json.obj(
            "type" to "step", "mode" to MODE, "item" to item, "name" to name, "result" to result, "detail" to detail, "ms" to ms,
        )
    }

    data class Result(
        val result: String,
        val steps: List<Step>,
        val firmware: String?,
        val pin16Millivolts: Int?,
        /** D1: null when no session got that far. */
        val adapterNumbersReplies: Boolean?,
        /** Cleanup acknowledgements of each closed session, e.g. "ata=ACKED". */
        val closeAcks: List<String>,
        val closeConfirmed: Boolean,
        val sentCommands: Map<String, Int>,
        val refusedWrites: Int,
        val receivedRecords: Int,
        val droppedRecords: Map<String, Int>,
        val strayReplies: Int,
        val noiseBytes: Long,
        val lastError: String?,
    ) {
        /** Steps go out as their own lines (a logcat line is limited to about 4 KB). */
        fun summaryJson(): String = Json.obj(
            "type" to "summary", "mode" to MODE, "result" to result,
            "firmware" to firmware, "pin16_mV" to pin16Millivolts,
            "dialect" to DIALECT.name, "reply_numbers_echoed" to adapterNumbersReplies,
            "steps_pass" to steps.count { it.result == PASS }, "steps_fail" to steps.count { it.result == FAIL },
            "steps_not_run" to steps.count { it.result == NOT_RUN },
            "close" to closeAcks, "close_confirmed" to closeConfirmed,
            "sent" to sentCommands, "refused_by_guard" to refusedWrites,
            "transmit_commands" to sentCommands.filterKeys { it.startsWith("att") }.values.sum(),
            "received_records" to receivedRecords, "dropped_records" to droppedRecords,
            "stray_replies" to strayReplies, "noise_bytes" to noiseBytes,
            "last_error" to lastError,
        )
    }

    private val steps = mutableListOf<Step>()
    private val guards = mutableListOf<OpenPortCanGuardIo>()
    private val closeAcks = mutableListOf<String>()
    private var allAcked = true
    private var onStep: (Step) -> Unit = {}
    private var firmware: String? = null
    private var pin16: Int? = null
    private var numbersReplies: Boolean? = null
    private var received = 0
    private val dropped = LinkedHashMap<String, Int>()
    private var stray = 0
    private var noise = 0L
    private var lastError: String? = null

    private val wire = OpenPortUsbCanWire(
        UsbBulkIoFactory { OpenPortCanGuardIo(ioFactory.open(), OpenPortCanCommandGuard(DIALECT, allowTransmit = false)).also { guards += it } },
        clock, OpenPortUsbCanWire.Mode.NO_TRANSMIT, dialect = DIALECT,
    )

    /** An answer of the adapter that is not what the item expects. */
    private class Unexpected(message: String) : Exception(message)

    /** Runs once; [report] gets each step as it finishes. */
    fun run(report: (Step) -> Unit = {}): Result {
        onStep = report
        if (!hasPermission) {
            lastError = "this app has no USB permission for 0403:cc4d; not requested (see harness.md)"
            return result(BLOCKED_NO_PERMISSION)
        }
        var adapterOnly = false
        try {
            adapterOnly = session("a1") { channelItems() }
            // Also after a failed first session: whether a fresh start recovers is part of a8.
            if (adapterOnly) adapterOnly = session("a8") {}
        } finally {
            wire.close()
        }
        val refused = guards.sumOf { it.refusedWrites }
        return result(when {
            wire.vehicleSuspected || (pin16 ?: 0) > OpenPortSession.VEHICLE_ABSENT_MAX_MV -> STOPPED_VEHICLE_VOLTAGE
            refused > 0 -> STOPPED_GUARD
            !adapterOnly -> STOPPED
            steps.all { it.result == PASS } && allAcked -> PASS
            else -> FAIL
        })
    }

    /** Opens and identifies ([item]), runs [body], closes. False when the run must end here. */
    private fun session(item: String, body: () -> Unit): Boolean {
        val pipesBefore = guards.size
        try {
            val opened = step(item, "open: identify, close all", always = true) {
                val fw = wire.open()
                val before = firmware
                firmware = fw
                if (before != null && before != fw) throw Unexpected("firmware text changed")
                fw
            }
            if (!opened) return false
            val safe = step(item, "pin 16 says no vehicle", always = true) {
                val mv = wire.readBatteryMillivolts()
                pin16 = mv
                if (mv == null) throw Unexpected("unreadable")
                if (mv > OpenPortSession.VEHICLE_ABSENT_MAX_MV) throw Unexpected("$mv mV: a vehicle may be connected")
                "$mv mV"
            }
            if (!safe) return false
            body()
            return !wire.vehicleSuspected
        } finally {
            closeSession(pipeOpened = guards.size > pipesBefore)
        }
    }

    private fun closeSession(pipeOpened: Boolean) {
        val d = wire.diagnostics()
        wire.close()
        if (!pipeOpened) return // nothing was opened, so there is no close to report
        numbersReplies = d.adapterNumbersReplies || numbersReplies == true
        d.droppedRecords.forEach { (k, n) -> dropped.merge(k, n, Int::plus) }
        stray += d.strayReplies
        noise += d.noiseBytes
        closeAcks += wire.closeReport.entries.joinToString(" ") { "${it.key}=${it.value}" }
        if (wire.closeReport.values.any { it != OpenPortCloseAck.ACKED }) allAcked = false
    }

    private fun channelItems() {
        for ((protocol, name) in listOf(CAN to "CAN", ISO15765 to "ISO15765")) {
            step("a2", "$name 500k: open, close, still answering") {
                wire.openChannel(protocol, 0, BIT_RATE)
                wire.closeChannel(protocol)
                answering()
            }
        }
        val both = step("a2", "CAN and ISO15765 together") {
            wire.openChannel(CAN, 0, BIT_RATE)
            wire.openChannel(ISO15765, 0, BIT_RATE)
            "both open"
        }
        if (both) {
            for ((protocol, name) in listOf(CAN to "CAN", ISO15765 to "ISO15765")) {
                step("a3", "second open of $name is refused") {
                    try {
                        wire.openChannel(protocol, 0, BIT_RATE)
                    } catch (e: J2534Exception) {
                        if (e.status != S.ERR_CHANNEL_IN_USE) throw e
                        return@step S.name(e.status)
                    }
                    throw Unexpected("the adapter accepted it")
                }
            }
            step("a4", "CAN pass-all filter, a6: nothing received") {
                val id = wire.startFilter(CAN, J2534Filter.PASS_FILTER, 0, ZERO, ZERO, null)
                val waited = expectSilence(CAN)
                wire.stopFilter(CAN, id)
                "filter id $id; $waited"
            }
            step("a4", "ISO15765 flow control filter 7E8/7E0, a6: nothing received") {
                val id = wire.startFilter(
                    ISO15765, J2534Filter.FLOW_CONTROL_FILTER, J2534TxFlags.ISO15765_FRAME_PAD,
                    ID_MASK, J2534CanData.build(0x7E8), J2534CanData.build(0x7E0),
                )
                val waited = expectSilence(ISO15765)
                wire.stopFilter(ISO15765, id)
                "filter id $id; $waited"
            }
            for ((parameter, setting) in SETTINGS) step("a5", "${setting.first}: read, write, read back, restore") {
                val before = wire.readConfig(ISO15765, parameter)
                wire.setConfig(ISO15765, parameter, setting.second)
                val after = wire.readConfig(ISO15765, parameter)
                // The setting lives only as long as the channel; restoring is a second write test.
                if (OpenPortCanCommandGuard.isSettingValue(parameter, before)) wire.setConfig(ISO15765, parameter, before)
                if (after != setting.second) throw Unexpected("default $before, wrote ${setting.second}, read $after")
                "default $before, wrote and read $after"
            }
        } else {
            for (item in listOf("a3", "a4", "a5", "a6")) note(Step(item, "needs both channels", NOT_RUN, "", 0))
        }
        step("a2", "close all open channels, still answering") {
            wire.closeChannel(CAN)
            wire.closeChannel(ISO15765)
            answering()
        }
    }

    /** D7: a closed channel must not leave the adapter mute. */
    private fun answering(): String {
        val mv = wire.readBatteryMillivolts() ?: throw Unexpected("no voltage after the close")
        if (wire.vehicleSuspected) throw Unexpected("$mv mV: a vehicle may be connected")
        return "pin 16 $mv mV"
    }

    private fun expectSilence(protocol: Int): String {
        val t0 = clock.nowMs()
        val r = wire.poll(protocol, SILENCE_MS)
        if (r != null) { received++; throw Unexpected("a record arrived: ${r.kind}, ${r.data.size} bytes") }
        return "0 records in ${clock.nowMs() - t0} ms"
    }

    /** Runs one item. True when it passed. [always]: also before the wire is usable or cleared. */
    private fun step(item: String, name: String, always: Boolean = false, block: () -> String): Boolean {
        if (!always && (!wire.usable || wire.vehicleSuspected)) {
            note(Step(item, name, NOT_RUN, "link not usable", 0))
            return false
        }
        val t0 = clock.nowMs()
        val (result, detail) = try {
            PASS to block()
        } catch (e: J2534Exception) {
            FAIL to (e.message ?: S.name(e.status))
        } catch (e: Unexpected) {
            FAIL to e.message.orEmpty()
        }
        if (result == FAIL) lastError = "$item $name: $detail"
        note(Step(item, name, result, detail, clock.nowMs() - t0))
        return result == PASS
    }

    private fun note(s: Step) {
        steps += s
        onStep(s)
    }

    private fun result(result: String): Result {
        val sent = LinkedHashMap<String, Int>()
        for (g in guards) g.sentCounts.forEach { (k, n) -> sent.merge(k, n, Int::plus) }
        return Result(
            result, steps.toList(), firmware, pin16, numbersReplies, closeAcks.toList(), closeAcks.isNotEmpty() && allAcked,
            sent, guards.sumOf { it.refusedWrites }, received, dropped, stray, noise, lastError,
        )
    }

    companion object {
        const val MODE = "can-adapter"
        const val PASS = "PASS"
        const val FAIL = "FAIL"
        const val NOT_RUN = "NOT_RUN"
        const val STOPPED = "STOPPED"
        const val STOPPED_GUARD = "STOPPED_GUARD"
        const val STOPPED_VEHICLE_VOLTAGE = "STOPPED_VEHICLE_VOLTAGE"
        const val BLOCKED_NO_PERMISSION = "BLOCKED_NO_PERMISSION"
        private val DIALECT = OpenPortCanDialect.NUMBERED
        private const val BIT_RATE = 500_000
        private const val SILENCE_MS = 500
        private val ZERO = ByteArray(4)
        private val ID_MASK = ByteArray(4) { -1 }

        /** Parameter → name and a test value unlikely to be the default. */
        private val SETTINGS = linkedMapOf(
            J2534Config.ISO15765_BS to ("ISO15765_BS" to 8),
            J2534Config.ISO15765_STMIN to ("ISO15765_STMIN" to 10),
            J2534Config.BS_TX to ("BS_TX" to 8),
            J2534Config.STMIN_TX to ("STMIN_TX" to 10),
            J2534Config.ISO15765_WFT_MAX to ("ISO15765_WFT_MAX" to 2),
        )
    }
}
