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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * App lock: the phone's fingerprint / face / PIN ([enabled]) and/or Kumo's own PIN ([pin]).
 * Triggers on launch, when Kumo is closed or the screen turns off, and after [RELOCK_AFTER_MS] in
 * the background (switching to another app for a moment, e.g. to pick a photo).
 *
 * Anti-coercion: typing the anti-coercion PIN opens an EMPTY Kumo ([decoy], in memory only: it is
 * never written anywhere) or erases everything ([onWipe]). The empty Kumo locks again as soon as it
 * goes to the background; the next unlock with the real PIN or fingerprint opens the normal one.
 */
class AppLock(settings: SettingsStore, val pin: KumoPin, scope: CoroutineScope) {

    /**
     * Lock with the phone's methods (fingerprint, face, phone PIN) actually in use. Suspended while
     * an anti-coercion PIN exists: whoever forces the user to unlock would simply demand the
     * finger or the face, and Android never tells an app WHICH finger was used, so there is no
     * "duress finger". Only the PIN keypad is left, where the anti-coercion PIN works. The saved
     * setting is kept: removing the anti-coercion PIN brings the fingerprint back.
     */
    val enabled: StateFlow<Boolean?> = combine(settings.appLockEnabled, pin.duressSet) { system, duress -> system && !duress }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Some lock is active: the phone's, Kumo's PIN or both. null = still loading. */
    val active: StateFlow<Boolean?> = combine(enabled, pin.isSet) { system, kumo -> system?.let { it || kumo } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val _locked = MutableStateFlow(true)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private val _decoy = MutableStateFlow(false)
    /** Opened with the anti-coercion PIN: an empty Kumo is shown, nothing real is reachable. */
    val decoy: StateFlow<Boolean> = _decoy.asStateFlow()

    private val _hiddenShown = MutableStateFlow(false)
    /** Hidden chats revealed with the Kumo PIN: until the app locks or goes to the background. */
    val hiddenShown: StateFlow<Boolean> = _hiddenShown.asStateFlow()

    /** Set by the container: erases all of Kumo's data (anti-coercion PIN set to "erase everything"). */
    var onWipe: () -> Unit = {}

    private var backgroundSince: Long? = null

    init {
        // No lock at all = unlocked: turning one on while using Kumo must not lock it right away
        // (it locks at the next launch or after the time in the background).
        scope.launch { active.collect { if (it == false) _locked.value = false } }
    }

    fun onAppBackground() {
        backgroundSince = System.currentTimeMillis()
        _hiddenShown.value = false
        // The empty Kumo never stays open behind the user's back.
        if (_decoy.value) _locked.value = true
    }

    /**
     * Locks right away (if a lock is on), without the grace time: Kumo closed (swiped away from
     * recents, back out of it) or the screen turned off. The process can stay alive for the
     * foreground service, so "closed" must not mean "still unlocked for 30 seconds".
     */
    fun lockNow() {
        _hiddenShown.value = false
        if (active.value == true) _locked.value = true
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
                    // Only an unlock of the lock screen changes the session (not a confirmation in Settings).
                    if (_locked.value) _decoy.value = false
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

    /** PIN typed on the lock screen. */
    suspend fun unlockWithPin(typed: String): KumoPin.Result {
        val r = pin.check(typed)
        when (r) {
            KumoPin.Result.MAIN -> { _decoy.value = false; _locked.value = false }
            KumoPin.Result.DURESS -> when (pin.duressAction) {
                KumoPin.DuressAction.EMPTY -> { _decoy.value = true; _locked.value = false }
                KumoPin.DuressAction.WIPE -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { onWipe() }
            }
            else -> Unit
        }
        return r
    }

    /** Kumo PIN typed in the chat search: shows the hidden chats (never in the empty Kumo). */
    suspend fun revealHidden(typed: String): Boolean {
        if (_decoy.value || !pin.isSet.value || !KumoPin.isValid(typed)) return false
        // Not counted as a failed login: any number typed in the search would trigger the waits.
        // The slow hash and typing by hand already make guessing impractical.
        if (!pin.isMain(typed)) return false
        _hiddenShown.value = true
        return true
    }

    fun hideHidden() {
        _hiddenShown.value = false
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
