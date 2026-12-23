package io.github.zawa356.romlogger.core.config.display

/** What the meter shows while recording when the display preset names ECU items that are not measured. */
object MeasuredDisplay {
    /**
     * [preset] with each ECU item outside [measured] replaced by a measured one it does not show yet, or
     * removed when none is left: an item that is not measured can never get a value. A measured item without
     * a value keeps its place, and so do GNSS and IMU items. [widget] = how an added item looks.
     */
    fun of(preset: DisplayPreset, measured: List<String>, widget: (String) -> DisplayWidget?): DisplayPreset {
        val ecu = measured.filter { it.startsWith(ECU) }
        val idle = preset.widgets.filter { it.parameterId.startsWith(ECU) && it.parameterId !in ecu }
        if (ecu.isEmpty() || idle.isEmpty()) return preset
        val shown = preset.widgets.mapTo(HashSet()) { it.parameterId }
        val more = ecu.asSequence().filter { it !in shown }.mapNotNull(widget).iterator()
        val widgets = preset.widgets.mapNotNull { if (it !in idle) it else if (more.hasNext()) more.next() else null }
        return preset.copy(widgets = widgets)
    }

    private const val ECU = "ecu."
}
