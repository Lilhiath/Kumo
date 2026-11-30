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

    private val aead: Aead by lazy {
        AeadConfig.register()
        AndroidKeysetManager.Builder()
            .withSharedPref(context, KEYSET_NAME, KEYSET_PREFS)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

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
