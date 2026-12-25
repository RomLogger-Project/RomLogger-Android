package io.github.zawa356.romlogger.j2534.vehicle.synthetic

import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.obd.Obd2CanIds
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu

/**
 * A made-up vehicle for the virtual CAN bus: which mode 01 PIDs its pretend ECU has, on
 * which CAN identifiers it answers, and how it misbehaves.
 *
 * FICTIONAL. No profile describes, approximates or guarantees anything about a real
 * vehicle, engine or manufacturer; the PID sets only express typical *kinds* of
 * differences a generic logger must cope with. All values and VINs are invented.
 */
class SyntheticVehicle(
    val name: String,
    val profile: Obd2VehicleProfile,
    val canIds: Obd2CanIds = Obd2CanIds(),
    /** Mode 01 PID → NRC the ECU answers instead of data. */
    val negativePids: Map<Int, Int> = emptyMap(),
    /** PIDs announced in the bitmap but never answered. */
    val silentPids: Set<Int> = emptySet(),
    /** PIDs answered one data byte short. */
    val truncatedPids: Set<Int> = emptySet(),
) {
    /** Starts the pretend ECU on a virtual bus. There is no way to attach it to hardware. */
    fun attach(bus: VirtualCanBus): VirtualObd2Ecu =
        VirtualObd2Ecu(
            bus, profile,
            physicalRequestId = canIds.physicalRequest,
            responseId = canIds.response,
            functionalRequestId = canIds.functionalRequest,
            extended = canIds.extended,
        ).also { ecu ->
            ecu.negativeOverrides = negativePids.mapKeys { 0x01 to it.key }
            ecu.silentPids = silentPids
            ecu.truncatedPids = truncatedPids
        }
}

/** The fictional fleet. Names are deliberately not those of any product. */
object SyntheticVehicles {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** 29-bit OBD-II identifiers of "ECU 0x10" (ISO 15765-4 normal fixed addressing). */
    val IDS_29BIT = Obd2CanIds(physicalRequest = 0x18DA10F1, response = 0x18DAF110, functionalRequest = 0x18DB33F1, extended = true)

    /** Small naturally aspirated petrol: speed-density (MAP, no MAF), nothing above PID 0x42. */
    val SMALL_PETROL_NA = SyntheticVehicle(
        name = "Fictional Hakobune 1.3 NA (synthetic)",
        profile = Obd2VehicleProfile(
            mode01 = mapOf(
                0x04 to b(0x40),          // 25.1 % load
                0x05 to b(0x7D),          // 85 °C
                0x06 to b(0x82),          // +1.5625 %
                0x07 to b(0x7C),          // -3.125 %
                0x0B to b(0x23),          // 35 kPa
                0x0C to b(0x0B, 0xB8),    // 750 rpm
                0x0D to b(0x00),          // 0 km/h (a real zero, answered)
                0x0E to b(0x94),          // 10 °
                0x0F to b(0x41),          // 25 °C
                0x11 to b(0x26),          // 14.9 %
                0x1F to b(0x01, 0x2C),    // 300 s
                0x21 to b(0x00, 0x00),    // 0 km
                0x2F to b(0x80),          // 50.2 %
                0x33 to b(0x65),          // 101 kPa
                0x42 to b(0x37, 0x78),    // 14.2 V
            ),
            vin = "SYNTHNA0000000001",
        ),
    )

