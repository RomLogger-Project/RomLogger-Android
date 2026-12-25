package io.github.zawa356.romlogger.j2534lab

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Backend
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.device.TransmitPolicyProvider
import io.github.zawa356.romlogger.j2534.elm327.Elm327ManufacturerSource
import io.github.zawa356.romlogger.j2534.elm327.Elm327MeasurementSource
import io.github.zawa356.romlogger.j2534.elm327.Elm327Obd2Transport
import io.github.zawa356.romlogger.j2534.elm327.Elm327Policies
import io.github.zawa356.romlogger.j2534.elm327.Elm327Protocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu.Fault
import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinition
import io.github.zawa356.romlogger.j2534.maker.SyntheticManufacturerVehicle
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2Value
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.PassThruObd2Transport
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.ssm.SsmJ2534Init
import io.github.zawa356.romlogger.j2534.ssm.SsmJ2534MissingReasons
import io.github.zawa356.romlogger.j2534.ssm.SsmOverJ2534
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist

/** Outcome of one synthetic case. [detail] is short, safe-to-log text (synthetic data only). */
data class CaseResult(val name: String, val pass: Boolean, val millis: Double, val detail: String) {
    fun toJson(): String = Json.obj(
        "type" to "case", "mode" to "synthetic", "case" to name,
        "result" to if (pass) "PASS" else "FAIL", "ms" to Math.round(millis * 100) / 100.0, "detail" to detail,
    )
}

data class SuiteResult(val cases: List<CaseResult>, val totalMillis: Double, val runtime: String) {
    val passed: Int get() = cases.count { it.pass }
    val failed: Int get() = cases.size - passed
    val allPass: Boolean get() = cases.isNotEmpty() && failed == 0

    fun summaryJson(): String = Json.obj(
        "type" to "summary", "mode" to "synthetic", "result" to if (allPass) "PASS" else "FAIL",
        "cases" to cases.size, "passed" to passed, "failed" to failed,
        "failed_cases" to cases.filter { !it.pass }.map { it.name },
        "total_ms" to Math.round(totalMillis * 100) / 100.0, "runtime" to runtime,
        "data" to "SYNTHETIC (virtual backends only; no USB, no adapter, no vehicle)",
    )
}

/**
 * Runs the :j2534-compat API end to end against its virtual backends only. No Android type,
 * no USB, no I/O besides in-process threads of the virtual CAN ECU, so the very same code is
 * executed by JVM unit tests and by HarnessActivity on ART.
 *
 * Cases:
 * - K-line: PassThruDevice + VirtualKLineBackend + VirtualSsmEcu, driven by SsmOverJ2534
 *   (SSM init, address reads, fault injection: silence, unsupported address, wrong length,
 *   garbage/split delivery, disconnect) and raw PassThru calls (allowlist refusal).
 * - CAN: PassThruDevice + VirtualCanBackend (+ read-only OBD-II policy) + VirtualObd2Ecu,
 *   driven by Obd2Client over PassThruObd2Transport (mode 01 / mode 09 over ISO15765) and
 *   allowlist refusals (mode 04, UDS 0x27).
 * - ELM327: Elm327Session over VirtualElm327: OBD-II reads on CAN and K-line, a clone's quirks,
 *   the echo check against lost input characters, damaged and missing answers.
 * - Manufacturer reads (0x22 / 0x21) over the same: several units, multi-frame record, refusal.
 * - Device: refused-by-design calls (programming voltage, periodic messages).
 */
class SyntheticSuite(private val runtime: String = System.getProperty("java.vm.name") ?: "unknown") {

    fun run(onCase: (CaseResult) -> Unit = {}): SuiteResult {
        val t0 = System.nanoTime()
        val out = mutableListOf<CaseResult>()
        for ((name, body) in cases()) {
            val c0 = System.nanoTime()
            val r = try {
                val detail = body()
                CaseResult(name, true, ms(c0), detail)
            } catch (e: AssertionError) {
                CaseResult(name, false, ms(c0), "assert: ${e.message}")
            } catch (e: Exception) {
                CaseResult(name, false, ms(c0), "${e.javaClass.simpleName}: ${e.message}")
            }
            out += r
            onCase(r)
        }
        return SuiteResult(out, ms(t0), runtime)
    }

