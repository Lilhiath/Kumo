package app.kumo.desktop.lock

import app.kumo.desktop.SecretVault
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
 * Kumo's PIN on this computer and the anti-coercion PIN, as on the phone (KumoPin there).
 *
 * - Only a slow salted hash (PBKDF2-HMAC-SHA256) of each PIN is kept, in ONE file sealed in the
 *   [SecretVault]. The file always has the same size and always holds an anti-coercion slot
 *   (random bytes when there is none), so the disk never shows whether one exists.
 * - Wrong attempts are counted in the same file: after [FREE_ATTEMPTS] there is a growing wait,
 *   which survives closing Kumo.
 * - [check] always computes both hashes: the time taken doesn't tell which PIN was typed.
 *
 * What it protects against: whoever sits at this computer (or is made to open Kumo). It is not a
 * second encryption of the data: malware running as this Windows user could read the vault (see
 * the guide; the portable version's passphrase is the stronger option there).
 */
class KumoPin(private val vault: SecretVault, private val clock: () -> Long = System::currentTimeMillis) {

    enum class Result { MAIN, DURESS, WRONG, WAIT }

    /** What the anti-coercion PIN does: open an empty Kumo, or erase everything. */
    enum class DuressAction { EMPTY, WIPE }

    private class State(
        val main: ByteArray?,
        val duress: ByteArray?,
        val action: DuressAction,
        val fails: Int,
        val lastFail: Long,
        /** Minutes without using Kumo before it locks by itself (0 = never). */
        val autoLockMin: Int,
    )

    @Volatile private var state: State = load()

    private val _isSet = MutableStateFlow(state.main != null)
    val isSet: StateFlow<Boolean> = _isSet.asStateFlow()

    private val _duressSet = MutableStateFlow(state.duress != null)
    val duressSet: StateFlow<Boolean> = _duressSet.asStateFlow()

    private val _autoLock = MutableStateFlow(state.autoLockMin)
    val autoLockMinutes: StateFlow<Int> = _autoLock.asStateFlow()

    val duressAction: DuressAction get() = state.action

    /** Seconds to wait before the next attempt (0 = can try now). */
    fun waitSeconds(now: Long = clock()): Int {
        val s = state
        if (s.fails < FREE_ATTEMPTS) return 0
        val wait = (BASE_WAIT_MS shl (s.fails - FREE_ATTEMPTS).coerceAtMost(5)).coerceAtMost(MAX_WAIT_MS)
        return ((s.lastFail + wait - now).coerceAtLeast(0) / 1000).toInt()
    }

    suspend fun check(pin: String): Result = withContext(Dispatchers.Default) {
        if (waitSeconds() > 0) return@withContext Result.WAIT
        val s = state
        // Both computed every time (even if one is missing): same duration whatever was typed.
        val main = matches(s.main, pin)
        val duress = matches(s.duress, pin)
        when {
            main -> { save(s.copy(fails = 0, lastFail = 0)); Result.MAIN }
            duress -> { save(s.copy(fails = 0, lastFail = 0)); Result.DURESS }
            else -> { save(s.copy(fails = s.fails + 1, lastFail = clock())); Result.WRONG }
        }
    }

    /** Is [pin] the main PIN? (to confirm changes, without counting as a login). */
    suspend fun isMain(pin: String): Boolean = withContext(Dispatchers.Default) { matches(state.main, pin) }

    /** Sets (or changes) the main PIN: it must differ from the anti-coercion one. */
    suspend fun setMain(pin: String): Boolean = withContext(Dispatchers.Default) {
        require(isValid(pin))
        val s = state
        if (matches(s.duress, pin)) return@withContext false
        save(s.copy(main = hash(pin, newSalt()), fails = 0, lastFail = 0))
        true
    }

    /** Sets the anti-coercion PIN (needs the main one): it must differ from the main PIN. */
    suspend fun setDuress(pin: String, action: DuressAction): Boolean = withContext(Dispatchers.Default) {
        require(isValid(pin))
        val s = state
        check(s.main != null) { "no Kumo PIN" }
        if (matches(s.main, pin)) return@withContext false
        save(s.copy(duress = hash(pin, newSalt()), action = action))
        true
    }

    fun clearDuress() = save(state.copy(duress = null, action = DuressAction.EMPTY))

    /** Removes the Kumo PIN (and with it the anti-coercion one, which needs it). */
    fun clearAll() {
        vault.delete(FILE)
        state = State(null, null, DuressAction.EMPTY, 0, 0, DEFAULT_AUTO_LOCK)
        publish()
    }

    fun setAutoLock(minutes: Int) {
        require(minutes in AUTO_LOCK_CHOICES)
        save(state.copy(autoLockMin = minutes))
    }

    private fun State.copy(
        main: ByteArray? = this.main, duress: ByteArray? = this.duress, action: DuressAction = this.action,
        fails: Int = this.fails, lastFail: Long = this.lastFail, autoLockMin: Int = this.autoLockMin,
    ) = State(main, duress, action, fails, lastFail, autoLockMin)

    @Synchronized private fun save(s: State) {
        if (s.main == null) { clearAll(); return }
        val b = ByteBuffer.allocate(SIZE)
        b.put(VERSION)
        b.put(((if (s.main != null) 1 else 0) or (if (s.duress != null) 2 else 0)).toByte())
        b.put(s.action.ordinal.toByte())
        b.put(s.main)
        // No anti-coercion PIN: random bytes in its place (sealed anyway: the size never changes).
        b.put(s.duress ?: ByteArray(SLOT).also { SecureRandom().nextBytes(it) })
        b.putInt(s.fails).putLong(s.lastFail).putInt(s.autoLockMin)
        vault.write(FILE, b.array())
        state = s
        publish()
    }

    private fun publish() {
        _isSet.value = state.main != null
        _duressSet.value = state.duress != null
        _autoLock.value = state.autoLockMin
    }

    private fun load(): State {
        val raw = runCatching { vault.read(FILE) }.getOrNull()
        if (raw == null || raw.size != SIZE || raw[0] != VERSION) return State(null, null, DuressAction.EMPTY, 0, 0, DEFAULT_AUTO_LOCK)
        val b = ByteBuffer.wrap(raw, 1, SIZE - 1)
        val flags = b.get().toInt()
        val action = DuressAction.entries.getOrElse(b.get().toInt()) { DuressAction.EMPTY }
        val main = ByteArray(SLOT).also(b::get)
        val duress = ByteArray(SLOT).also(b::get)
        val fails = b.int
        val last = b.long
        val auto = b.int.takeIf { it in AUTO_LOCK_CHOICES } ?: DEFAULT_AUTO_LOCK
        return State(
            main.takeIf { flags and 1 != 0 }, duress.takeIf { flags and 2 != 0 },
            action, fails.coerceAtLeast(0), last, auto,
        )
    }

    private fun matches(stored: ByteArray?, pin: String): Boolean {
        // Missing: a dummy hash anyway, so the duration is the same.
        val salt = stored?.copyOfRange(0, SALT_BYTES) ?: ByteArray(SALT_BYTES)
        val computed = hash(pin, salt)
        return stored != null && MessageDigest.isEqual(stored, computed)
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, HASH_BYTES * 8)
        try {
            return salt + SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun newSalt() = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 12
        /** Choices for the automatic lock, in minutes (0 = only when I lock it or hide the window). */
        val AUTO_LOCK_CHOICES = listOf(1, 5, 15, 60, 0)
        /** Never: the automatic lock is the user's choice (first start, Settings). */
        const val DEFAULT_AUTO_LOCK = 0

        fun isValid(pin: String) = pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }

        private const val FILE = "lock.pin"
        private const val VERSION: Byte = 1
        private const val SALT_BYTES = 16
        private const val HASH_BYTES = 32
        private const val SLOT = SALT_BYTES + HASH_BYTES
        private const val SIZE = 3 + SLOT * 2 + 4 + 8 + 4
        // Higher than the phone's: a computer computes it faster.
        private const val ITERATIONS = 310_000
        private const val FREE_ATTEMPTS = 5
        private const val BASE_WAIT_MS = 30_000L
        private const val MAX_WAIT_MS = 15 * 60_000L
    }
}
