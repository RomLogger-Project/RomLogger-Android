package io.github.zawa356.romlogger

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceFormTest {
    @Test fun aPhoneIsSmallAndUpright() = assertTrue(DeviceForm.isPhone(411, 1080, 2400))

    @Test fun aHeadUnitIsNoPhoneWhateverItsDensity() {
        assertFalse(DeviceForm.isPhone(720, 1280, 720))
        assertFalse(DeviceForm.isPhone(480, 1280, 720))
    }

    @Test fun aTabletIsNoPhone() = assertFalse(DeviceForm.isPhone(800, 1600, 2560))

    @Test fun onlyAPhoneMayTurn() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, DeviceForm.orientation(phone = true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, DeviceForm.orientation(phone = false))
    }
}
