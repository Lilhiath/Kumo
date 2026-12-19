package com.example.tuio.crypto

import android.content.Context
import androidx.core.content.edit
import com.google.crypto.tink.KeyTemplate
import com.google.crypto.tink.integration.android.AndroidKeysetManager

/**
 * The phone's Android Keystore can't protect Kumo's keys (broken or missing secure hardware,
 * modified system, a bug in the manufacturer's software). Kumo itself is fine: it refuses to
 * create keys that would not be protected.
 */
class KeystoreUnavailableException(cause: Throwable? = null) :
    java.security.GeneralSecurityException("Android Keystore not usable on this phone", cause)

/**
 * Tink keysets protected by a master key in the Android Keystore.
 *
 * When the Keystore fails while a NEW keyset is created, Tink does not fail: it writes the keyset
 * unencrypted to the app's preferences (AndroidKeysetManager javadoc: "keysets will be stored in
 * cleartext"). Kumo never accepts that for a new keyset: the cleartext keyset is deleted and
 * [KeystoreUnavailableException] is thrown, so no secret is ever protected by it.
 *
 * Existing keysets are read exactly as before (an installation that already has one is never
 * locked out of its data).
 */
object KeystoreKeysets {

    /** [masterKeyUri] null only in tests: Tink then stores in clear, exactly what a broken Keystore causes. */
    fun build(context: Context, keysetName: String, prefsName: String, template: KeyTemplate, masterKeyUri: String?): AndroidKeysetManager {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val isNew = !prefs.contains(keysetName)
        val manager = try {
            AndroidKeysetManager.Builder()
                .withSharedPref(context, keysetName, prefsName)
                .withKeyTemplate(template)
                .apply { masterKeyUri?.let(::withMasterKeyUri) }
                .build()
        } catch (e: Exception) {
            // Existing keyset that can't be read: unchanged behavior (the error goes up).
            if (!isNew) throw e
            prefs.edit(commit = true) { remove(keysetName) }
            throw KeystoreUnavailableException(e)
        }
        if (isNew && !manager.isUsingKeystore) {
            // Commit, not apply: the cleartext keyset must be gone before anything else runs.
            prefs.edit(commit = true) { remove(keysetName) }
            throw KeystoreUnavailableException()
        }
        return manager
    }
}
