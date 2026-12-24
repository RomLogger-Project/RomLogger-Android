package io.github.zawa356.romlogger.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import io.github.zawa356.romlogger.core.config.BoundToken
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.config.TokenStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted payload: IV/nonce plus ciphertext (GCM tag appended). */
class SealedSecret(val iv: ByteArray, val ciphertext: ByteArray)

/** Pluggable symmetric cipher so the store can be tested where AndroidKeyStore is absent. */
interface SecretCipher {
    fun encrypt(plaintext: ByteArray): SealedSecret
    fun decrypt(sealed: SealedSecret): ByteArray
}

/** AES-256/GCM with a non-exportable key in AndroidKeyStore. */
class AndroidKeystoreCipher(private val alias: String = DEFAULT_ALIAS) : SecretCipher {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun encrypt(plaintext: ByteArray): SealedSecret {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key()) // keystore generates a random IV
        return SealedSecret(c.iv, c.doFinal(plaintext))
    }

    override fun decrypt(sealed: SealedSecret): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed.iv))
        return c.doFinal(sealed.ciphertext)
    }

    companion object {
        const val DEFAULT_ALIAS = "romlogger_agent_token_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/**
 * [TokenStore] keeping only ciphertext + IV in private SharedPreferences. The token is
 * never logged; failures are logged by exception class name only. An undecryptable
 * entry (e.g. key invalidated after a device reset) is removed and treated as absent,
 * so the user has to re-provision the token.
 */
class KeystoreTokenStore internal constructor(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher,
) : TokenStore {
    constructor(context: Context, cipher: SecretCipher = AndroidKeystoreCipher(), prefsName: String = PREFS_NAME) :
        this(context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE), cipher)

    @Synchronized
    override fun getToken(): String? {
        val iv = prefs.getString(K_IV, null) ?: return null
        val ct = prefs.getString(K_CT, null) ?: return null
        return try {
            String(cipher.decrypt(SealedSecret(b64d(iv), b64d(ct))), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "token undecryptable, cleared: ${e.javaClass.simpleName}")
            clear()
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "token entry corrupt, cleared")
            clear()
            null
        }
    }

    @Synchronized
    override fun setToken(token: String?) {
        if (token.isNullOrEmpty()) {
            clearOrThrow()
            return
        }
        val sealed = cipher.encrypt(token.toByteArray(Charsets.UTF_8))
        // A new token is unbound until setTokenOrigin()/setTokenFor() names its server.
        commitOrClear(prefs.edit().putString(K_IV, b64e(sealed.iv)).putString(K_CT, b64e(sealed.ciphertext)).remove(K_ORIGIN))
    }

    /** Stores the token and the server origin it belongs to in one commit. */
    @Synchronized
    override fun setTokenFor(token: String?, origin: String?) {
        if (token.isNullOrEmpty() || origin.isNullOrEmpty()) {
            clearOrThrow()
            return
        }
        val sealed = cipher.encrypt(token.toByteArray(Charsets.UTF_8))
        commitOrClear(prefs.edit().putString(K_IV, b64e(sealed.iv)).putString(K_CT, b64e(sealed.ciphertext))
            .putString(K_ORIGIN, origin))
    }

    /**
     * Token and origin under the same monitor as every write, so a concurrent
     * setTokenFor()/setToken()/clear can never yield one server's token with another's origin.
     */
    @Synchronized
    override fun getBoundToken(): BoundToken? {
        val token = getToken() ?: return null // reentrant; may clear a corrupt entry
        if (token.isEmpty()) return null
        return BoundToken(token, getTokenOrigin())
    }

    /** The origin is not secret; it only decides where the token may be sent. */
    @Synchronized
    override fun getTokenOrigin(): String? =
        if (prefs.contains(K_CT)) prefs.getString(K_ORIGIN, null) else null

    @Synchronized
    override fun setTokenOrigin(origin: String?) {
        if (!prefs.contains(K_CT)) return
        commitOrClear(prefs.edit().apply { if (origin == null) remove(K_ORIGIN) else putString(K_ORIGIN, origin) })
    }

    /** Best effort (read paths): returns whether the removal reached disk. */
    private fun clear(): Boolean = prefs.edit().remove(K_IV).remove(K_CT).remove(K_ORIGIN).commit()

    private fun clearOrThrow() {
        if (!clear()) throw StorageWriteException("token clear commit failed")
    }

    /**
     * SharedPreferences.commit() updates the in-memory map even when the disk write fails.
     * On failure the in-memory entry is removed as well, so this process never sends with a
     * token that will not survive a restart, and the caller is told.
     */
    private fun commitOrClear(editor: SharedPreferences.Editor) {
        if (editor.commit()) return
        clear()
        throw StorageWriteException("token commit failed")
    }

    companion object {
        const val PREFS_NAME = "romlogger_secret"
        private const val TAG = "KeystoreTokenStore"
        private const val K_IV = "token_iv"
        private const val K_CT = "token_ct"
        private const val K_ORIGIN = "token_origin"
        private fun b64e(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
        private fun b64d(s: String) = Base64.decode(s, Base64.NO_WRAP)
    }
}
