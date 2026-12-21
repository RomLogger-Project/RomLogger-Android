package io.github.zawa356.romlogger.j2534.obd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Table-driven decode vectors for the mode 01 catalogue. Expected values were computed by hand. */
class Obd2PidCatalogTest {
    private class V(val pid: Int, val hex: String, val expected: Double)

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val vectors = listOf(
        // calculated load: A*100/255
        V(0x04, "00", 0.0), V(0x04, "80", 50.19607843137255), V(0x04, "FF", 100.0),
        // coolant: A-40
        V(0x05, "00", -40.0), V(0x05, "28", 0.0), V(0x05, "FF", 215.0),
        // fuel trims: (A-128)*100/128
        V(0x06, "00", -100.0), V(0x06, "80", 0.0), V(0x06, "FF", 99.21875),
        V(0x07, "C0", 50.0), V(0x08, "40", -50.0), V(0x09, "7F", -0.78125),
        // fuel pressure: 3A
        V(0x0A, "00", 0.0), V(0x0A, "64", 300.0), V(0x0A, "FF", 765.0),
        // MAP: A
        V(0x0B, "00", 0.0), V(0x0B, "65", 101.0), V(0x0B, "FF", 255.0),
        // rpm: (256A+B)/4
        V(0x0C, "0000", 0.0), V(0x0C, "0001", 0.25), V(0x0C, "FFFF", 16383.75),
        // speed: A
        V(0x0D, "00", 0.0), V(0x0D, "FF", 255.0),
        // timing advance: (A-128)/2
        V(0x0E, "00", -64.0), V(0x0E, "80", 0.0), V(0x0E, "FF", 63.5),
        // intake air temperature: A-40
        V(0x0F, "00", -40.0), V(0x0F, "FF", 215.0),
        // MAF: (256A+B)/100
        V(0x10, "0000", 0.0), V(0x10, "0001", 0.01), V(0x10, "FFFF", 655.35),
        // throttle: A*100/255
        V(0x11, "00", 0.0), V(0x11, "33", 20.0), V(0x11, "FF", 100.0),
        // run time: 256A+B
        V(0x1F, "0000", 0.0), V(0x1F, "0100", 256.0), V(0x1F, "FFFF", 65535.0),
        // distance with MIL: 256A+B
        V(0x21, "0000", 0.0), V(0x21, "0102", 258.0), V(0x21, "FFFF", 65535.0),
        // fuel level, barometric pressure
        V(0x2F, "00", 0.0), V(0x2F, "FF", 100.0),
        V(0x33, "00", 0.0), V(0x33, "65", 101.0), V(0x33, "FF", 255.0),
        // module voltage: (256A+B)/1000
        V(0x42, "0000", 0.0), V(0x42, "3039", 12.345), V(0x42, "FFFF", 65.535),
        // absolute load: (256A+B)*100/255
        V(0x43, "0000", 0.0), V(0x43, "00FF", 100.0), V(0x43, "FFFF", 25700.0),
        // commanded equivalence ratio: (256A+B)*2/65536
        V(0x44, "0000", 0.0), V(0x44, "8000", 1.0), V(0x44, "FFFF", 1.999969482421875),
        // relative throttle, ambient temperature
        V(0x45, "33", 20.0), V(0x45, "FF", 100.0),
        V(0x46, "00", -40.0), V(0x46, "FF", 215.0),
        // accelerator pedal D/E, commanded throttle
        V(0x49, "00", 0.0), V(0x49, "FF", 100.0), V(0x4A, "33", 20.0), V(0x4C, "00", 0.0), V(0x4C, "FF", 100.0),
        // oil temperature: A-40
        V(0x5C, "00", -40.0), V(0x5C, "FF", 215.0),
        // fuel rate: (256A+B)/20
        V(0x5E, "0000", 0.0), V(0x5E, "0014", 1.0), V(0x5E, "FFFF", 3276.75),
    )

    @Test
    fun decodeVectors() {
        for (v in vectors) {
            val def = Obd2Pids.ALL.getValue(v.pid)
            val data = bytes(v.hex)
            assertEquals(def.length, data.size, "vector length for PID 0x%02X".format(v.pid))
            assertEquals(v.expected, def.decode(data), 1e-9, "PID 0x%02X data %s".format(v.pid, v.hex))
        }
        assertEquals(Obd2Pids.ALL.keys, vectors.map { it.pid }.toSet(), "every catalogue PID has a vector")
    }

    @Test
    fun catalogueIsTheDocumentedSetWithConsistentFacts() {
        assertEquals(
            setOf(
                0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x1F, 0x21, 0x2F, 0x33,
                0x42, 0x43, 0x44, 0x45, 0x46, 0x49, 0x4A, 0x4C, 0x5C, 0x5E,
            ),
            Obd2Pids.ALL.keys,
        )
        for ((pid, def) in Obd2Pids.ALL) {
            val label = "PID 0x%02X".format(pid)
            assertEquals(pid, def.pid, label)
            assertTrue(!Obd2Pids.isBitmapPid(pid), "$label is a bitmap PID")
            assertTrue(def.length in 1..2 && def.name.isNotBlank() && def.unit.isNotBlank() && def.note.isNotBlank(), label)
            // The documented range is exactly what the encoding can express: nothing is clamped or invented.
            assertEquals(def.min, def.decode(ByteArray(def.length)), 1e-9, "$label min")
            assertEquals(def.max, def.decode(ByteArray(def.length) { 0xFF.toByte() }), 1e-9, "$label max")
            assertEquals(pid, Obd2Pids.pidOfParameterId(def.parameterId), label)
        }
    }

    @Test
    fun parameterIdsAreStrict() {
        assertEquals("obd.01.0C", Obd2Pids.parameterId(0x0C))
        assertEquals(0x5E, Obd2Pids.pidOfParameterId("obd.01.5E"))
        for (bad in listOf("obd.01.0c", "obd.01.C", "obd.01.0C0", "obd.09.02", "ssm.rpm", "")) assertNull(Obd2Pids.pidOfParameterId(bad), bad)
    }
}
