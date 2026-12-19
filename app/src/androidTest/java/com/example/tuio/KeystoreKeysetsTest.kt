package com.example.tuio

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.tuio.crypto.KeystoreKeysets
import com.example.tuio.crypto.KeystoreUnavailableException
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A new keyset that Tink could not protect with the Android Keystore is never kept (it would sit
 * in clear in the app's preferences); an old one is still read, so nobody is locked out.
 * Own preference file and test master key: the app's real keys are never touched.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreKeysetsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // After AeadConfig.register() (the template name is unknown before).
    private val template by lazy { KeyTemplates.get("AES256_GCM") }

    @Before fun setUp() { AeadConfig.register(); prefs.edit().clear().commit() }
    @After fun tearDown() { prefs.edit().clear().commit() }

    @Test
    fun newKeysetIsProtectedByTheKeystore() {
        val m = KeystoreKeysets.build(context, NAME, PREFS, template, MASTER)
        assertTrue(m.isUsingKeystore)
        val aead = m.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val ct = aead.encrypt("ciao".toByteArray(), byteArrayOf())
        // Read again from the preferences: same key.
        val again = KeystoreKeysets.build(context, NAME, PREFS, template, MASTER)
            .keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        assertArrayEquals("ciao".toByteArray(), again.decrypt(ct, byteArrayOf()))
    }

    @Test
    fun newKeysetWithoutKeystoreIsRefusedAndNotStored() {
        // No master key = what Tink does when the Keystore fails: the keyset would be in clear.
        try {
            KeystoreKeysets.build(context, NAME, PREFS, template, masterKeyUri = null)
            fail("a keyset without Keystore protection was accepted")
        } catch (_: KeystoreUnavailableException) {
        }
        assertFalse("the cleartext keyset was left in the preferences", prefs.contains(NAME))
    }

    @Test
    fun existingCleartextKeysetIsStillReadable() {
        // Written in clear by an older version (Tink's fallback): the user keeps their data.
        AndroidKeysetManager.Builder().withSharedPref(context, NAME, PREFS).withKeyTemplate(template).build()
        assertTrue(prefs.contains(NAME))
        val m = KeystoreKeysets.build(context, NAME, PREFS, template, masterKeyUri = null)
        assertFalse(m.isUsingKeystore)
        assertTrue(prefs.contains(NAME))
    }

    private companion object {
        const val PREFS = "kumo_test_keysets"
        const val NAME = "kumo_test_keyset"
        const val MASTER = "android-keystore://kumo_test_master_key"
    }
}
