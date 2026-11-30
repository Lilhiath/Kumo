package com.example.tuio.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.example.tuio.R
import com.example.tuio.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn

/**
 * App lock with the phone's fingerprint / face / PIN.
 * Triggers on launch and after [RELOCK_AFTER_MS] in the background.
 */
class AppLock(settings: SettingsStore, scope: CoroutineScope) {

    val enabled: StateFlow<Boolean?> = settings.appLockEnabled.stateIn(scope, SharingStarted.Eagerly, null)

    private val _locked = MutableStateFlow(true)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private var backgroundSince: Long? = null

    fun onAppBackground() {
        backgroundSince = System.currentTimeMillis()
    }

    fun onAppForeground() {
        val since = backgroundSince ?: return
        if (System.currentTimeMillis() - since > RELOCK_AFTER_MS) _locked.value = true
        backgroundSince = null
    }

    fun authenticate(activity: FragmentActivity, title: String? = null, onSuccess: () -> Unit = {}) {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    _locked.value = false
                    onSuccess()
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title ?: activity.getString(R.string.lock_prompt_title))
                .setSubtitle(activity.getString(R.string.lock_prompt_subtitle))
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build()
        )
    }

    companion object {
        private const val RELOCK_AFTER_MS = 30_000L

        /**
         * WEAK also includes STRONG: this way any unlock method set on the phone works, including
         * face recognition, which on most phones (Samsung, Xiaomi, etc.) is class 2 "weak" and
         * would be excluded with STRONG only. The lock protects the screen, not the keys (no
         * CryptoObject), so WEAK is adequate. PIN/pattern as a fallback.
         */
        const val AUTHENTICATORS = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

        fun isAvailable(activity: FragmentActivity) =
            BiometricManager.from(activity).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS
    }
}
