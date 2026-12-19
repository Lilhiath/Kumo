package app.kumo.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Kumo's files on this computer, encrypted at rest (AES-256-GCM, file name as associated data so
 * files can't be swapped). The master key never sits on disk in clear: it is protected by the
 * operating system for the current user account ([KeyGuard]): DPAPI on Windows, the login Keychain
 * on macOS, the Secret Service (libsecret) on Linux. Copying the Kumo folder to another computer
 * or another user account gives files that can't be read.
 */
class SecretVault private constructor(
    private val dir: File,
    private val guard: KeyGuard,
    /** Set for a [scoped] vault: the master key is always the root vault's. */
    private val root: SecretVault?,
    /** Part of the associated data: a file sealed for one account can't be passed off as another's. */
    private val scope: String,
) {
    constructor(dir: File, guard: KeyGuard = KeyGuard.forThisOs(dir)) : this(dir, guard, null, "")

    @Volatile private var cached: ByteArray? = null

    /**
     * The same master key for the files in [relativeDir] (one more desktop account). Only the root
     * vault ever creates or replaces the key, after looking at every account's files.
     */
    fun scoped(relativeDir: String): SecretVault {
        require(root == null && SCOPE.matches(relativeDir)) { "bad scope" }
        return SecretVault(File(dir, relativeDir), guard, this, "$relativeDir/")
    }

    private val key: ByteArray
        get() = root?.key ?: rootKey

    private val rootKey: ByteArray
        // No key in the key store (first start, or a folder copied from another user/machine,
        // whose files are lost anyway): a new key takes its place. A key store that can't answer
        // NOW (keyring still locked at login, D-Bus not up, a DPAPI error) is different: the key
        // may well be there, and replacing it would make every sealed file unreadable for good.
        // Then nothing is created and the error goes up (the app shows it and offers to retry).
        @Synchronized get() = cached ?: run {
            val loaded = try {
                guard.load()
            } catch (e: Exception) {
                if (hasSealedFiles()) throw KeyStoreUnavailable(guard.label, e)
                null
            }
            (loaded ?: ByteArray(KEY_LEN).also {
                SecureRandom().nextBytes(it)
                guard.store(it)
            }).also { cached = it }
        }

    /** Opens the master key now (creating it on a first start); throws [KeyStoreUnavailable] if it can't. */
    fun ensureKey() { key }

    /** Files sealed with a master key are already here, or in another account's folder (so it must not be replaced). */
    private fun hasSealedFiles(): Boolean {
        val dirs = listOf(dir) + (File(dir, ACCOUNTS_DIR).listFiles { f -> f.isDirectory }?.toList() ?: emptyList())
        return dirs.any { d -> d.listFiles()?.any(::isSealedFile) ?: false }
    }

    private fun isSealedFile(f: File) =
        f.isFile && f.length() >= MAGIC.size && runCatching { f.inputStream().use { it.readNBytes(MAGIC.size) } }.getOrNull()?.contentEquals(MAGIC) == true

    /** Plaintext of [name], or null if missing or unreadable (other machine/user, damaged). */
    fun read(name: String): ByteArray? {
        val f = File(dir, name)
        if (!f.exists()) return null
        val b = f.readBytes()
        if (!isSealed(b)) return null
        return runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, b, MAGIC.size, NONCE_LEN))
            c.updateAAD(aad(name))
            c.doFinal(b, MAGIC.size + NONCE_LEN, b.size - MAGIC.size - NONCE_LEN)
        }.getOrNull()
    }

    fun write(name: String, plain: ByteArray) {
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad(name))
        atomicWrite(File(dir, name), MAGIC + nonce + c.doFinal(plain))
    }

    fun delete(name: String) { File(dir, name).delete() }

    /** A file written before encryption existed (to be migrated by the caller). */
    fun readLegacyPlain(name: String): ByteArray? =
        File(dir, name).takeIf { it.exists() }?.readBytes()?.takeUnless(::isSealed)

    /** Forgets the master key too (nothing written with it can be read again). */
    fun destroy() {
        check(root == null) { "only the root vault holds the key" }
        cached?.fill(0); cached = null
        guard.delete()
    }

    private fun isSealed(b: ByteArray) = b.size >= MAGIC.size + NONCE_LEN + 16 && b.copyOf(MAGIC.size).contentEquals(MAGIC)
    private fun aad(name: String) = "kumo-desktop:$scope$name".toByteArray()

    private fun atomicWrite(file: File, bytes: ByteArray) {
        if (!dir.isDirectory) { dir.mkdirs(); ownerOnlyDir(dir) }
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(bytes)
        ownerOnly(tmp)
        replace(tmp, file)
    }

    companion object {
        private val MAGIC = "KV1".toByteArray()
        private const val NONCE_LEN = 12
        const val KEY_LEN = 32
        /** Folder of the desktop accounts after the first one (accounts/2, accounts/3, ...). */
        const val ACCOUNTS_DIR = "accounts"
        private val SCOPE = Regex("^$ACCOUNTS_DIR/[0-9]{1,4}$")

        fun ownerOnly(f: File) {
            runCatching { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }

        fun ownerOnlyDir(d: File) {
            runCatching { Files.setPosixFilePermissions(d.toPath(), PosixFilePermissions.fromString("rwx------")) }
        }

        /**
         * Puts [tmp] in place of [target] in one step: at any moment the old or the new file is
         * there, never neither (a crash between "delete" and "rename" used to lose the file, and
         * for the key files that meant losing everything).
         */
        fun replace(tmp: File, target: File) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/** The key store holds a key but can't give it now: nothing was created or replaced. */
class KeyStoreUnavailable(val store: String, cause: Throwable) : IOException("$store: ${cause.message}", cause)

/** Keeps the master key protected by the operating system, for the current user only. */
interface KeyGuard {
    /** The key; null only if there is certainly none. Throws if the store can't be read now. */
    fun load(): ByteArray?
    fun store(key: ByteArray)
    fun delete()
    /** Shown in the app: where the key is kept. */
    val label: String

    companion object {
        fun forThisOs(dir: File): KeyGuard {
            val os = System.getProperty("os.name").lowercase()
            return when {
                os.startsWith("windows") -> DpapiGuard(File(dir, "master.dpapi"))
                os.contains("mac") -> MacKeychainGuard()
                else -> SecretToolGuard()
            }
        }
    }
}

/**
 * Portable version: the master key is encrypted with a key derived from the user's passphrase
 * (Argon2id, 64 MiB, 3 passes), so the data folder opens on any computer and only with the
 * passphrase. Until [unlock] or [create] the key is unavailable: [load] throws, and nothing can
 * overwrite the existing key file.
 */
class PassphraseGuard(private val file: File) : KeyGuard {
    override val label = "Passphrase"
    @Volatile private var key: ByteArray? = null
    @Volatile private var pass: CharArray? = null

    /** A passphrase was already chosen in this data folder. */
    val exists: Boolean get() = file.isFile
    val unlocked: Boolean get() = key != null

    /** First start: the passphrase that will protect the new key. */
    fun create(passphrase: CharArray) {
        check(!exists) { "passphrase already set" }
        require(passphrase.size >= MIN_LEN)
        pass = passphrase.copyOf()
    }

    /** false = wrong passphrase (or damaged file). */
    fun unlock(passphrase: CharArray): Boolean {
        val b = file.readBytes()
        if (b.size != HEADER + SecretVault.KEY_LEN + 16 || !b.copyOf(MAGIC.size).contentEquals(MAGIC)) return false
        val buf = java.nio.ByteBuffer.wrap(b, MAGIC.size, b.size - MAGIC.size)
        val salt = ByteArray(SALT_LEN).also(buf::get)
        val memKb = buf.int
        val iterations = buf.int
        val nonce = ByteArray(NONCE_LEN).also(buf::get)
        // Parameters from the file, within sane bounds (a tampered file can't make us allocate 100 GB).
        if (memKb !in 8_192..1_048_576 || iterations !in 1..20) return false
        val kek = derive(passphrase, salt, memKb, iterations)
        val k = runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(MAGIC)
            c.doFinal(b, HEADER, b.size - HEADER)
        }.getOrNull()
        kek.fill(0)
        if (k == null) return false
        key = k
        pass = passphrase.copyOf()
        return true
    }

    override fun load(): ByteArray? = key ?: if (exists) throw IllegalStateException("locked") else null

    override fun store(key: ByteArray) {
        val p = pass ?: throw IllegalStateException("no passphrase")
        if (exists && this.key == null) throw IllegalStateException("locked")
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val kek = derive(p, salt, MEM_KB, ITERATIONS)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(MAGIC)
        val ct = c.doFinal(key)
        kek.fill(0)
        val out = java.nio.ByteBuffer.allocate(HEADER + ct.size)
            .put(MAGIC).put(salt).putInt(MEM_KB).putInt(ITERATIONS).put(nonce).put(ct).array()
        file.parentFile.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(out)
        SecretVault.ownerOnly(tmp)
        SecretVault.replace(tmp, file)
        this.key = key.copyOf()
    }

    override fun delete() { file.delete(); key = null }

    companion object {
        const val MIN_LEN = 8
        private val MAGIC = "KP1".toByteArray()
        private const val SALT_LEN = 16
        private const val NONCE_LEN = 12
        private const val HEADER = 3 + SALT_LEN + 4 + 4 + NONCE_LEN
        private const val MEM_KB = 65_536
        private const val ITERATIONS = 3

        private fun derive(pass: CharArray, salt: ByteArray, memKb: Int, iterations: Int): ByteArray {
            val params = org.bouncycastle.crypto.params.Argon2Parameters.Builder(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_id)
                .withSalt(salt).withMemoryAsKB(memKb).withIterations(iterations).withParallelism(1).build()
            val gen = org.bouncycastle.crypto.generators.Argon2BytesGenerator().apply { init(params) }
            return ByteArray(32).also { gen.generateBytes(pass, it) }
        }
    }
}

/**
 * Windows: the key is encrypted with DPAPI (CryptProtectData), bound to this Windows user account;
 * only the protected blob is on disk.
 */
class DpapiGuard(private val file: File) : KeyGuard {
    override val label = "Windows (DPAPI)"
    override fun load(): ByteArray? = file.takeIf { it.exists() }?.readBytes()?.let {
        com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(it, ENTROPY, 0, null)
    }
    override fun store(key: ByteArray) {
        file.parentFile.mkdirs()
        val blob = com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(key, ENTROPY, UI_FORBIDDEN, "Kumo", null)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(blob)
        SecretVault.replace(tmp, file)
    }
    override fun delete() { file.delete() }

    private companion object {
        val ENTROPY = "kumo-desktop-master-v1".toByteArray()
        const val UI_FORBIDDEN = 0x1 // CRYPTPROTECT_UI_FORBIDDEN
    }
}

/**
 * macOS: generic password in the login Keychain (unlocked with the user's session).
 * Not yet tried on a Mac.
 */
class MacKeychainGuard : KeyGuard {
    override val label = "Portachiavi di macOS"
    override fun load(): ByteArray? = run("security", "find-generic-password", "-s", SERVICE, "-a", ACCOUNT, "-w")
        ?.trim()?.takeIf { it.length == SecretVault.KEY_LEN * 2 }?.let { HexFormat.of().parseHex(it) }
    override fun store(key: ByteArray) {
        // `security` only takes the password as an argument; it is visible for an instant to the
        // same user's processes, never written to disk.
        run("security", "add-generic-password", "-U", "-s", SERVICE, "-a", ACCOUNT, "-w", HexFormat.of().formatHex(key))
            ?: throw IOException("Keychain non disponibile")
    }
    override fun delete() { run("security", "delete-generic-password", "-s", SERVICE, "-a", ACCOUNT) }
}

/**
 * Linux: Secret Service (GNOME Keyring, KWallet) through `secret-tool`; the key goes through
 * stdin, never on the command line. [account] is fixed in the app; tests pass their own so they
 * never touch a real key.
 */
class SecretToolGuard(private val account: String = ACCOUNT) : KeyGuard {
    override val label = "Secret Service (libsecret)"
    override fun load(): ByteArray? {
        // secret-tool exits 1 in silence when there is no such secret; with a message when the
        // keyring is locked, D-Bus or the service is missing: then the key may exist, so throw.
        val r = exec("secret-tool", "lookup", "service", SERVICE, "account", account)
        if (r.code != 0) {
            if (r.code == 1 && r.err.isBlank() && r.out.isBlank()) return null
            throw IOException(r.err.trim().take(200).ifBlank { "secret-tool exit ${r.code}" })
        }
        val hex = r.out.trim()
        if (hex.length != SecretVault.KEY_LEN * 2) throw IOException("unexpected key format")
        return HexFormat.of().parseHex(hex)
    }
    override fun store(key: ByteArray) {
        run("secret-tool", "store", "--label=Kumo", "service", SERVICE, "account", account, stdin = HexFormat.of().formatHex(key))
            ?: throw IOException("Secret Service non disponibile: installa gnome-keyring o libsecret-tools")
    }
    override fun delete() { run("secret-tool", "clear", "service", SERVICE, "account", account) }
}

private const val SERVICE = "app.kumo.desktop"
private const val ACCOUNT = "master-key"

/** Runs a system tool; its output, or null if it failed or is missing. */
private fun run(vararg cmd: String, stdin: String? = null): String? =
    runCatching { exec(*cmd, stdin = stdin) }.getOrNull()?.takeIf { it.code == 0 }?.out

private class ExecResult(val code: Int, val out: String, val err: String)

/** Runs a system tool (throws if it can't start, e.g. not installed). */
private fun exec(vararg cmd: String, stdin: String? = null): ExecResult {
    val p = ProcessBuilder(*cmd).redirectErrorStream(false).start()
    p.outputStream.use { o -> stdin?.let { o.write(it.toByteArray()) } }
    // stderr is small; read it on its own thread so neither pipe can fill up and block the tool.
    var err = ""
    val errReader = Thread { err = runCatching { p.errorStream.bufferedReader().readText() }.getOrDefault("") }.apply { isDaemon = true; start() }
    val out = p.inputStream.bufferedReader().readText()
    val code = p.waitFor()
    errReader.join(2_000)
    return ExecResult(code, out, err)
}
