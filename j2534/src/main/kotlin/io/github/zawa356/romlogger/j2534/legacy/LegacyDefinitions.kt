package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence.PREDICTED
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence.PUBLISHED_UNVERIFIED
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol

/**
 * One value: the bytes at [addresses] (most significant first) as an unsigned number, times
 * [scale] plus [offset]. A raw number with a bit of [invalidBits] set is not a value.
 *
 * The shared contract has no protocol of its own for these lines yet, so the key says
 * [VehicleProtocol.MANUFACTURER_KLINE]; the id prefix names the actual protocol.
 */
class LegacyParameter(
    id: String,
    name: String,
    unit: String,
    val addresses: List<Int>,
    val scale: Double,
    val offset: Double = 0.0,
    val invalidBits: Int = 0,
    confidence: DefinitionConfidence = PUBLISHED_UNVERIFIED,
) {
    val key = ParameterKey(id, VehicleProtocol.MANUFACTURER_KLINE, DataOrigin.MANUFACTURER_SPECIFIC, name, unit, confidence)
}

/** Sources and their limits: docs/research/j2534-compat/legacy-japan.md. None was tried by this project. */
object LegacyDefinitions {
    @JvmField
    val NISSAN_CONSULT: List<LegacyParameter> = listOf(
        LegacyParameter("nissan.consult.rpm", "Engine speed", "rpm", listOf(0x00, 0x01), 12.5),
        LegacyParameter("nissan.consult.maf", "Air flow meter voltage", "V", listOf(0x04, 0x05), 0.005),
        LegacyParameter("nissan.consult.coolant", "Coolant temperature", "°C", listOf(0x08), 1.0, -50.0),
        LegacyParameter("nissan.consult.o2", "O2 sensor voltage", "V", listOf(0x09), 0.01),
        LegacyParameter("nissan.consult.speed", "Vehicle speed", "km/h", listOf(0x0B), 2.0),
        LegacyParameter("nissan.consult.battery", "Battery voltage", "V", listOf(0x0C), 0.08),
        LegacyParameter("nissan.consult.throttle", "Throttle sensor voltage", "V", listOf(0x0D), 0.02),
        LegacyParameter("nissan.consult.intake_temp", "Intake air temperature", "°C", listOf(0x11), 1.0, -50.0),
        LegacyParameter("nissan.consult.injection", "Injection time", "ms", listOf(0x14, 0x15), 0.01),
        LegacyParameter("nissan.consult.timing", "Ignition timing", "°BTDC", listOf(0x16), -1.0, 110.0),
        LegacyParameter("nissan.consult.idle_valve", "Idle air valve duty", "%", listOf(0x17), 0.5),
        LegacyParameter("nissan.consult.alpha", "Air-fuel correction (LH)", "%", listOf(0x1A), 1.0),
        LegacyParameter("nissan.consult.alpha_rh", "Air-fuel correction (RH)", "%", listOf(0x1B), 1.0),
    )

    @JvmField
    val MITSUBISHI_MUT: List<LegacyParameter> = listOf(
        LegacyParameter("mitsubishi.mut.timing", "Ignition timing", "°BTDC", listOf(0x06), 1.0, -20.0),
        LegacyParameter("mitsubishi.mut.coolant", "Coolant temperature", "°C", listOf(0x10), 1.0, -40.0),
        LegacyParameter("mitsubishi.mut.intake_temp", "Intake air temperature", "°C", listOf(0x11), 1.0, -40.0),
        LegacyParameter("mitsubishi.mut.o2", "Front O2 sensor voltage", "V", listOf(0x13), 0.0195),
        LegacyParameter("mitsubishi.mut.battery", "Battery voltage", "V", listOf(0x14), 0.0733),
        LegacyParameter("mitsubishi.mut.baro", "Barometric pressure", "kPa", listOf(0x15), 0.49),
        LegacyParameter("mitsubishi.mut.throttle", "Throttle position", "%", listOf(0x17), 100.0 / 255),
        LegacyParameter("mitsubishi.mut.airflow", "Air flow meter frequency", "Hz", listOf(0x1A), 6.25),
        LegacyParameter("mitsubishi.mut.rpm", "Engine speed", "rpm", listOf(0x21), 31.25),
        LegacyParameter("mitsubishi.mut.speed", "Vehicle speed", "km/h", listOf(0x2F), 2.0, confidence = PREDICTED),
    )

    @JvmField
    val SUZUKI_SDL: List<LegacyParameter> = listOf(
        LegacyParameter("suzuki.sdl.rpm", "Engine speed", "rpm", listOf(0x04, 0x05), 0.195, invalidBits = 0xC000),
        LegacyParameter("suzuki.sdl.speed", "Vehicle speed", "km/h", listOf(0x07), 1.0, confidence = PREDICTED),
        LegacyParameter("suzuki.sdl.coolant", "Coolant temperature", "°C", listOf(0x08), 0.625, -40.0),
        LegacyParameter("suzuki.sdl.intake_temp", "Intake air temperature", "°C", listOf(0x09), 0.625, -40.0),
        LegacyParameter("suzuki.sdl.throttle", "Throttle sensor voltage", "V", listOf(0x0B), 5.0 / 256),
        LegacyParameter("suzuki.sdl.o2", "O2 sensor voltage", "V", listOf(0x0C), 5.0 / 256),
        LegacyParameter("suzuki.sdl.timing", "Ignition timing", "°BTDC", listOf(0x0F), 0.35, -11.7),
        LegacyParameter("suzuki.sdl.map", "Manifold pressure", "kPa", listOf(0x10), 0.64844, -19.333),
        LegacyParameter("suzuki.sdl.baro", "Barometric pressure", "kPa", listOf(0x11), 0.64844, -19.333),
        LegacyParameter("suzuki.sdl.fuel_trim", "Short-term fuel trim", "%", listOf(0x13), 100.0 / 128, -100.0, confidence = PREDICTED),
        LegacyParameter("suzuki.sdl.battery", "Battery voltage", "V", listOf(0x16), 20.0 / 256),
    )
}
