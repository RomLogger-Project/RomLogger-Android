package io.github.zawa356.romlogger.vehicle

import org.junit.Assert.assertEquals
import org.junit.Test

class VehicleSourceModeTest {
    @Test fun storedModes() {
        // Installs up to rc.6 have no entry or OPENPORT.
        for (debug in listOf(false, true)) for (old in listOf(null, "", "OPENPORT", "SOMETHING_NEWER")) {
            assertEquals(VehicleSourceMode.OPENPORT, VehicleSourceMode.of(old, debug))
        }
        assertEquals(VehicleSourceMode.OPENPORT, VehicleSourceMode.of("SYNTHETIC_SSM", debug = false))
        assertEquals(VehicleSourceMode.SYNTHETIC_SSM, VehicleSourceMode.of("SYNTHETIC_SSM", debug = true))
        for (debug in listOf(false, true)) for (m in listOf(VehicleSourceMode.ELM327_BLUETOOTH, VehicleSourceMode.OPENPORT_CAN)) {
            assertEquals(m, VehicleSourceMode.of(m.name, debug))
        }
    }

    @Test fun onlyBluetoothAndSyntheticDoWithoutUsb() =
        assertEquals(listOf(VehicleSourceMode.OPENPORT, VehicleSourceMode.OPENPORT_CAN), VehicleSourceMode.entries.filter { it.usesUsb })
}
