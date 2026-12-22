package io.github.zawa356.romlogger.service

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class RuntimePermissionsTest {
    private fun snap(sdk: Int, fine: Boolean = false, coarse: Boolean = false, notif: Boolean = false,
                     enabled: Boolean = true, usb: Boolean = true) =
        PermissionSnapshot(sdk, fine, coarse, if (sdk >= 33) notif else true, enabled, usb)

    private val loc = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    @Test fun requestsPerApiLevel() {
        // API 26..32: location only (notifications are install-time).
        for (sdk in 26..32) assertEquals("sdk $sdk", loc, RuntimePermissionPolicy.permissionsToRequest(snap(sdk)))
        // API 33..35: location + POST_NOTIFICATIONS.
        for (sdk in 33..35) {
            assertEquals("sdk $sdk", loc + Manifest.permission.POST_NOTIFICATIONS,
                RuntimePermissionPolicy.permissionsToRequest(snap(sdk)))
        }
    }

    @Test fun neverRequestsBackgroundLocationOrAnythingWhenGranted() {
        for (sdk in 26..35) {
            val all = RuntimePermissionPolicy.permissionsToRequest(snap(sdk))
            assertFalse(all.contains("android.permission.ACCESS_BACKGROUND_LOCATION"))
            assertTrue(RuntimePermissionPolicy.permissionsToRequest(snap(sdk, fine = true, notif = true)).isEmpty())
        }
    }

    @Test fun approximateOnlyMeansNoGnssAndFineIsStillRequested() {
        // AndroidGnssSource needs FINE (GPS_PROVIDER); coarse alone records no GNSS.
        val s = snap(34, coarse = true, notif = true)
        assertEquals(loc, RuntimePermissionPolicy.permissionsToRequest(s))
        val n = RuntimePermissionPolicy.notes(s).single()
        assertEquals(NoteLevel.CAUTION, n.level)
        assertTrue(n.text.contains("GNSS未記録"))
    }

    @Test fun syntheticGnssModeDoesNotClaimGnssIsNotRecorded() {
        // MOCK GNSS never reads the location provider: the note must not say "GNSS未記録"
        // while the meter shows synthetic GNSS being acquired (S3-C finding 4).
        val none = RuntimePermissionPolicy.notes(snap(34, notif = true), syntheticGnss = true).single()
        assertEquals(NoteLevel.INFO, none.level)
        assertFalse(none.text.contains("GNSS未記録"))
        assertTrue(none.text.contains("合成GNSSは継続"))
        val coarse = RuntimePermissionPolicy.notes(snap(34, coarse = true, notif = true), syntheticGnss = true).single()
        assertEquals(NoteLevel.INFO, coarse.level)
        assertFalse(coarse.text.contains("GNSS未記録"))
        // Real (device sensor) mode keeps the caution; granted fine location gives no note.
        assertEquals(NoteLevel.CAUTION, RuntimePermissionPolicy.notes(snap(34, notif = true), syntheticGnss = false).single().level)
        assertTrue(RuntimePermissionPolicy.notes(snap(34, fine = true, notif = true), syntheticGnss = true).isEmpty())
    }

    @Test fun autoPromptOnlyOnUserLaunchAndOnce() {
        val s = snap(33)
        assertTrue(RuntimePermissionPolicy.shouldAutoPrompt(s, launchedByUsbAttach = false, alreadyAsked = false))
        assertFalse(RuntimePermissionPolicy.shouldAutoPrompt(s, launchedByUsbAttach = true, alreadyAsked = false))
        assertFalse(RuntimePermissionPolicy.shouldAutoPrompt(s, launchedByUsbAttach = false, alreadyAsked = true))
        assertFalse(RuntimePermissionPolicy.shouldAutoPrompt(snap(33, fine = true, notif = true), false, false))
    }

    @Test fun notesExplainConsequencesWithoutBlockingLogging() {
        val n = RuntimePermissionPolicy.notes(snap(33, usb = false))
        assertEquals(
            listOf(NoteLevel.CAUTION, NoteLevel.INFO, NoteLevel.CAUTION),
            n.map { it.level },
        )
        assertTrue(n[0].text.contains("ECU/IMUは継続"))
        assertTrue(RuntimePermissionPolicy.notes(snap(30, fine = true, enabled = false)).single().text.startsWith("通知オフ"))
        assertTrue(RuntimePermissionPolicy.notes(snap(35, fine = true, notif = true)).isEmpty())
    }

    @Config(sdk = [33])
    @Test fun readsGrantedPermissionsOnApi33() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val ctx = app
        assertFalse(PermissionSnapshot.read(ctx).anyLocation)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        val s = PermissionSnapshot.read(ctx)
        assertEquals(33, s.sdkInt)
        assertTrue(s.coarseLocation)
        assertFalse(s.fineLocation)
        assertTrue(s.postNotifications)
        assertTrue(RuntimePermissionPolicy.permissionsToRequest(s).contains(Manifest.permission.ACCESS_FINE_LOCATION))
    }

    @Config(sdk = [28])
    @Test fun notificationsAreInstallTimeBeforeApi33() {
        val s = PermissionSnapshot.read(ApplicationProvider.getApplicationContext())
        assertTrue(s.postNotifications)
        assertFalse(RuntimePermissionPolicy.permissionsToRequest(s).contains(Manifest.permission.POST_NOTIFICATIONS))
    }

    @Test fun appSettingsIntentTargetsThisPackage() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        val i = PermissionSnapshot.appSettingsIntent(ctx)
        assertEquals("package:${ctx.packageName}", i.data.toString())
    }

    @Test fun prefsDefaultsAndPersistence() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        val p = RuntimePrefs(ctx)
        assertEquals(RuntimePrefs.DEFAULT_USB_AUTO_START, p.usbAutoStart.value)
        assertFalse(p.permissionsAsked)
        assertFalse(p.usbStartedRun)
        p.setUsbAutoStart(false)
        p.permissionsAsked = true
        p.usbStartedRun = true
        val again = RuntimePrefs(ctx)
        assertFalse(again.usbAutoStart.value)
        assertTrue(again.permissionsAsked)
        assertTrue(again.usbStartedRun)
    }

    @Test fun gnssUploadDefaultsOnAndPersistsDurably() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        val p = RuntimePrefs(ctx)
        assertTrue(p.gnssUpload.value)
        assertTrue(p.commitGnssUpload(false))
        assertFalse(p.gnssUpload.value)
        assertFalse(RuntimePrefs(ctx).gnssUpload.value)
    }

    @Test fun remoteChangesDefaultOffAndPersistUntilTurnedOff() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        val p = RuntimePrefs(ctx)
        assertFalse(p.remoteChangesAllowed.value)
        assertTrue(p.setRemoteChangesAllowed(true))
        assertTrue(p.remoteChangesAllowed.value)
        assertTrue("kept after a process restart", RuntimePrefs(ctx).remoteChangesAllowed.value)
        assertTrue(p.setRemoteChangesAllowed(false))
        assertFalse(p.remoteChangesAllowed.value)
        assertFalse(RuntimePrefs(ctx).remoteChangesAllowed.value)
    }

    @Test fun remoteChangesWithWrongStoredTypeStayOff() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(RuntimePrefs.FILE, android.content.Context.MODE_PRIVATE)
            .edit().putString("remote_measurement_changes_allowed", "yes").commit()
        assertFalse(RuntimePrefs(ctx).remoteChangesAllowed.value)
    }

    @Test fun gnssUploadWithWrongStoredTypeFallsBackToDefaultOn() {
        val ctx: Application = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(RuntimePrefs.FILE, android.content.Context.MODE_PRIVATE)
            .edit().putString("gnss_upload_enabled", "no").commit()
        assertTrue(RuntimePrefs(ctx).gnssUpload.value)
    }
}
