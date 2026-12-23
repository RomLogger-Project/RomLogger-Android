package io.github.zawa356.romlogger.core.config.display

/**
 * Built-in presets kept as declarative JSON (same format users/remote updates would use)
 * and parsed + validated at load. A built-in that fails validation is a programming
 * error and throws, so tests catch it.
 */
object BuiltInDisplayPresets {
    const val STANDARD = "standard"
    const val ENGINE = "engine"
    const val DRIVING = "driving"
    const val LOGGER = "logger"
    /** Default of the product: what the car's own meter does not show (rpm, speed and coolant are there already). */
    const val MONITOR = "monitor"

    private val STANDARD_JSON = """
    {"schemaVersion":1,"presetId":"standard","version":1,"name":"Standard","widgets":[
      {"parameterId":"ecu.engine_speed","label":"RPM","unit":"rpm","style":"ANALOG","min":0,"max":8000,"warnHigh":7000,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.boost","label":"BOOST","unit":"kPa","style":"ANALOG","min":-100,"max":150,"warnHigh":120,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.coolant_temp","label":"水温","unit":"°C","style":"DIGITAL","min":-40,"max":130,"warnHigh":105,"decimals":0,"staleAfterMs":5000},
      {"parameterId":"ecu.iam","label":"IAM","unit":"","style":"DIGITAL","min":0,"max":1,"warnLow":0.99,"decimals":3,"staleAfterMs":5000},
      {"parameterId":"ecu.knock_correction","label":"ノック補正","unit":"deg","style":"DIGITAL","min":-12,"max":6,"warnLow":-0.1,"decimals":2,"staleAfterMs":2000},
      {"parameterId":"ecu.vehicle_speed","label":"車速","unit":"km/h","style":"DIGITAL","min":0,"max":260,"decimals":0,"staleAfterMs":2000}
    ]}
    """.trimIndent()

    private val ENGINE_JSON = """
    {"schemaVersion":1,"presetId":"engine","version":1,"name":"Engine","widgets":[
      {"parameterId":"ecu.engine_speed","label":"RPM","unit":"rpm","style":"ANALOG","min":0,"max":8000,"warnHigh":7000,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.boost","label":"BOOST","unit":"kPa","style":"ANALOG","min":-100,"max":150,"warnHigh":120,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.iam","label":"IAM","unit":"","style":"DIGITAL","min":0,"max":1,"warnLow":0.99,"decimals":3,"staleAfterMs":5000},
      {"parameterId":"ecu.knock_correction","label":"ノック補正","unit":"deg","style":"DIGITAL","min":-12,"max":6,"warnLow":-0.1,"decimals":2,"staleAfterMs":2000},
      {"parameterId":"ecu.ignition_timing","label":"点火時期","unit":"deg","style":"DIGITAL","min":-20,"max":60,"decimals":1,"staleAfterMs":2000},
      {"parameterId":"ecu.afr","label":"A/F","unit":"AFR","style":"DIGITAL","min":8,"max":20,"warnHigh":15.5,"decimals":1,"staleAfterMs":2000},
      {"parameterId":"ecu.coolant_temp","label":"水温","unit":"°C","style":"BAR","min":-40,"max":130,"warnHigh":105,"decimals":0,"staleAfterMs":5000},
      {"parameterId":"ecu.intake_air_temp","label":"吸気温","unit":"°C","style":"BAR","min":-40,"max":100,"warnHigh":60,"decimals":0,"staleAfterMs":5000},
      {"parameterId":"ecu.throttle","label":"スロットル","unit":"%","style":"BAR","min":0,"max":100,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.maf","label":"MAF","unit":"g/s","style":"DIGITAL","min":0,"max":300,"decimals":1,"staleAfterMs":2000}
    ]}
    """.trimIndent()

