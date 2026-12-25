package io.github.zawa356.romlogger.core.config.display

import io.github.zawa356.romlogger.core.acquisition.LatestValue
import io.github.zawa356.romlogger.core.acquisition.ValuePeak
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.model.StandardParameters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisplayPresetTest {
    private fun widget(
        id: String = "ecu.engine_speed", style: String = "ANALOG", min: Double = 0.0, max: Double = 8000.0,
        decimals: Int = 0, warnLow: Double? = null, warnHigh: Double? = null, scale: Double = 1.0,
    ) = DisplayWidget(id, "L", "u", style, min, max, warnLow, warnHigh, decimals, 2000, scale)

    private fun preset(vararg w: DisplayWidget) = DisplayPreset(1, "p", 1, "P", w.toList())

    private fun rejected(p: DisplayPreset): List<String> =
        assertIs<PresetValidation.Rejected>(DisplayPresetValidator.validate(p)).reasons

    @Test fun peaksAreShownInTheUnitOfTheWidget() {
        val now = 1_000_000L
        val latest = LatestValue(ParamValue("ecu.engine_speed", 10.0), ChannelKind.ECU, Provenance.MEASURED, now)
        val w = widget(min = -100.0, max = 100.0, decimals = 1)
        val d = WidgetStateResolver.resolve(w, latest, now, ValuePeak(-50.0, 250.0))
        assertEquals(PeakDisplay("-50.0", 0.25f) to PeakDisplay("250.0", 1f), d.peakLow to d.peakHigh)
        // A negative scale swaps the two.
        val n = WidgetStateResolver.resolve(w.copy(scale = -1.0), latest, now, ValuePeak(-50.0, 20.0))
        assertEquals("-20.0" to "50.0", n.peakLow!!.text to n.peakHigh!!.text)
        assertNull(WidgetStateResolver.resolve(w, latest, now).peakHigh)
        assertNull(WidgetStateResolver.resolve(w, null, now, ValuePeak(1.0, 2.0)).peakHigh)
    }

    @Test fun builtInsLoadAndUseKnownParameters() {
        val ids = BuiltInDisplayPresets.all.map { it.presetId }
        assertEquals(listOf("standard", "engine", "driving", "logger", "monitor"), ids)
        for (p in BuiltInDisplayPresets.all) {
            val r = assertIs<PresetValidation.Accepted>(DisplayPresetValidator.validate(p))
            assertEquals(emptyList(), r.unknownParameterIds, p.presetId)
            p.widgets.forEach { assertTrue(StandardParameters.byId(it.parameterId) != null) }
        }
        // R4: rpm/boost analog first, IAM/knock/coolant numeric in Standard
        val std = BuiltInDisplayPresets.byId("standard")!!
        assertEquals(WidgetStyle.ANALOG, std.widgets.first { it.parameterId == "ecu.engine_speed" }.widgetStyle)
        assertEquals(WidgetStyle.ANALOG, std.widgets.first { it.parameterId == "ecu.boost" }.widgetStyle)
        assertEquals(WidgetStyle.DIGITAL, std.widgets.first { it.parameterId == "ecu.iam" }.widgetStyle)
        val monitor = BuiltInDisplayPresets.byId("monitor")!!.widgets.map { it.parameterId }
        assertTrue(monitor.none { it in setOf("ecu.engine_speed", "ecu.coolant_temp", "ecu.vehicle_speed") }, "on the car's own meter")
        assertTrue(BuiltInProfiles.byId("vehicle_monitor")!!.ecuParameters.containsAll(monitor), "shown items are measured")
        val driving = BuiltInDisplayPresets.byId("driving")!!
        assertTrue(driving.widgets.any { it.parameterId == "gnss.speed" })
        assertTrue(driving.widgets.any { it.parameterId.startsWith("imu.acc") })
    }

    @Test fun resolveFallsBackToStandard() {
        assertEquals("standard", BuiltInDisplayPresets.resolve("nope").presetId)
        assertEquals("standard", BuiltInDisplayPresets.resolve(null).presetId)
        assertEquals("logger", BuiltInDisplayPresets.resolve("logger").presetId)
    }

    @Test fun jsonRoundTrip() {
        val p = BuiltInDisplayPresets.byId("engine")!!
        val back = assertIs<PresetValidation.Accepted>(DisplayPresetValidator.decode(DisplayPresetValidator.encode(p)))
        assertEquals(p, back.preset)
    }

    @Test fun rejectsUnknownStyle() {
        assertTrue(rejected(preset(widget(style = "SPARKLE"))).any { "style" in it })
    }

    @Test fun rejectsMinNotBelowMax() {
        assertTrue(rejected(preset(widget(min = 10.0, max = 10.0))).any { "min" in it })
        assertTrue(rejected(preset(widget(min = Double.NaN))).any { "有限" in it })
    }

    @Test fun rejectsDuplicateParameter() {
        assertTrue(rejected(preset(widget(), widget())).any { "重複" in it })
    }

    @Test fun rejectsTooManyWidgets() {
        val ws = (0..DisplayPresetValidator.MAX_WIDGETS).map { widget(id = "x.p$it") }.toTypedArray()
        assertTrue(rejected(preset(*ws)).any { "多すぎ" in it })
    }

    @Test fun rejectsBadDecimalsScaleAndWarnOrder() {
        assertTrue(rejected(preset(widget(decimals = 9))).any { "decimals" in it })
        assertTrue(rejected(preset(widget(decimals = -1))).any { "decimals" in it })
        assertTrue(rejected(preset(widget(scale = 0.0))).any { "scale" in it })
        assertTrue(rejected(preset(widget(warnLow = 5.0, warnHigh = 1.0))).any { "warnLow" in it })
    }

    @Test fun rejectsBadSchemaAndEmpty() {
        val r = rejected(DisplayPreset(2, "Bad Id!", 0, " ", emptyList()))
        assertTrue(r.any { "schemaVersion" in it })
        assertTrue(r.any { "presetId" in it })
        assertTrue(r.any { "version" in it })
        assertTrue(r.any { "name" in it })
        assertTrue(r.any { "widgets" in it })
    }

    @Test fun rejectsMalformedJsonAndUnknownKeys() {
        assertIs<PresetValidation.Rejected>(DisplayPresetValidator.decode("{not json"))
        assertIs<PresetValidation.Rejected>(DisplayPresetValidator.decode("""{"schemaVersion":1}"""))
        val withExtra = DisplayPresetValidator.encode(preset(widget())).replace("{\"schemaVersion\"", "{\"evil\":1,\"schemaVersion\"")
        assertIs<PresetValidation.Rejected>(DisplayPresetValidator.decode(withExtra))
    }

    @Test fun unknownParameterIdAllowedAndShownNotReceived() {
        val r = assertIs<PresetValidation.Accepted>(DisplayPresetValidator.validate(preset(widget(id = "ecu.p8_custom"))))
        assertEquals(listOf("ecu.p8_custom"), r.unknownParameterIds)
        val d = WidgetStateResolver.resolve(r.preset.widgets[0], null, 1000)
        assertEquals(Freshness.NOT_RECEIVED, d.freshness)
        assertEquals("未取得", d.text)
    }
}

