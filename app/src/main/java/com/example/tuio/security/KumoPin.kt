package com.example.tuio.security

import com.example.tuio.crypto.KeyVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Kumo's own PIN (optional, independent from the phone's lock) and the anti-coercion PIN.
 *
 * - Only a slow salted hash (PBKDF2-HMAC-SHA256) is kept, inside the [KeyVault] (encrypted with the
 *   Keystore key): neither PIN can be read back, and whether an anti-coercion PIN exists is not
 *   visible in the plain settings.
 * - Wrong attempts are counted on disk: after [FREE_ATTEMPTS] there is a growing wait, which survives
 *   closing the app.
 * - [check] always computes both hashes, so the time taken does not reveal which PIN was typed.
 */
class KumoPin(private val vault: KeyVault) {

    enum class Result { MAIN, DURESS, WRONG, WAIT }

    /** What the anti-coercion PIN does: open an empty Kumo, or erase everything. */
    enum class DuressAction { EMPTY, WIPE }

    private val _isSet = MutableStateFlow(vault.contains(MAIN))
    val isSet: StateFlow<Boolean> = _isSet.asStateFlow()

    private val _duressSet = MutableStateFlow(vault.contains(DURESS))
    val duressSet: StateFlow<Boolean> = _duressSet.asStateFlow()

    val duressAction: DuressAction
        get() = runCatching { vault.get(ACTION)?.let { DuressAction.valueOf(String(it)) } }.getOrNull() ?: DuressAction.EMPTY

    /** Seconds to wait before the next attempt (0 = can try now). */
    fun waitSeconds(now: Long = System.currentTimeMillis()): Int {
        val (fails, last) = failures()
        if (fails < FREE_ATTEMPTS) return 0
        val wait = (BASE_WAIT_MS shl (fails - FREE_ATTEMPTS).coerceAtMost(5)).coerceAtMost(MAX_WAIT_MS)
        return ((last + wait - now).coerceAtLeast(0) / 1000).toInt()
    }

    suspend fun check(pin: String): Result = withContext(Dispatchers.Default) {
        if (waitSeconds() > 0) return@withContext Result.WAIT
        // Both computed every time (even if one is missing): same duration whatever was typed.
        val main = matches(MAIN, pin)
        val duress = matches(DURESS, pin)
        when {
            main -> { resetFailures(); Result.MAIN }
            duress -> { resetFailures(); Result.DURESS }
            else -> { addFailure(); Result.WRONG }
        }
    }

    /** Is [pin] the main PIN? (to confirm changes, without counting as a login). */
    suspend fun isMain(pin: String): Boolean = withContext(Dispatchers.Default) { matches(MAIN, pin) }

    /** Sets (or changes) the main PIN: it must differ from the anti-coercion one. */
    suspend fun setMain(pin: String): Boolean = withContext(Dispatchers.Default) {
        require(isValid(pin))
        if (matches(DURESS, pin)) return@withContext false
        vault.put(MAIN, hash(pin, newSalt()), now = true)
        resetFailures()
        _isSet.value = true
        true
    }

    /** Sets the anti-coercion PIN: it must differ from the main one. */
    suspend fun setDuress(pin: String, action: DuressAction): Boolean = withContext(Dispatchers.Default) {
        require(isValid(pin))
        if (matches(MAIN, pin)) return@withContext false
        vault.put(DURESS, hash(pin, newSalt()))
        vault.put(ACTION, action.name.toByteArray(), now = true)
        _duressSet.value = true
        true
    }

    fun clearDuress() {
        vault.remove(DURESS)
        vault.remove(ACTION)
        _duressSet.value = false
    }

    /** Removes the Kumo PIN (and with it the anti-coercion one, which needs it). */
    fun clearAll() {
        clearDuress()
        vault.remove(MAIN)
        resetFailures()
        _isSet.value = false
    }

    private fun matches(name: String, pin: String): Boolean {
        val stored = runCatching { vault.get(name) }.getOrNull()
        // Missing: a dummy hash anyway, so the duration is the same.
        val salt = stored?.copyOfRange(0, SALT_BYTES) ?: ByteArray(SALT_BYTES)
        val computed = hash(pin, salt)
        return stored != null && MessageDigest.isEqual(stored, computed)
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, HASH_BYTES * 8)
        try {
            val h = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return salt + h
        } finally {
            spec.clearPassword()
        }
    }

    private fun newSalt() = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    private fun failures(): Pair<Int, Long> = runCatching {
        val b = ByteBuffer.wrap(vault.get(FAILS) ?: return 0 to 0L)
        b.int to b.long
    }.getOrDefault(0 to 0L)

    private fun addFailure() {
        val (n, _) = failures()
        vault.put(FAILS, ByteBuffer.allocate(12).putInt(n + 1).putLong(System.currentTimeMillis()).array(), now = true)
    }

    private fun resetFailures() {
        if (vault.contains(FAILS)) vault.remove(FAILS)
    }

    companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 12

        fun isValid(pin: String) = pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }

        private const val MAIN = "kumo_pin"
        private const val DURESS = "kumo_pin_duress"
        private const val ACTION = "kumo_pin_duress_action"
        private const val FAILS = "kumo_pin_fails"
        private const val SALT_BYTES = 16
        private const val HASH_BYTES = 32
        private const val ITERATIONS = 120_000
        private const val FREE_ATTEMPTS = 5
        private const val BASE_WAIT_MS = 30_000L
        private const val MAX_WAIT_MS = 15 * 60_000L
    }
}
