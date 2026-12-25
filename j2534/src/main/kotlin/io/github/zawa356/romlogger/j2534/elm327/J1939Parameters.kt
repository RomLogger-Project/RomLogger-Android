package io.github.zawa356.romlogger.j2534.elm327

/** One value of a J1939 broadcast: little endian, all bits set = not available. */
class J1939Parameter internal constructor(
    val id: String,
    val name: String,
    val unit: String,
    val pgn: Int,
    /** Index of the first data byte, from 0. */
    val byte: Int,
    val count: Int,
    val scale: Double,
    val offset: Double,
) {
    /** Null when the sender marks the value as not available or as an error (SAE J1939-71 ranges). */
    fun decode(data: ByteArray): Double? {
        if (byte + count > data.size) return null
        val raw = (count - 1 downTo 0).fold(0) { acc, i -> (acc shl 8) or (data[byte + i].toInt() and 0xFF) }
        // The top byte 0xFB..0xFF is reserved for states, not values.
        if (raw ushr (8 * (count - 1)) > 0xFA) return null
        return raw * scale + offset
    }
}

/**
 * Broadcasts of heavy vehicles (SAE J1939-71) this app listens to. From public descriptions; never
 * compared with a vehicle, which is why the app marks them as unverified.
 */
object J1939Parameters {
    val ALL: List<J1939Parameter> = listOf(
        J1939Parameter("engine_speed", "エンジン回転数", "rpm", 0xF004, 3, 2, 0.125, 0.0),
        J1939Parameter("vehicle_speed", "車速", "km/h", 0xFEF1, 1, 2, 1 / 256.0, 0.0),
        J1939Parameter("coolant_temp", "冷却水温", "C", 0xFEEE, 0, 1, 1.0, -40.0),
        J1939Parameter("accelerator", "アクセル開度", "%", 0xF003, 1, 1, 0.4, 0.0),
        J1939Parameter("engine_load", "エンジン負荷", "%", 0xF003, 2, 1, 1.0, 0.0),
        J1939Parameter("oil_pressure", "エンジン油圧", "kPa", 0xFEEF, 3, 1, 4.0, 0.0),
        J1939Parameter("fuel_rate", "燃料消費率", "L/h", 0xFEF2, 0, 2, 0.05, 0.0),
        J1939Parameter("boost", "過給圧", "kPa", 0xFEF6, 1, 1, 2.0, 0.0),
        J1939Parameter("intake_temp", "吸気温", "C", 0xFEF6, 2, 1, 1.0, -40.0),
        J1939Parameter("battery_voltage", "バッテリー電圧", "V", 0xFEF7, 4, 2, 0.05, 0.0),
        J1939Parameter("barometric_pressure", "大気圧", "kPa", 0xFEF5, 0, 1, 0.5, 0.0),
    )
    val PGNS: Set<Int> = ALL.map { it.pgn }.toSet()

    /** `<8 digits of the 29-bit id><16 digits of data>` with the wanted parameter group. */
    internal fun parse(lines: List<String>, pgn: Int): Elm327Reply {
        val l = lines.singleOrNull() ?: return Elm327Reply.Failed(Elm327Error.UNPARSEABLE, "one message expected")
        if (l.length != 24 || !l.all { it in "0123456789ABCDEF" }) return Elm327Reply.Failed(Elm327Error.UNPARSEABLE, "line is not a J1939 message")
        if (l.substring(2, 6).toInt(16) != pgn) return Elm327Reply.Failed(Elm327Error.UNPARSEABLE, "another parameter group")
        return Elm327Reply.Messages(listOf(Elm327Message(l.substring(6, 8).toInt(16), ByteArray(8) { l.substring(8 + it * 2, 10 + it * 2).toInt(16).toByte() })))
    }
}
