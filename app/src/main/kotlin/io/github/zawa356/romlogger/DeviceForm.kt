package io.github.zawa356.romlogger

import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.view.Display

/** What kind of screen the app runs on. Head units and tablets keep the behaviour they always had. */
object DeviceForm {
    private const val TABLET_SW_DP = 600

    /**
     * A phone is small and its panel is upright by nature. The width alone is not enough: a head unit
     * with a high density can be below 600 dp too, but its panel is wide.
     */
    internal fun isPhone(smallestWidthDp: Int, panelWidth: Int, panelHeight: Int): Boolean =
        smallestWidthDp < TABLET_SW_DP && panelHeight > panelWidth

    fun isPhone(context: Context): Boolean {
        val panel = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return false
        return isPhone(context.resources.configuration.smallestScreenWidthDp, panel.physicalWidth, panel.physicalHeight)
    }

    /** Phones follow the rotation setting of the user (holders are upright or sideways); others stay sideways. */
    fun orientation(phone: Boolean): Int =
        if (phone) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
}
