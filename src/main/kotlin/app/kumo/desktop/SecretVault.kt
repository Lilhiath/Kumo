package app.kumo.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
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
class SecretVault(private val dir: File, private val guard: KeyGuard = KeyGuard.forThisOs(dir)) {

    @Volatile private var cached: ByteArray? = null

    private val key: ByteArray
        // A key protected for another user/machine can't be opened: the files it sealed are lost
        // anyway, so a new key takes its place (store failures still throw: nothing is written).
        @Synchronized get() = cached ?: (runCatching { guard.load() }.getOrNull() ?: ByteArray(KEY_LEN).also {
            SecureRandom().nextBytes(it)
            guard.store(it)
        }).also { cached = it }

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
        cached?.fill(0); cached = null
        guard.delete()
    }

    private fun isSealed(b: ByteArray) = b.size >= MAGIC.size + NONCE_LEN + 16 && b.copyOf(MAGIC.size).contentEquals(MAGIC)
    private fun aad(name: String) = "kumo-desktop:$name".toByteArray()

    private fun atomicWrite(file: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(bytes)
        ownerOnly(tmp)
        if (!tmp.renameTo(file)) { file.delete(); if (!tmp.renameTo(file)) throw IOException("cannot write ${file.name}") }
    }

    companion object {
        private val MAGIC = "KV1".toByteArray()
        private const val NONCE_LEN = 12
        const val KEY_LEN = 32

        fun ownerOnly(f: File) {
            runCatching { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }
    }
}

/** Keeps the master key protected by the operating system, for the current user only. */
interface KeyGuard {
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
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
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
 * stdin, never on the command line. Not yet tried on Linux.
 */
class SecretToolGuard : KeyGuard {
    override val label = "Secret Service (libsecret)"
    override fun load(): ByteArray? = run("secret-tool", "lookup", "service", SERVICE, "account", ACCOUNT)
        ?.trim()?.takeIf { it.length == SecretVault.KEY_LEN * 2 }?.let { HexFormat.of().parseHex(it) }
    override fun store(key: ByteArray) {
        run("secret-tool", "store", "--label=Kumo", "service", SERVICE, "account", ACCOUNT, stdin = HexFormat.of().formatHex(key))
            ?: throw IOException("Secret Service non disponibile: installa gnome-keyring o libsecret-tools")
    }
    override fun delete() { run("secret-tool", "clear", "service", SERVICE, "account", ACCOUNT) }
}

private const val SERVICE = "app.kumo.desktop"
private const val ACCOUNT = "master-key"

/** Runs a system tool; its output, or null if it failed or is missing. */
private fun run(vararg cmd: String, stdin: String? = null): String? = runCatching {
    val p = ProcessBuilder(*cmd).redirectErrorStream(false).start()
    p.outputStream.use { o -> stdin?.let { o.write(it.toByteArray()) } }
    val out = p.inputStream.bufferedReader().readText()
    if (p.waitFor() == 0) out else null
}.getOrNull()
