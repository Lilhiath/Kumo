package app.kumo.desktop.lock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Kumo's lock on this computer, as on the phone (AppLock there), with the Kumo PIN only.
 *
 * Locks at start, when I press "Blocca", when the window goes to the notification area and after
 * [KumoPin.autoLockMinutes] without touching Kumo. While locked, messages keep arriving (and the
 * notifications say only "new message"); nothing is shown.
 *
 * Anti-coercion: the anti-coercion PIN opens an EMPTY Kumo ([decoy], in memory only, never
 * written) or erases everything ([onWipe]). The empty Kumo locks again as soon as the window is
 * hidden or minimized; the real PIN then opens the normal one.
 */
class AppLock(val pin: KumoPin, private val clock: () -> Long = System::currentTimeMillis) {

    private val _locked = MutableStateFlow(pin.isSet.value)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private val _decoy = MutableStateFlow(false)
    val decoy: StateFlow<Boolean> = _decoy.asStateFlow()

    private val _hiddenShown = MutableStateFlow(false)
    /** Hidden chats revealed with the Kumo PIN in the search: until Kumo locks. */
    val hiddenShown: StateFlow<Boolean> = _hiddenShown.asStateFlow()

    /** Set by the app: erases all of Kumo's data on this computer, then quits. */
    var onWipe: () -> Unit = {}

    @Volatile private var lastActivity = clock()

    /** Mouse or keyboard in Kumo's window. */
    fun touched() { lastActivity = clock() }

    /** Locks now (if a PIN is set). */
    fun lockNow() {
        _hiddenShown.value = false
        if (pin.isSet.value) _locked.value = true
    }

    /** The window was hidden or minimized: the empty Kumo never stays open behind the user's back. */
    fun onWindowAway(hidden: Boolean) {
        _hiddenShown.value = false
        if (hidden || _decoy.value) lockNow()
    }

    /** Called every few seconds: locks after the chosen minutes without activity. */
    fun tick() {
        val min = pin.autoLockMinutes.value
        if (min > 0 && !_locked.value && clock() - lastActivity > min * 60_000L) lockNow()
    }

    /** PIN typed on the lock screen. */
    suspend fun unlockWithPin(typed: String): KumoPin.Result {
        val r = pin.check(typed)
        when (r) {
            KumoPin.Result.MAIN -> { _decoy.value = false; open() }
            KumoPin.Result.DURESS -> when (pin.duressAction) {
                KumoPin.DuressAction.EMPTY -> { _decoy.value = true; open() }
                KumoPin.DuressAction.WIPE -> onWipe()
            }
            else -> Unit
        }
        return r
    }

    private fun open() {
        lastActivity = clock()
        _locked.value = false
    }

    /** The PIN was removed in Settings: nothing to lock any more. */
    fun onPinRemoved() {
        _hiddenShown.value = false
        _locked.value = false
    }

    /** Kumo PIN typed in the chat search: shows the hidden chats (never in the empty Kumo). */
    suspend fun revealHidden(typed: String): Boolean {
        if (_decoy.value || !pin.isSet.value || !KumoPin.isValid(typed)) return false
        // Not counted as a failed login (any number typed in the search would trigger the waits);
        // the slow hash and typing by hand already make guessing impractical.
        if (!pin.isMain(typed)) return false
        _hiddenShown.value = true
        return true
    }

    fun hideHidden() { _hiddenShown.value = false }
}