    private fun ms(start: Long) = (System.nanoTime() - start) / 1_000_000.0

    private fun check(cond: Boolean, msg: () -> String) { if (!cond) throw AssertionError(msg()) }

    // ---- K-line / SSM2 ----------------------------------------------------------------------

    private class KLine {
        val clock = VirtualClock()
        val ecu = VirtualSsmEcu()
        val backend = VirtualKLineBackend(ecu, clock, clock)
        val api = PassThruDevice(BackendFactory { backend }, clock)
        fun client(opts: SsmOverJ2534.Options = SsmOverJ2534.Options()): SsmOverJ2534 =
            SsmOverJ2534(api, clock, opts).also {
                val st = it.open()
                if (st != S.STATUS_NOERROR) throw AssertionError("open: ${S.name(st)} ${it.lastErrorText}")
            }
    }

    private fun klineCase(body: (KLine) -> String): () -> String = {
        val k = KLine()
        try { body(k) } finally {
            // Never leave the virtual adapter open, whatever happened (close is idempotent).
            k.backend.close()
        }
    }

    private fun cases(): List<Pair<String, () -> String>> = listOf(
        "kline.ssm_init" to klineCase { k ->
            val c = k.client()
            val init = c.init()
            check(init is SsmJ2534Init.Ok) { "init: $init" }
            val romId = (init as SsmJ2534Init.Ok).response.romIdHex()
            check(romId == "005E5E5E5E") { "romId $romId" }
            c.close()
            "romId=$romId (synthetic)"
        },
        "kline.ssm_read" to klineCase { k ->
            val c = k.client()
            val p = c.read(listOf(RPM, COOLANT, THROTTLE))
            check(p.of("rpm")?.value == 2000.0) { "rpm ${p.of("rpm")}" }
            check(p.of("coolant")?.value == 85.0) { "coolant ${p.of("coolant")}" }
            val thr = p.of("throttle")?.value
            check(thr != null && kotlin.math.abs(thr - 20.0) < 0.01) { "throttle $thr" }
            check(p.errors.isEmpty()) { "errors ${p.errors}" }
            c.close()
            "rpm=2000 coolant=85 throttle=%.2f echoesSkipped=%d".format(thr, c.echoesSkipped)
        },
        "kline.fault_no_reply_is_missing_not_zero" to klineCase { k ->
            val c = k.client()
            k.ecu.inject(Fault.NO_REPLY, Fault.NO_REPLY, Fault.NO_REPLY, Fault.NO_REPLY)
            val p = c.read(listOf(RPM, COOLANT))
            check(p.values.all { it.value == null && it.missingReason == SsmMissingReasons.NO_RESPONSE }) { p.toString() }
            c.close()
            "all ${SsmMissingReasons.NO_RESPONSE}, value=null"
        },
        "kline.unsupported_address_distinguished" to klineCase { k ->
            val c = k.client()
            val p = c.read(listOf(RPM, UNSUPPORTED, COOLANT))
            check(p.of("rpm")?.value == 2000.0 && p.of("coolant")?.value == 85.0) { p.toString() }
            check(p.of("ghost")?.missingReason == SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS) { "${p.of("ghost")}" }
            c.close()
            "ghost=${SsmJ2534MissingReasons.UNSUPPORTED_ADDRESS}"
        },
        "kline.wrong_length_is_sync_uncertain" to klineCase { k ->
            val c = k.client()
            k.ecu.inject(Fault.WRONG_LENGTH)
            val p = c.read(listOf(RPM, COOLANT))
            check(p.values.all { it.missingReason == SsmJ2534MissingReasons.SYNC_UNCERTAIN }) { p.toString() }
            check(c.read(listOf(RPM)).of("rpm")?.value == 2000.0) { "no recovery after resync" }
            c.close()
            "all ${SsmJ2534MissingReasons.SYNC_UNCERTAIN}, then resync and rpm=2000"
        },
        "kline.late_reply_not_attributed" to klineCase { k ->
            // PR #52 review P1-2: a late answer to request 1 inside request 2's wait (same width).
            val c = k.client(SsmOverJ2534.Options(maxAddressesPerRequest = 1, probeSilentParameters = false))
            k.ecu.inject(Fault.LATE_REPLY_NEXT_READ)
            val p = c.read(listOf(COOLANT, THROTTLE))
            check(p.of("throttle")?.value == null && p.of("throttle")?.missingReason == SsmJ2534MissingReasons.SYNC_UNCERTAIN) { p.toString() }
            val q = c.read(listOf(COOLANT, THROTTLE))
            check(q.of("coolant")?.value == 85.0 && q.of("throttle")?.value != null) { q.toString() }
            c.close()
            "throttle=${SsmJ2534MissingReasons.SYNC_UNCERTAIN}, then recovered"
        },
        "kline.garbage_and_split_delivery_tolerated" to klineCase { k ->
            val c = k.client()
            k.ecu.inject(Fault.GARBAGE_PREFIX)
            check(c.read(listOf(RPM)).of("rpm")?.value == 2000.0) { "garbage" }
            k.ecu.inject(Fault.SPLIT_DELIVERY)
            check(c.read(listOf(RPM)).of("rpm")?.value == 2000.0) { "split" }
            c.close()
            "rpm=2000 after garbage prefix and split delivery"
        },
        "kline.disconnect_releases_resources" to klineCase { k ->
            val c = k.client(SsmOverJ2534.Options(maxAddressesPerRequest = 2))
            k.ecu.inject(Fault.DISCONNECT)
            val p = c.read(listOf(RPM, COOLANT, THROTTLE))
            check(p.of("rpm")?.missingReason == SsmMissingReasons.NO_RESPONSE) { "${p.of("rpm")}" }
            check(p.of("coolant")?.missingReason == SsmJ2534MissingReasons.NOT_READ) { "${p.of("coolant")}" }
            check(c.lastStatus == S.ERR_DEVICE_NOT_CONNECTED) { S.name(c.lastStatus) }
            c.close()
            check(k.backend.closeCalls == 1 && k.backend.channelCloseCalls == 1) {
                "closeCalls=${k.backend.closeCalls} channelCloseCalls=${k.backend.channelCloseCalls}"
            }
            check(!k.api.isOpen) { "device still open" }
            "lastStatus=${S.name(c.lastStatus)} backend.close=1 channel.close=1"
        },
        "kline.allowlist_refuses_non_read_requests" to klineCase { k ->
            val dev = IntArray(1)
            check(k.api.passThruOpen(null, dev) == S.STATUS_NOERROR) { "open" }
            val ch = IntArray(1)
            val st = k.api.passThruConnect(dev[0], J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, 4800, ch)
            check(st == S.STATUS_NOERROR) { "connect ${S.name(st)}" }
            val refused = mutableListOf<String>()
            // SSM 0xB8 (write single address) and 0xB0 (write block): must never reach the line.
            for ((label, payload) in listOf("ssm_B8_write" to SSM_WRITE_B8, "ssm_B0_write" to SSM_WRITE_B0)) {
                val n = intArrayOf(1)
                val w = k.api.passThruWriteMsgs(ch[0], arrayOf(PassThruMsg(J2534Protocol.ISO9141, data = payload)), n, 100)
                check(w == S.ERR_INVALID_MSG && n[0] == 0) { "$label: ${S.name(w)} n=${n[0]}" }
                refused += label
            }
            check(k.backend.transmitted.isEmpty()) { "transmitted ${k.backend.transmitted.size}" }
            check(k.ecu.requests.isEmpty()) { "ecu saw ${k.ecu.requests.size}" }
            check(k.api.passThruClose(dev[0]) == S.STATUS_NOERROR) { "close" }
            "refused=${refused.joinToString("+")} transmitted=0"
        },

        // ---- CAN / ISO15765 / OBD-II ------------------------------------------------------------

        "can.obd_mode01_iso15765" to canCase { c ->
            val pids = c.client.supportedPids()
            check(pids is Obd2Result.Ok) { "supportedPids: $pids" }
            val rpm = c.client.readPid(0x0C)
            val speed = c.client.readPid(0x0D)
            check(rpm is Obd2Result.Ok && (rpm as Obd2Result.Ok<Obd2Value>).value.value == 1726.0) { "rpm $rpm" }
            check(speed is Obd2Result.Ok && (speed as Obd2Result.Ok<Obd2Value>).value.value == 60.0) { "speed $speed" }
            "supported=${(pids as Obd2Result.Ok<Set<Int>>).value.size} rpm=1726 speed=60 (synthetic)"
        },
        "can.obd_mode09_vin_multiframe" to canCase { c ->
            val vin = c.client.readVin()
            check(vin is Obd2Result.Ok && (vin as Obd2Result.Ok<String>).value == Obd2VehicleProfile.SYNTHETIC_VIN) { "vin $vin" }
            "vin=${Obd2VehicleProfile.SYNTHETIC_VIN} (synthetic)"
        },
        "can.unsupported_pid_is_not_zero" to canCase { c ->
            c.ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01 - 0x11, Obd2VehicleProfile.SYNTHETIC_VIN)
            check(c.client.supportedPids() is Obd2Result.Ok) { "bitmap" }
            val r = c.client.readPid(0x11)
            check(r is Obd2Result.Unsupported) { "pid 0x11: $r" }
            "pid 0x11 -> Unsupported (value=null)"
        },
        "can.allowlist_refuses_mode04_and_uds" to canCase { c ->
            val before = c.ecu.requests.size
            val refused = mutableListOf<String>()
            for ((label, req) in listOf("obd_mode04_clear" to byteArrayOf(0x04), "uds_27_security" to byteArrayOf(0x27, 0x01))) {
                val msg = PassThruMsg(J2534Protocol.ISO15765, data = J2534CanData.build(0x7E0, req))
                val n = intArrayOf(1)
                val st = c.api.passThruWriteMsgs(c.transport.channelId, arrayOf(msg), n, 100)
                check(st == S.ERR_INVALID_MSG && n[0] == 0) { "$label: ${S.name(st)} n=${n[0]}" }
                refused += label
            }
            Thread.sleep(50)
            check(c.ecu.requests.size == before) { "ecu saw ${c.ecu.requests.size - before} refused requests" }
            "refused=${refused.joinToString("+")} ecu_requests_unchanged"
        },