class WidgetStateResolverTest {
    private val rpm = DisplayWidget("ecu.engine_speed", "RPM", "rpm", "ANALOG", 0.0, 8000.0, null, 7000.0, 0, 2000)
    private fun lv(v: Double, at: Long, prov: Provenance = Provenance.SYNTHETIC) =
        LatestValue(ParamValue("ecu.engine_speed", v), ChannelKind.ECU, prov, at)

    @Test fun notReceivedNeverShowsZero() {
        val d = WidgetStateResolver.resolve(rpm, null, 10_000)
        assertEquals(Freshness.NOT_RECEIVED, d.freshness)
        assertEquals("未取得", d.text)
        assertNotEquals("0", d.text)
        assertNull(d.value); assertNull(d.fraction); assertNull(d.provenance); assertNull(d.ageMs)
    }

    @Test fun freshThenStale() {
        val fresh = WidgetStateResolver.resolve(rpm, lv(3000.0, 9_000), 10_000)
        assertEquals(Freshness.FRESH, fresh.freshness)
        assertEquals("3000", fresh.text)
        assertEquals(0.375f, fresh.fraction)
        assertEquals(1000L, fresh.ageMs)
        val stale = WidgetStateResolver.resolve(rpm, lv(3000.0, 7_000), 10_000)
        assertEquals(Freshness.STALE, stale.freshness)
        assertEquals("3000", stale.text)
    }

