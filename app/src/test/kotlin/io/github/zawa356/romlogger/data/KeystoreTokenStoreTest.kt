package io.github.zawa356.romlogger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.security.GeneralSecurityException
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Test-only cipher: XOR with a random IV. Not secure; only proves the store never keeps plaintext. */
private class FakeCipher : SecretCipher {
    var failDecrypt = false
    override fun encrypt(plaintext: ByteArray): SealedSecret {
        val iv = Random.nextBytes(12)
        return SealedSecret(iv, ByteArray(plaintext.size) { (plaintext[it].toInt() xor iv[it % iv.size].toInt() xor 0x5a).toByte() })
    }
    override fun decrypt(sealed: SealedSecret): ByteArray {
        if (failDecrypt) throw GeneralSecurityException("key gone")
        val iv = sealed.iv
        return ByteArray(sealed.ciphertext.size) { (sealed.ciphertext[it].toInt() xor iv[it % iv.size].toInt() xor 0x5a).toByte() }
    }
}

@RunWith(RobolectricTestRunner::class)
class KeystoreTokenStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dummy = "dummy-test-token-not-a-secret-0123456789"

    @Test fun roundTripWithoutPlaintextAtRest() {
        val cipher = FakeCipher()
        val store = KeystoreTokenStore(ctx, cipher, "t_tok1")
        assertNull(store.getToken())
        store.setToken(dummy)
        assertEquals(dummy, store.getToken())
        val stored = ctx.getSharedPreferences("t_tok1", Context.MODE_PRIVATE).all.values.joinToString("|")
        assertFalse("plaintext persisted", stored.contains(dummy))
        assertTrue(stored.isNotEmpty())
        // New instance reads the same ciphertext.
        assertEquals(dummy, KeystoreTokenStore(ctx, cipher, "t_tok1").getToken())
    }

    @Test fun nullOrEmptyClears() {
        val store = KeystoreTokenStore(ctx, FakeCipher(), "t_tok2")
        store.setToken(dummy)
        store.setToken(null)
        assertNull(store.getToken())
        assertTrue(ctx.getSharedPreferences("t_tok2", Context.MODE_PRIVATE).all.isEmpty())
        store.setToken(dummy)
        store.setToken("")
        assertNull(store.getToken())
    }

    @Test fun undecryptableEntryIsClearedAndAbsent() {
        val cipher = FakeCipher()
        val store = KeystoreTokenStore(ctx, cipher, "t_tok3")
        store.setToken(dummy)
        cipher.failDecrypt = true
        assertNull(store.getToken())
        assertTrue(ctx.getSharedPreferences("t_tok3", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun originIsBoundAndClearedWithTheToken() {
        val store = KeystoreTokenStore(ctx, FakeCipher(), "t_tok4")
        store.setTokenFor("dummy-a", "https://a.example")
        assertEquals("https://a.example", store.getTokenOrigin())
        // A plain setToken() leaves the new token unbound (never sent by the app wiring).
        store.setToken("dummy-b")
        assertEquals(null, store.getTokenOrigin())
        store.setTokenFor("dummy-c", "https://c.example")
        store.setToken(null)
        assertEquals(null, store.getToken())
        assertEquals(null, store.getTokenOrigin())
        // No origin -> nothing stored.
        store.setTokenFor("dummy-d", null)
        assertEquals(null, store.getToken())
    }
}