        // ---- ELM327 / manufacturer reads ---------------------------------------------------------

        "elm327.obd_read_can_and_kline" to {
            for (p in listOf(Elm327Protocol.CAN_11BIT_500K, Elm327Protocol.CAN_29BIT_500K, Elm327Protocol.ISO14230_FAST)) elmCase(VirtualElm327(p)) { elm, src ->
                check(src.refreshSupport() is Obd2Result.Ok) { "$p bitmap" }
                check(elmRead(src, 0x0C, 0x0D, 0x05) == listOf(1726.0, 60.0, 83.0)) { "$p values" }
                check(elm.busRequests.all { it[0].toInt() == 1 }) { "$p sent something else than mode 01" }
            }
            "rpm=1726 speed=60 coolant=83 on 3 protocols"
        },
        "elm327.clone_single_byte_delivery" to {
            val quirks = Elm327Quirks(identity = "ELM327 v1.5", spacesStuckOn = true, linefeedsStuckOn = true, chunk = 1, unknownCommands = listOf("ATST", "ATAT", "ATCRA"))
            elmCase(VirtualElm327(quirks = quirks)) { _, src -> check(elmRead(src, 0x0C, 0x42) == listOf(1726.0, 14.0)) { "values" } }
            "rpm=1726 voltage=14"
        },
        "elm327.lost_input_character_is_not_executed" to {
            elmCase(VirtualElm327()) { elm, src ->
                var armed = true
                // 0142 without its 1 would be service 04 (clear) with a response count.
                elm.inputFilter = { b -> if (armed && String(b, Charsets.US_ASCII).startsWith("0142")) "042".toByteArray().also { armed = false } else b }
                val r = src.poll(listOf(src.keyOf(0x42)), 0).single()
                check(r.missingReasonOrNull == MissingReason.NOT_ATTEMPTED) { "$r" }
                check(elm.busRequests.none { it[0].toInt() == 4 }) { "a clear request reached the bus" }
                check(elmRead(src, 0x42) == listOf(14.0)) { "no recovery" }
            }
            "NOT_ATTEMPTED, service 04 never executed, then voltage=14"
        },
        "elm327.damaged_answer_is_missing_not_zero" to {
            elmCase(VirtualElm327()) { elm, src ->
                fun reason(reply: String): MissingReason? {
                    elm.replyFilter = { l, t -> if (l == "010C") reply else t }
                    return src.poll(listOf(src.keyOf(0x0C)), 0).single().also { check(it.valueOrNull == null) { "$it" } }.missingReasonOrNull
                }
                check(reason("7E804410C1AF80000") == MissingReason.MALFORMED_FRAME) { "short frame" }
                check(reason("7E804410C\rBUFFER FULL") == MissingReason.AMBIGUOUS_RESPONSE) { "buffer full" }
                check(reason("NO DATA") == MissingReason.TIMEOUT) { "no data" }
                elm.replyFilter = { _, t -> t }
                check(elmRead(src, 0x0D) == listOf(60.0)) { "no recovery" }
            }
            "MALFORMED_FRAME, AMBIGUOUS_RESPONSE, TIMEOUT, then speed=60"
        },
        "maker.reads_over_elm327" to {
            val def = SyntheticManufacturerVehicle.definition()
            makerCase(def, def.optIn("synthetic suite")) { elm, src ->
                val got = src.poll(def.parameters.map { it.key }, 0).associate { it.key.id.substringAfterLast('.') to it }
                val expected = mapOf("oil_temp" to 90.0, "boost" to 180.0, "knock" to -3.0, "rpm" to 2500.0, "gear" to 3.0, "coolant_temp" to 85.0)
                for ((k, v) in expected) check(got[k]?.valueOrNull?.let { kotlin.math.abs(it - v) < 1e-9 } == true) { "$k ${got[k]?.reading}" }
                check(got["atf"]?.missingReasonOrNull == MissingReason.NOT_ATTEMPTED) { "29-bit unit on an 11-bit bus: ${got["atf"]?.reading}" }
                check(elm.flowControlIds.all { it == 0x7E0 }) { "flow control ids" }
            }
            "6 synthetic values incl. a multi-frame record"
        },
        "maker.refused_without_opt_in" to {
            val def = SyntheticManufacturerVehicle.definition()
            makerCase(def, ReviewedAllowlist.NONE) { elm, src ->
                val before = elm.bytesReceived
                check(src.poll(def.parameters.map { it.key }, 0).all { it.missingReasonOrNull == MissingReason.REFUSED_BY_POLICY }) { "not refused" }
                check(elm.bytesReceived == before) { "${elm.bytesReceived - before} bytes written" }
            }
            "all REFUSED_BY_POLICY, bytes=0"
        },