    /**
     * Turbo petrol on 29-bit identifiers: MAF + MAP + oil temperature, PIDs up to 0x65 (so
     * the bitmap chain runs to 0x60). Its bitmap announces throttle 0x11 but the ECU never
     * answers it, and oil temperature is refused with "conditions not correct".
     */
    val TURBO_PETROL = SyntheticVehicle(
        name = "Fictional Raijin 2.0 Turbo (synthetic)",
        profile = Obd2VehicleProfile(
            mode01 = mapOf(
                0x04 to b(0xB3),          // 70.2 %
                0x05 to b(0x82),          // 90 °C
                0x06 to b(0x80),          // 0 %
                0x07 to b(0x84),          // +3.125 %
                0x0B to b(0xA0),          // 160 kPa (boost)
                0x0C to b(0x36, 0xB0),    // 3500 rpm
                0x0D to b(0x5A),          // 90 km/h
                0x0E to b(0x8C),          // 6 °
                0x0F to b(0x50),          // 40 °C
                0x10 to b(0x1F, 0x40),    // 80.00 g/s
                0x11 to b(0x99),          // announced, never answered (silentPids)
                0x1F to b(0x0E, 0x10),    // 3600 s
                0x33 to b(0x64),          // 100 kPa
                0x42 to b(0x36, 0xB0),    // 14.0 V
                0x43 to b(0x01, 0x54),    // 133.3 % absolute load
                0x44 to b(0x70, 0x00),    // 0.875 commanded lambda
                0x45 to b(0x8C),          // 54.9 %
                0x46 to b(0x3C),          // 20 °C
                0x49 to b(0xB2),          // 69.8 %
                0x4A to b(0x59),          // 34.9 %
                0x4C to b(0x8F),          // 56.1 %
                0x5C to b(0x8C),          // 100 °C (refused by negativePids)
                0x65 to b(0x00, 0x00),      // a PID this client has no decoder for
            ),
            vin = "SYNTHTB0000000002",
        ),
        canIds = IDS_29BIT,
        negativePids = mapOf(0x5C to 0x22),
        silentPids = setOf(0x11),
    )

    /**
     * Hybrid-like: engine stopped (0 rpm) while the vehicle moves, very few PIDs, nothing
     * above 0x1F (the bitmap chain stops at the first bitmap). Answers throttle 0x11 with
     * no data byte.
     */
    val HYBRID_LIKE = SyntheticVehicle(
        name = "Fictional Shizuka HV (synthetic)",
        profile = Obd2VehicleProfile(
            mode01 = mapOf(
                0x04 to b(0x00),          // 0 % (engine off)
                0x05 to b(0x64),          // 60 °C
                0x0C to b(0x00, 0x00),    // 0 rpm: a real, answered zero
                0x0D to b(0x28),          // 40 km/h
                0x0F to b(0x3C),          // 20 °C
                0x11 to b(0x21),          // answered one byte short (truncatedPids)
                0x1F to b(0x00, 0x78),    // 120 s
            ),
            vin = "SYNTHHV0000000003",
        ),
        truncatedPids = setOf(0x11),
    )

    /**
     * Diesel-like: no throttle PID 0x11 (bit clear), MAF, fuel rate and oil temperature.
     * Fuel level 0x2F is announced but refused with "request out of range".
     */
    val DIESEL_LIKE = SyntheticVehicle(
        name = "Fictional Iwao 2.2 D (synthetic)",
        profile = Obd2VehicleProfile(
            mode01 = mapOf(
                0x04 to b(0x66),          // 40 %
                0x05 to b(0x78),          // 80 °C
                0x0B to b(0x8C),          // 140 kPa
                0x0C to b(0x1F, 0x40),    // 2000 rpm
                0x0D to b(0x50),          // 80 km/h
                0x0F to b(0x46),          // 30 °C
                0x10 to b(0x0F, 0xA0),    // 40.00 g/s
                0x1F to b(0x07, 0x08),    // 1800 s
                0x2F to b(0xBF),          // announced, refused (negativePids)
                0x33 to b(0x62),          // 98 kPa
                0x42 to b(0x35, 0xE8),    // 13.8 V
                0x46 to b(0x32),          // 10 °C
                0x49 to b(0x4D),          // 30.2 %
                0x5C to b(0x82),          // 90 °C
                0x5E to b(0x00, 0x8C),    // 7.0 L/h
            ),
            vin = "SYNTHDS0000000004",
        ),
        negativePids = mapOf(0x2F to 0x31),
    )

    val ALL: List<SyntheticVehicle> = listOf(SMALL_PETROL_NA, TURBO_PETROL, HYBRID_LIKE, DIESEL_LIKE)
}
