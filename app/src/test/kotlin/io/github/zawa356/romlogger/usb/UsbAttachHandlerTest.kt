package io.github.zawa356.romlogger.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UsbAttachHandlerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val key = UsbDeviceKey(0x0403, 0xcc4d)

    @Test fun pendingThenGranted() {
        val h = UsbAttachHandler(ctx)
        var requested = 0
        h.onDeviceAttached(key, hasPermission = false) { requested++ }
        assertEquals(1, requested)
        assertEquals(UsbAttachState.PERMISSION_PENDING, h.state.value)
        assertEquals(key, h.device.value)
        h.onPermissionResult(key, granted = true)
        assertEquals(UsbAttachState.ATTACHED_UNSUPPORTED, h.state.value)
    }

    @Test fun pendingThenDenied() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, false) {}
        h.onPermissionResult(key, granted = false)
        assertEquals(UsbAttachState.PERMISSION_DENIED, h.state.value)
    }

    @Test fun alreadyPermittedSkipsRequest() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, hasPermission = true) { error("must not request") }
        assertEquals(UsbAttachState.ATTACHED_UNSUPPORTED, h.state.value)
    }

    @Test fun grantedCurrentOnlyForTheTrackedPermittedDevice() {
        val h = UsbAttachHandler(ctx)
        val other = UsbDeviceKey(0x0403, 0x6001)
        h.onDeviceAttached(key, hasPermission = false) {}
        org.junit.Assert.assertFalse(h.isGrantedCurrent(key)) // pending: wait for the grant
        h.onPermissionResult(key, granted = true)
        assertTrue(h.isGrantedCurrent(key))
        // A second device attached while the adapter is in use is ignored, not an attach event.
        h.onDeviceAttached(other, hasPermission = true) {}
        org.junit.Assert.assertFalse(h.isGrantedCurrent(other))
        assertTrue(h.isGrantedCurrent(key))
    }

    @Test fun staleAnswerForOtherDeviceIgnored() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, false) {}
        h.onPermissionResult(UsbDeviceKey(1, 2), granted = true)
        assertEquals(UsbAttachState.PERMISSION_PENDING, h.state.value)
    }

    @Test fun requestFailureIsDenied() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, false) { throw SecurityException("x") }
        assertEquals(UsbAttachState.PERMISSION_DENIED, h.state.value)
    }

    @Test fun detachAndDevicelessIntentResetToNone() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, true) {}
        h.handleIntent(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED))
        assertEquals(UsbAttachState.NONE, h.state.value)
        assertNull(h.device.value)
        h.handleIntent(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)) // no EXTRA_DEVICE
        assertEquals(UsbAttachState.NONE, h.state.value)
        h.handleIntent(null)
        assertEquals(UsbAttachState.NONE, h.state.value)
    }

    @Test fun pendingIntentIsMutableAndExplicitOnApi31Plus() {
        assertTrue(UsbAttachHandler.pendingIntentFlags(31) and PendingIntent.FLAG_MUTABLE != 0)
        assertEquals(0, UsbAttachHandler.pendingIntentFlags(30) and PendingIntent.FLAG_MUTABLE)
        assertEquals(ctx.packageName, UsbAttachHandler.permissionIntent(ctx).`package`)
        assertEquals("0403:cc4d", key.toString())
    }

    @Test fun detachOfAnotherDeviceIsIgnored() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, true) {}
        h.onDetached(UsbDeviceKey(0x1234, 0x5678))
        assertEquals(UsbAttachState.ATTACHED_UNSUPPORTED, h.state.value)
        h.onDetached(key)
        assertEquals(UsbAttachState.NONE, h.state.value)
    }

    @Test fun duplicateAttachWhilePendingDoesNotAskTwice() {
        val h = UsbAttachHandler(ctx)
        var requested = 0
        h.onDeviceAttached(key, false) { requested++ }
        h.onDeviceAttached(key, false) { requested++ }
        assertEquals(1, requested)
        assertEquals(UsbAttachState.PERMISSION_PENDING, h.state.value)
    }

    @Test fun lateDetachOfTheOldNameDoesNotHideTheReattachedAdapter() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, true, "old") {}
        h.onDeviceAttached(key, true, "new") {}
        h.onDetached(key, "old")
        assertEquals(UsbAttachState.ATTACHED_UNSUPPORTED, h.state.value)
        h.onDetached(key, "new")
        assertEquals(UsbAttachState.NONE, h.state.value)
    }

    @Test fun reattachedAdapterIsAskedForAgainAndTheOldAnswerIsIgnored() {
        val h = UsbAttachHandler(ctx)
        var requested = 0
        h.onDeviceAttached(key, false, "old") { requested++ }
        h.onDeviceAttached(key, false, "new") { requested++ }
        assertEquals(2, requested)
        h.onPermissionResult(key, granted = false, name = "old")
        assertEquals(UsbAttachState.PERMISSION_PENDING, h.state.value)
        h.onPermissionResult(key, granted = true, name = "new")
        assertEquals(UsbAttachState.ATTACHED_UNSUPPORTED, h.state.value)
    }

    @Test fun systemDetachBroadcastIsReceivedWithoutActivity() {
        val h = UsbAttachHandler(ctx)
        h.onDeviceAttached(key, true) {}
        ctx.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(UsbAttachState.NONE, h.state.value)
        h.close()
    }

    @Test fun secondDeviceDoesNotHideAdapterDetach() {
        val h = UsbAttachHandler(ctx)
        val other = UsbDeviceKey(0x0403, 0x6001)
        h.onDeviceAttached(key, true) {}
        h.onDeviceAttached(other, false) { error("must not ask for a second device while the adapter is in use") }
        assertEquals(key, h.device.value)
        h.onDetached(key)
        assertEquals(UsbAttachState.NONE, h.state.value)
    }

    @Test fun knownAdaptersMatchTheManifestFilter() {
        val xml = ctx.resources.getXml(io.github.zawa356.romlogger.R.xml.usb_device_filter)
        val keys = HashSet<UsbDeviceKey>()
        while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (xml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && xml.name == "usb-device") {
                keys += UsbDeviceKey(xml.getAttributeIntValue(null, "vendor-id", -1), xml.getAttributeIntValue(null, "product-id", -1))
            }
        }
        assertEquals(keys, UsbAttachHandler.KNOWN_ADAPTERS)
    }
}