        // ---- device layer ---------------------------------------------------------------------

        "device.refused_by_design" to klineCase { k ->
            val dev = IntArray(1)
            check(k.api.passThruOpen(null, dev) == S.STATUS_NOERROR) { "open" }
            val pv = k.api.passThruSetProgrammingVoltage(dev[0], 12, 18_000)
            check(pv == S.ERR_NOT_SUPPORTED) { "programming voltage ${S.name(pv)}" }
            val ch = IntArray(1)
            check(k.api.passThruConnect(dev[0], J2534Protocol.ISO9141, J2534ConnectFlags.ISO9141_NO_CHECKSUM, 4800, ch) == S.STATUS_NOERROR) { "connect" }
            val per = k.api.passThruStartPeriodicMsg(ch[0], PassThruMsg(J2534Protocol.ISO9141, data = byteArrayOf(0x80.toByte())), IntArray(1), 100)
            check(per == S.ERR_NOT_SUPPORTED) { "periodic ${S.name(per)}" }
            val ver = PassThruVersion()
            check(k.api.passThruReadVersion(dev[0], ver) == S.STATUS_NOERROR) { "version" }
            val mv = IntArray(1)
            check(k.api.passThruIoctl(dev[0], J2534Ioctl.READ_VBATT, null, mv) == S.STATUS_NOERROR) { "vbatt" }
            check(k.api.passThruClose(dev[0]) == S.STATUS_NOERROR) { "close" }
            check(k.backend.closeCalls == 1) { "closeCalls ${k.backend.closeCalls}" }
            "progVoltage=ERR_NOT_SUPPORTED periodic=ERR_NOT_SUPPORTED api=${ver.apiVersion} vbatt=${mv[0]}mV(virtual)"
        },
    )

    // ---- ELM327 wiring ----------------------------------------------------------------------------

    private fun elmCase(elm: VirtualElm327, body: (VirtualElm327, Elm327MeasurementSource) -> Unit) = Elm327Session(elm).use { s ->
        val info = s.start()
        body(elm, Elm327MeasurementSource(Elm327Obd2Transport(s), info.protocol, synthetic = true))
    }

    private fun elmRead(src: Elm327MeasurementSource, vararg pids: Int): List<Double?> = src.poll(pids.map { src.keyOf(it) }, 0).map { it.valueOrNull }

    private fun makerCase(def: ManufacturerDefinition, optIn: ReviewedAllowlist, body: (VirtualElm327, Elm327ManufacturerSource) -> Unit) {
        val elm = VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, records = SyntheticManufacturerVehicle.engineRecords())))
        Elm327Session(elm, policy = Elm327Policies.obdAnd(def, optIn)).use { s ->
            s.start()
            body(elm, Elm327ManufacturerSource(s, def, synthetic = true, optIn = optIn))
        }
    }

    // ---- CAN wiring -----------------------------------------------------------------------------

    /**
     * VirtualCanBackend states no transmit policy (PassThruDevice would then refuse every
     * transmit). This harness-local wrapper adds the read-only OBD-II policy, i.e. the policy a
     * real CAN backend would have to state. Virtual backend only.
     */
    private class ReadOnlyObdCanBackend(private val inner: VirtualCanBackend) : J2534Backend by inner, TransmitPolicyProvider {
        private val policy = Obd2ReadOnlyPolicy()
        override fun transmitPolicy(protocolId: Int): TransmitPolicy = policy
        override fun connect(protocolId: Int, flags: Int, baudRate: Int): BackendChannel = inner.connect(protocolId, flags, baudRate)
        override fun close() = inner.close()
    }

    private class Can : AutoCloseable {
        val bus = VirtualCanBus()
        val ecu = VirtualObd2Ecu(bus)
        val backend = ReadOnlyObdCanBackend(VirtualCanBackend(bus))
        val api = PassThruDevice(BackendFactory { backend }, SystemClock)
        val deviceId: Int
        val transport: PassThruObd2Transport
        val client: Obd2Client

        init {
            val dev = IntArray(1)
            val st = api.passThruOpen(null, dev)
            if (st != S.STATUS_NOERROR) { ecu.close(); throw AssertionError("open ${S.name(st)}") }
            deviceId = dev[0]
            transport = try { PassThruObd2Transport.open(api, deviceId) } catch (e: Exception) { close0(); throw e }
            // Generous P2 for a slow emulator / first ISO-TP exchange on ART (synthetic bus; a real
            // CAN ECU answers within 50 ms). Run 50641946175: VIN multi-frame failed at 300 ms on
            // the API 33 emulator while passing on the JVM.
            client = Obd2Client(transport, responseTimeoutMs = CAN_RESPONSE_TIMEOUT_MS)
        }

        private fun close0() {
            api.passThruClose(deviceId)
            ecu.close()
        }

        override fun close() {
            transport.close()
            close0()
        }
    }

    private fun canCase(body: (Can) -> String): () -> String = { Can().use(body) }

    companion object {
        const val CAN_RESPONSE_TIMEOUT_MS = 1_500

        private val RPM = SsmParameterAddress.contiguous("rpm", 0x100, 2) { b -> (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0 }
        private val COOLANT = SsmParameterAddress.contiguous("coolant", 0x102, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 }
        private val THROTTLE = SsmParameterAddress.contiguous("throttle", 0x103, 1) { b -> (b[0].toInt() and 0xFF) / 2.55 }
        private val UNSUPPORTED = SsmParameterAddress.contiguous("ghost", 0x7777, 1) { b -> b[0].toDouble() }

        /** SSM header 80 10 F0, length, command, ... (checksum byte is irrelevant: refused before framing). */
        private val SSM_WRITE_B8 = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00)
        private val SSM_WRITE_B0 = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x06, 0xB0.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00)
    }
}
