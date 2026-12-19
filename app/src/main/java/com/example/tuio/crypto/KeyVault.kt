package com.example.tuio.crypto

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager

/**
 * Local vault for secrets.
 *
 * - A master key lives in the Android Keystore (hardware TEE / StrongBox if available) and never
 *   leaves the security chip.
 * - With that key Tink protects an AES-256-GCM keyset, used to encrypt all of the app's secrets
 *   (private keys, database passphrase).
 * - ONLY already-encrypted data is written to SharedPreferences.
 */
class KeyVault(context: Context) {

    private val prefs = context.getSharedPreferences(SECRETS_PREFS, Context.MODE_PRIVATE)

    // Retried at every access until it succeeds (a Kotlin lazy that throws is not cached).
    private val manager: AndroidKeysetManager by lazy {
        AeadConfig.register()
        KeystoreKeysets.build(context, KEYSET_NAME, KEYSET_PREFS, KeyTemplates.get("AES256_GCM"), MASTER_KEY_URI)
    }

    private val aead: Aead by lazy {
        manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    /**
     * Opens (or, the first time, creates) the vault key. Throws [KeystoreUnavailableException] when
     * this phone's Keystore can't protect a new key: Kumo then shows the error screen instead of
     * creating an account whose keys would not be protected.
     */
    fun open() { aead }

    /** False only for an installation whose keyset was written in clear by an older version. */
    val usesKeystore: Boolean get() = manager.isUsingKeystore

    /**
     * Encrypts and stores [value]; the field name is used as associated data (AAD).
     * [now] = write to disk immediately (e.g. during a crash, before the process dies).
     */
    fun put(name: String, value: ByteArray, now: Boolean = false) {
        val ct = aead.encrypt(value, name.toByteArray())
        prefs.edit(commit = now) { putString(name, Base64.encodeToString(ct, Base64.NO_WRAP)) }
    }

    fun remove(name: String) = prefs.edit { remove(name) }

    /** Names of the secrets starting with [prefix] (without decrypting them). */
    fun names(prefix: String): List<String> = prefs.all.keys.filter { it.startsWith(prefix) }

    fun get(name: String): ByteArray? {
        val stored = prefs.getString(name, null) ?: return null
        return aead.decrypt(Base64.decode(stored, Base64.NO_WRAP), name.toByteArray())
    }

    fun contains(name: String): Boolean = prefs.contains(name)

    /** All secrets whose name starts with [prefix], decrypted (used only by the encrypted backup). */
    fun entries(prefix: String): Map<String, ByteArray> =
        prefs.all.keys.filter { it.startsWith(prefix) }.associateWith { requireNotNull(get(it)) }

    /** Deletes all secrets (e.g. "delete account"). */
    fun wipe() = prefs.edit { clear() }

    private companion object {
        const val SECRETS_PREFS = "tuio_vault"
        const val KEYSET_PREFS = "tuio_keyset"
        const val KEYSET_NAME = "tuio_master_keyset"
        const val MASTER_KEY_URI = "android-keystore://tuio_master_key"
    }
}
