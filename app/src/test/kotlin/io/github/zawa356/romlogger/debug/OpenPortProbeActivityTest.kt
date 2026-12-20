package io.github.zawa356.romlogger.debug

import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** Debug-only probe: with no adapter attached it reports so and touches no USB device. */
@RunWith(RobolectricTestRunner::class)
class OpenPortProbeActivityTest {
    @Test fun noDeviceIsReported() {
        val activity = Robolectric.buildActivity(OpenPortProbeActivity::class.java).setup().get()
        val text = (activity.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
            .getChildAt(0) as ScrollView).getChildAt(0) as TextView
        assertEquals(OpenPortProbeActivity.STATUS_NO_DEVICE, text.text.toString())
    }
}