    private val DRIVING_JSON = """
    {"schemaVersion":1,"presetId":"driving","version":1,"name":"Driving","widgets":[
      {"parameterId":"ecu.engine_speed","label":"RPM","unit":"rpm","style":"ANALOG","min":0,"max":8000,"warnHigh":7000,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"gnss.speed","label":"GNSS速度","unit":"km/h","style":"DIGITAL","min":0,"max":260,"decimals":0,"staleAfterMs":3000,"scale":3.6},
      {"parameterId":"ecu.vehicle_speed","label":"車速","unit":"km/h","style":"DIGITAL","min":0,"max":260,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"imu.accel_x","label":"加速度X","unit":"m/s²","style":"BAR","min":-15,"max":15,"decimals":1,"staleAfterMs":1000},
      {"parameterId":"imu.accel_y","label":"加速度Y","unit":"m/s²","style":"BAR","min":-15,"max":15,"decimals":1,"staleAfterMs":1000},
      {"parameterId":"ecu.coolant_temp","label":"水温","unit":"°C","style":"DIGITAL","min":-40,"max":130,"warnHigh":105,"decimals":0,"staleAfterMs":5000}
    ]}
    """.trimIndent()

    private val LOGGER_JSON = """
    {"schemaVersion":1,"presetId":"logger","version":1,"name":"Logger","widgets":[
      {"parameterId":"ecu.engine_speed","label":"RPM","unit":"rpm","style":"DIGITAL","min":0,"max":8000,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.boost","label":"BOOST","unit":"kPa","style":"DIGITAL","min":-100,"max":150,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.battery_voltage","label":"電圧","unit":"V","style":"DIGITAL","min":8,"max":16,"warnLow":11.5,"warnHigh":15,"decimals":1,"staleAfterMs":5000},
      {"parameterId":"gnss.horizontal_accuracy","label":"GNSS精度","unit":"m","style":"DIGITAL","min":0,"max":200,"warnHigh":50,"decimals":0,"staleAfterMs":5000},
      {"parameterId":"imu.accel_z","label":"加速度Z","unit":"m/s²","style":"DIGITAL","min":-20,"max":20,"decimals":1,"staleAfterMs":1000}
    ]}
    """.trimIndent()

    private val MONITOR_JSON = """
    {"schemaVersion":1,"presetId":"monitor","version":1,"name":"Monitor","widgets":[
      {"parameterId":"ecu.boost","label":"BOOST","unit":"kPa","style":"ANALOG","min":-100,"max":150,"warnHigh":120,"decimals":0,"staleAfterMs":2000},
      {"parameterId":"ecu.afr","label":"A/F","unit":"AFR","style":"ANALOG","min":8,"max":20,"decimals":1,"staleAfterMs":2000},
      {"parameterId":"ecu.knock_correction","label":"ノック補正","unit":"deg","style":"DIGITAL","min":-12,"max":6,"warnLow":-0.1,"decimals":2,"staleAfterMs":2000},
      {"parameterId":"ecu.iam","label":"IAM","unit":"","style":"DIGITAL","min":0,"max":1,"warnLow":0.99,"decimals":3,"staleAfterMs":5000},
      {"parameterId":"ecu.ignition_timing","label":"点火時期","unit":"deg","style":"DIGITAL","min":-20,"max":60,"decimals":1,"staleAfterMs":2000},
      {"parameterId":"ecu.intake_air_temp","label":"吸気温","unit":"°C","style":"DIGITAL","min":-40,"max":100,"warnHigh":60,"decimals":0,"staleAfterMs":5000}
    ]}
    """.trimIndent()

    /** All built-ins, parsed and validated (order = picker order). */
    val all: List<DisplayPreset> by lazy {
        listOf(STANDARD_JSON, ENGINE_JSON, DRIVING_JSON, LOGGER_JSON, MONITOR_JSON).map { text ->
            when (val r = DisplayPresetValidator.decode(text)) {
                is PresetValidation.Accepted -> r.preset
                is PresetValidation.Rejected -> error("built-in display preset invalid: ${r.reasons}")
            }
        }
    }

    fun byId(presetId: String): DisplayPreset? = all.firstOrNull { it.presetId == presetId }

    /** Preset for a settings value, falling back to Standard for unknown IDs. */
    fun resolve(presetId: String?): DisplayPreset = presetId?.let { byId(it) } ?: all.first()
}
