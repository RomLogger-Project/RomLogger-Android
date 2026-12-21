package io.github.zawa356.romlogger.j2534.obd

/**
 * SAE J1979 / ISO 15031-5 mode 01 (current data) PIDs this research client decodes: a
 * realistic read-only logging set, not the whole standard. Generic OBD-II only — no
 * manufacturer specific parameters.
 *
 * Formulas are the widely published ones. Each was checked against the public python-OBD
 * decoder tables (read as a reference only — GPL-2.0, nothing copied) and re-typed here;
 * see docs/research/j2534-compat/multi-vehicle.md for the per-PID source list.
 *
 * The references consulted define no "not available" byte value for these PIDs (an ECU
 * without a parameter clears its bit in the supported-PID bitmap instead), so none is
 * invented here: a raw 0xFF is decoded like any other value and never replaced by a guess; [PidDef.min]/[PidDef.max] only document the range the encoding can express.
 */
object Obd2Pids {
    class PidDef(
        val pid: Int,
        val name: String,
        val unit: String,
        /** Number of data bytes after `41 <pid>`. */
        val length: Int,
        /** Smallest value the encoding can express. */
        val min: Double,
        /** Largest value the encoding can express. */
        val max: Double,
        /** Type/range remark and what the value is useful for when logging. */
        val note: String,
        val decode: (ByteArray) -> Double,
    ) {
        /** Source-compatible with the first PoC (no range/note). */
        constructor(pid: Int, name: String, unit: String, length: Int, decode: (ByteArray) -> Double) :
            this(pid, name, unit, length, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, "", decode)

        /** Logger-wide parameter id, e.g. "obd.01.0C". */
        val parameterId: String get() = parameterId(pid)
    }

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray) = u(b, 0) * 256 + u(b, 1)

    // Shared encodings (SAE J1979 scaling): one byte unless noted.
    private fun percent(pid: Int, name: String, note: String) =
        PidDef(pid, name, "%", 1, 0.0, 100.0, "uint8, A*100/255. $note") { u(it, 0) * 100.0 / 255.0 }

    private fun trim(pid: Int, name: String) =
        PidDef(pid, name, "%", 1, -100.0, 99.21875, "uint8 centred on 128, (A-128)*100/128. Fuelling correction; 0 % = no correction.") {
            (u(it, 0) - 128) * 100.0 / 128.0
        }

    private fun temperature(pid: Int, name: String, note: String) =
        PidDef(pid, name, "°C", 1, -40.0, 215.0, "uint8 with -40 offset, A-40. $note") { u(it, 0) - 40.0 }

    private fun pressureKpa(pid: Int, name: String, note: String) =
        PidDef(pid, name, "kPa", 1, 0.0, 255.0, "uint8, A (absolute kPa). $note") { u(it, 0).toDouble() }

    val CALCULATED_LOAD = percent(0x04, "Calculated engine load", "Load relative to the current peak torque; basic driving-state signal.")
    val ENGINE_COOLANT_TEMP = temperature(0x05, "Engine coolant temperature", "Warm-up state.")
    val SHORT_FUEL_TRIM_1 = trim(0x06, "Short term fuel trim bank 1")
    val LONG_FUEL_TRIM_1 = trim(0x07, "Long term fuel trim bank 1")
    val SHORT_FUEL_TRIM_2 = trim(0x08, "Short term fuel trim bank 2")
    val LONG_FUEL_TRIM_2 = trim(0x09, "Long term fuel trim bank 2")
    val FUEL_PRESSURE = PidDef(0x0A, "Fuel pressure (gauge)", "kPa", 1, 0.0, 765.0, "uint8, 3*A (gauge kPa). Availability varies by vehicle.") {
        u(it, 0) * 3.0
    }
    val INTAKE_MANIFOLD_PRESSURE = pressureKpa(0x0B, "Intake manifold absolute pressure", "Load signal of speed-density engines; boost when above barometric.")
    val ENGINE_RPM = PidDef(0x0C, "Engine speed", "rpm", 2, 0.0, 16383.75, "uint16, (256A+B)/4. 0 while a hybrid drives electrically.") { u16(it) / 4.0 }
    val VEHICLE_SPEED = PidDef(0x0D, "Vehicle speed", "km/h", 1, 0.0, 255.0, "uint8, A. 1 km/h resolution.") { u(it, 0).toDouble() }
    val TIMING_ADVANCE = PidDef(0x0E, "Timing advance", "°", 1, -64.0, 63.5, "uint8 centred on 128, (A-128)/2 degrees before TDC.") {
        (u(it, 0) - 128) / 2.0
    }
    val INTAKE_AIR_TEMP = temperature(0x0F, "Intake air temperature", "Charge temperature.")
    val MAF_RATE = PidDef(0x10, "Mass air flow rate", "g/s", 2, 0.0, 655.35, "uint16, (256A+B)/100. Absent on speed-density (MAP only) engines.") { u16(it) / 100.0 }
    val THROTTLE_POSITION = percent(0x11, "Throttle position", "Absolute throttle sensor scale; availability varies by engine type.")
    val RUN_TIME = PidDef(0x1F, "Run time since engine start", "s", 2, 0.0, 65535.0, "uint16, 256A+B seconds.") { u16(it).toDouble() }
    val DISTANCE_WITH_MIL = PidDef(0x21, "Distance travelled with MIL on", "km", 2, 0.0, 65535.0, "uint16, 256A+B km. Status information.") {
        u16(it).toDouble()
    }
    val FUEL_LEVEL = percent(0x2F, "Fuel tank level input", "Availability varies by vehicle.")
    val BAROMETRIC_PRESSURE = pressureKpa(0x33, "Absolute barometric pressure", "Reference for boost = MAP - baro.")
    val CONTROL_MODULE_VOLTAGE = PidDef(0x42, "Control module voltage", "V", 2, 0.0, 65.535, "uint16, (256A+B)/1000.") { u16(it) / 1000.0 }
    val ABSOLUTE_LOAD = PidDef(0x43, "Absolute load value", "%", 2, 0.0, 25700.0, "uint16, (256A+B)*100/255. Air charge per stroke, normalised; exceeds 100 % with boost.") {
        u16(it) * 100.0 / 255.0
    }
    val COMMANDED_EQUIVALENCE_RATIO = PidDef(0x44, "Commanded air-fuel equivalence ratio", "ratio", 2, 0.0, 65535 * 2.0 / 65536.0, "uint16, (256A+B)*2/65536 (lambda). Target, not a measured value.") {
        u16(it) * 2.0 / 65536.0
    }
    val RELATIVE_THROTTLE = percent(0x45, "Relative throttle position", "Throttle relative to the learned closed position.")
    val AMBIENT_AIR_TEMP = temperature(0x46, "Ambient air temperature", "Outside temperature; slow.")
    val ACCELERATOR_PEDAL_D = percent(0x49, "Accelerator pedal position D", "Driver demand on drive-by-wire vehicles; raw sensor scale.")
    val ACCELERATOR_PEDAL_E = percent(0x4A, "Accelerator pedal position E", "Second pedal sensor.")
    val COMMANDED_THROTTLE = percent(0x4C, "Commanded throttle actuator", "Target throttle of the electronic throttle body.")
    val ENGINE_OIL_TEMP = temperature(0x5C, "Engine oil temperature", "Availability varies by vehicle.")
    val ENGINE_FUEL_RATE = PidDef(0x5E, "Engine fuel rate", "L/h", 2, 0.0, 3276.75, "uint16, (256A+B)/20. Availability varies by vehicle.") { u16(it) * 0.05 }

    val ALL: Map<Int, PidDef> = listOf(
        CALCULATED_LOAD, ENGINE_COOLANT_TEMP, SHORT_FUEL_TRIM_1, LONG_FUEL_TRIM_1, SHORT_FUEL_TRIM_2, LONG_FUEL_TRIM_2,
        FUEL_PRESSURE, INTAKE_MANIFOLD_PRESSURE, ENGINE_RPM, VEHICLE_SPEED, TIMING_ADVANCE, INTAKE_AIR_TEMP, MAF_RATE,
        THROTTLE_POSITION, RUN_TIME, DISTANCE_WITH_MIL, FUEL_LEVEL, BAROMETRIC_PRESSURE, CONTROL_MODULE_VOLTAGE,
        ABSOLUTE_LOAD, COMMANDED_EQUIVALENCE_RATIO, RELATIVE_THROTTLE, AMBIENT_AIR_TEMP, ACCELERATOR_PEDAL_D,
        ACCELERATOR_PEDAL_E, COMMANDED_THROTTLE, ENGINE_OIL_TEMP, ENGINE_FUEL_RATE,
    ).associateBy { it.pid }

    /** Logger-wide id of a mode 01 PID: "obd.01.XX" (two upper-case hex digits). */
    fun parameterId(pid: Int): String = "obd.01.%02X".format(pid and 0xFF)

    /** Inverse of [parameterId]; null for anything that is not exactly "obd.01.XX". */
    fun pidOfParameterId(id: String): Int? =
        PARAMETER_ID.matchEntire(id)?.let { it.groupValues[1].toInt(16) }

    private val PARAMETER_ID = Regex("obd\\.01\\.([0-9A-F]{2})")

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
