package io.github.zawa356.romlogger.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.enrollment.EnrolledCredentials
import io.github.zawa356.romlogger.core.enrollment.EnrollmentApplier
import io.github.zawa356.romlogger.core.enrollment.EnrollmentController
import io.github.zawa356.romlogger.core.enrollment.EnrollmentFailure
import io.github.zawa356.romlogger.core.enrollment.EnrollmentState
import io.github.zawa356.romlogger.core.enrollment.ExchangeResult
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.util.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random

/** Test-only cipher (XOR with random IV); not secure, only keeps plaintext out of the prefs. */
private class XorCipher : SecretCipher {
    override fun encrypt(plaintext: ByteArray): SealedSecret {
        val iv = Random.nextBytes(12)
        return SealedSecret(iv, ByteArray(plaintext.size) { (plaintext[it].toInt() xor iv[it % iv.size].toInt()).toByte() })
    }
    override fun decrypt(sealed: SealedSecret): ByteArray =
        ByteArray(sealed.ciphertext.size) { (sealed.ciphertext[it].toInt() xor sealed.iv[it % sealed.iv.size].toInt()).toByte() }
}

/**
 * SharedPreferences whose commit() can be made to return false. Like the platform
 * implementation, a failed commit still changes the in-memory map (apply()), so the tests
 * also cover "memory says yes, disk says no".
 */
private class FlakyPrefs(private val d: SharedPreferences) : SharedPreferences by d {
    /** Fails the Nth commit from now (1 = next); 0 = never. */
    var failNth = 0
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by d.edit() {
        private val e = this@FlakyPrefs.d.edit()
        override fun putString(k: String?, v: String?) = apply { e.putString(k, v) }
        override fun putInt(k: String?, v: Int) = apply { e.putInt(k, v) }
        override fun putLong(k: String?, v: Long) = apply { e.putLong(k, v) }
        override fun remove(k: String?) = apply { e.remove(k) }
        override fun commit(): Boolean {
            if (failNth > 0 && --failNth == 0) { e.apply(); return false }
            return e.commit()
        }
    }
}

/** Synthetic values only. */
@RunWith(RobolectricTestRunner::class)
class EnrollmentPersistenceFailureTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val url = "https://logger.example.test"
    private val oldDevice = "00000000-0000-4000-8000-000000000001"
    private val oldVehicle = "00000000-0000-4000-8000-000000000002"
    private val newDevice = "00000000-0000-4000-8000-0000000000a1"
    private val newVehicle = "00000000-0000-4000-8000-0000000000a2"
    private val oldToken = "synthetic-old-token-0000000000"
    private val newToken = "synthetic-new-token-1111111111"
    private val clock = Clock { 1_800_000_000_000L }

    private class Rig(val settingsPrefs: FlakyPrefs, val tokenPrefs: FlakyPrefs) {
        val settings = SharedPrefsSettingsRepository(settingsPrefs)
        val tokens = KeystoreTokenStore(tokenPrefs, XorCipher())
        val creds = ScopedCredentials(settings, tokens)
    }

    private fun rig(name: String): Rig {
        val r = Rig(FlakyPrefs(ctx.getSharedPreferences("s_$name", Context.MODE_PRIVATE)),
            FlakyPrefs(ctx.getSharedPreferences("t_$name", Context.MODE_PRIVATE)))
        r.creds.saveSettings(AppSettings(serverBaseUrl = url, deviceId = oldDevice, vehicleId = oldVehicle))
        r.creds.saveToken(oldToken)
        return r
    }

    private fun controller(r: Rig) = EnrollmentController(
        { _, _ -> ExchangeResult.Success(EnrolledCredentials(url, newDevice, newVehicle, "合成車両B", newToken)) },
        EnrollmentApplier { c -> r.creds.applyEnrollment(c.baseUrl, c.deviceId, c.vehicleId, c.vehicleDisplayName, c.deviceToken) },
        { false }, clock,
    )

    @Test fun settingsCommitFalseThrowsAndKeepsPreviousValue() {
        val r = rig("set")
        r.settingsPrefs.failNth = 1
        assertThrows(StorageWriteException::class.java) { r.settings.update { it.copy(ackedRetentionDays = 3) } }
        assertEquals(7, r.settings.settings.value.ackedRetentionDays)
    }

    @Test fun tokenCommitFalseThrowsAndLeavesNoUsableToken() {
        val r = rig("tok")
        r.tokenPrefs.failNth = 1
        assertThrows(StorageWriteException::class.java) { r.tokens.setTokenFor(newToken, url) }
        assertNull(r.tokens.getBoundToken())
    }

    /** Each of the three writes of applyEnrollment fails in turn: never "success", never partial credentials in use. */
    @Test fun enrollmentReportsFailureForEveryFailedWrite() {
        // applyEnrollment: token clear (token commit #1) -> settings (settings commit #1) -> new token (token commit #2).
        val cases = listOf<Pair<String, (Rig) -> Unit>>(
            "clear" to { r -> r.tokenPrefs.failNth = 1 },
            "settings" to { r -> r.settingsPrefs.failNth = 1 },
            "token" to { r -> r.tokenPrefs.failNth = 2 },
        )
        for ((name, arm) in cases) {
            val r = rig("enr_$name")
            arm(r)
            val c = controller(r)
            c.submit(url, "01234567")
            assertEquals(name, EnrollmentState.Failed(EnrollmentFailure.APPLY_FAILED), c.state.value)
            assertNull(name, r.creds.current())
            // After a restart (fresh stores on the same files) nothing mixes old and new either.
            val s2 = SharedPrefsSettingsRepository(ctx, "s_enr_$name")
            val t2 = KeystoreTokenStore(ctx, XorCipher(), "t_enr_$name")
            val scope = ScopedCredentials(s2, t2).current()
            if (scope != null) {
                val pair = scope.deviceId to scope.token
                assertTrue("$name mixed credentials", pair == (oldDevice to oldToken) || pair == (newDevice to newToken))
            }
        }
    }

    @Test fun successfulEnrollmentSurvivesRestart() {
        val r = rig("ok")
        val c = controller(r)
        c.submit(url, "01234567")
        assertEquals(EnrollmentState.Succeeded("合成車両B"), c.state.value)
        val scope = ScopedCredentials(SharedPrefsSettingsRepository(ctx, "s_ok"),
            KeystoreTokenStore(ctx, XorCipher(), "t_ok")).current()!!
        assertEquals(newDevice, scope.deviceId)
        assertEquals(newToken, scope.token)
        assertEquals("合成車両B", SharedPrefsSettingsRepository(ctx, "s_ok").settings.value.vehicleDisplayName)
    }
}
