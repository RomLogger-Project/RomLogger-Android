package io.github.zawa356.romlogger.j2534.obd

/**
 * The few SAE J1979 / ISO 15031-5 mode 01 PIDs this PoC decodes. Formulas are the widely
 * published ones (also used by python-OBD and Wikipedia's "OBD-II PIDs" table); they were
 * re-typed here, not copied. Generic OBD-II only — no manufacturer specific parameters.
 */
object Obd2Pids {
    class PidDef(
        val pid: Int,
        val name: String,
        val unit: String,
        /** Number of data bytes after `41 <pid>`. */
        val length: Int,
        val decode: (ByteArray) -> Double,
    )

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    val ENGINE_COOLANT_TEMP = PidDef(0x05, "Engine coolant temperature", "°C", 1) { u(it, 0) - 40.0 }
    val ENGINE_RPM = PidDef(0x0C, "Engine speed", "rpm", 2) { (u(it, 0) * 256 + u(it, 1)) / 4.0 }
    val VEHICLE_SPEED = PidDef(0x0D, "Vehicle speed", "km/h", 1) { u(it, 0).toDouble() }
    val INTAKE_AIR_TEMP = PidDef(0x0F, "Intake air temperature", "°C", 1) { u(it, 0) - 40.0 }
    val MAF_RATE = PidDef(0x10, "Mass air flow rate", "g/s", 2) { (u(it, 0) * 256 + u(it, 1)) / 100.0 }
    val THROTTLE_POSITION = PidDef(0x11, "Throttle position", "%", 1) { u(it, 0) * 100.0 / 255.0 }
    val CONTROL_MODULE_VOLTAGE = PidDef(0x42, "Control module voltage", "V", 2) { (u(it, 0) * 256 + u(it, 1)) / 1000.0 }

    val ALL: Map<Int, PidDef> = listOf(
        ENGINE_COOLANT_TEMP, ENGINE_RPM, VEHICLE_SPEED, INTAKE_AIR_TEMP, MAF_RATE, THROTTLE_POSITION, CONTROL_MODULE_VOLTAGE,
    ).associateBy { it.pid }

    /** "Supported PIDs" bitmap PIDs: 0x00, 0x20, 0x40, ... 0xE0. */
    fun isBitmapPid(pid: Int) = pid in 0x00..0xE0 && pid % 0x20 == 0

    /** Decodes a 4-byte bitmap answer for [basePid] into the set of supported PIDs (base+1..base+32). */
    fun decodeBitmap(basePid: Int, bytes: ByteArray): Set<Int> {
        require(bytes.size == 4)
        val out = sortedSetOf<Int>()
        for (i in 0 until 32) {
            val byte = bytes[i / 8].toInt() and 0xFF
            if (byte and (0x80 ushr (i % 8)) != 0) out += basePid + 1 + i
        }
        return out
    }

    /** Encodes the bitmap for [basePid] from a set of supported PIDs. */
    fun encodeBitmap(basePid: Int, supported: Set<Int>): ByteArray {
        val out = ByteArray(4)
        for (pid in supported) {
            val i = pid - basePid - 1
            if (i in 0 until 32) out[i / 8] = (out[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
        }
        return out
    }

    /** NRC names (ISO 14229-1 / ISO 15031-5 numbering) for the codes this PoC meets. */
    fun nrcName(nrc: Int): String = when (nrc) {
        0x10 -> "generalReject"
        0x11 -> "serviceNotSupported"
        0x12 -> "subFunctionNotSupported-invalidFormat"
        0x13 -> "incorrectMessageLengthOrInvalidFormat"
        0x21 -> "busyRepeatRequest"
        0x22 -> "conditionsNotCorrect"
        0x31 -> "requestOutOfRange"
        0x78 -> "requestCorrectlyReceived-responsePending"
        else -> "NRC 0x%02X".format(nrc)
    }

    /** 2-byte DTC → "P0123" form (SAE J2012 letter/digit split). */
    fun formatDtc(hi: Int, lo: Int): String {
        val letter = "PCBU"[(hi ushr 6) and 0x3]
        return "%c%d%X%02X".format(letter, (hi ushr 4) and 0x3, hi and 0x0F, lo and 0xFF)
    }
}
