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
 * Cassaforte locale dei segreti.
 *
 * - Una chiave master vive nell'Android Keystore (hardware TEE / StrongBox se presente) e non
 *   lascia mai il chip di sicurezza.
 * - Con quella chiave Tink protegge un keyset AES-256-GCM, usato per cifrare tutti i segreti
 *   dell'app (chiavi private, passphrase del database).
 * - Nelle SharedPreferences finiscono SOLO dati già cifrati.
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
     * Cifra e salva [value]; il nome del campo è usato come dato associato (AAD).
     * [now] = scrittura immediata su disco (es. durante un crash, prima che il processo muoia).
     */
    fun put(name: String, value: ByteArray, now: Boolean = false) {
        val ct = aead.encrypt(value, name.toByteArray())
        prefs.edit(commit = now) { putString(name, Base64.encodeToString(ct, Base64.NO_WRAP)) }
    }

    fun remove(name: String) = prefs.edit { remove(name) }

    /** Nomi dei segreti che iniziano con [prefix] (senza decifrarli). */
    fun names(prefix: String): List<String> = prefs.all.keys.filter { it.startsWith(prefix) }

    fun get(name: String): ByteArray? {
        val stored = prefs.getString(name, null) ?: return null
        return aead.decrypt(Base64.decode(stored, Base64.NO_WRAP), name.toByteArray())
    }

    fun contains(name: String): Boolean = prefs.contains(name)

    /** Tutti i segreti il cui nome inizia con [prefix], decifrati (usato solo dal backup cifrato). */
    fun entries(prefix: String): Map<String, ByteArray> =
        prefs.all.keys.filter { it.startsWith(prefix) }.associateWith { requireNotNull(get(it)) }

    /** Cancella tutti i segreti (es. "elimina account"). */
    fun wipe() = prefs.edit { clear() }

    private companion object {
        const val SECRETS_PREFS = "tuio_vault"
        const val KEYSET_PREFS = "tuio_keyset"
        const val KEYSET_NAME = "tuio_master_keyset"
        const val MASTER_KEY_URI = "android-keystore://tuio_master_key"
    }
}