    @Test fun futureTimestampCountsAsFresh() {
        val d = WidgetStateResolver.resolve(rpm, lv(1.0, 20_000), 10_000)
        assertEquals(0L, d.ageMs)
        assertEquals(Freshness.FRESH, d.freshness)
    }

    @Test fun provenanceIsCarried() {
        assertEquals(Provenance.SYNTHETIC, WidgetStateResolver.resolve(rpm, lv(1.0, 0), 0).provenance)
        assertEquals(Provenance.MEASURED, WidgetStateResolver.resolve(rpm, lv(1.0, 0, Provenance.MEASURED), 0).provenance)
    }

    @Test fun warningsAndClamp() {
        val hi = WidgetStateResolver.resolve(rpm, lv(9000.0, 0), 0)
        assertEquals(WarningLevel.HIGH, hi.warning)
        assertEquals(1f, hi.fraction)
        val iam = DisplayWidget("ecu.iam", "IAM", "", "DIGITAL", 0.0, 1.0, 0.99, null, 3, 5000)
        val low = WidgetStateResolver.resolve(iam, LatestValue(ParamValue("ecu.iam", 0.5), ChannelKind.ECU, Provenance.SYNTHETIC, 0), 0)
        assertEquals(WarningLevel.LOW, low.warning)
        assertEquals("0.500", low.text)
        val ok = WidgetStateResolver.resolve(rpm, lv(-50.0, 0), 0)
        assertEquals(WarningLevel.NONE, ok.warning)
        assertEquals(0f, ok.fraction)
    }

    @Test fun scaleConvertsUnits() {
        val w = DisplayWidget("gnss.speed", "GNSS", "km/h", "DIGITAL", 0.0, 260.0, null, null, 0, 3000, 3.6)
        val d = WidgetStateResolver.resolve(w, LatestValue(ParamValue("gnss.speed", 10.0), ChannelKind.GNSS, Provenance.MEASURED, 0), 0)
        assertEquals("36", d.text)
    }

    @Test fun formatter() {
        assertEquals("0", GaugeValueFormatter.format(-0.2, 0))
        assertEquals("0.00", GaugeValueFormatter.format(-0.001, 2))
        assertEquals("-1.5", GaugeValueFormatter.format(-1.5, 1))
        assertEquals("1.235", GaugeValueFormatter.format(1.23456, 3))
        assertEquals("0.5s", GaugeValueFormatter.ageText(500))
        assertEquals("12s", GaugeValueFormatter.ageText(12_400))
        assertEquals("3min", GaugeValueFormatter.ageText(180_000))
    }

    @Test fun resolveAllKeepsPresetOrder() {
        val p = BuiltInDisplayPresets.byId("standard")!!
        val all = WidgetStateResolver.resolveAll(p, mapOf("ecu.engine_speed" to lv(800.0, 0)), 0)
        assertEquals(p.widgets.map { it.parameterId }, all.map { it.parameterId })
        assertEquals(1, all.count { it.freshness != Freshness.NOT_RECEIVED })
    }
}
