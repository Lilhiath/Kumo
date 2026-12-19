import app.kumo.desktop.DpapiGuard
import app.kumo.desktop.KeyGuard
import app.kumo.desktop.PassphraseGuard
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import app.kumo.desktop.SecretToolGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.PhoneLink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Local files encrypted at rest with a master key kept by the operating system. */
class SecretVaultTest {
    /** In-memory stand-in for the OS key store. */
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun tempDir(): File = TestDirs.create("kumo-vault")

    @Test
    fun `round trip, nothing readable on disk, files can't be swapped`() {
        val dir = tempDir()
        val vault = SecretVault(dir, MemoryGuard())
        val secret = "chiave segreta del telefono".toByteArray()
        vault.write("a", secret)
        vault.write("b", "altro".toByteArray())
        assertArrayEquals(secret, vault.read("a"))
        val onDisk = File(dir, "a").readBytes()
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains("segreta"))
        // Renaming a sealed file doesn't make it valid under another name.
        File(dir, "a").copyTo(File(dir, "b"), overwrite = true)
        assertNull(vault.read("b"))
    }

    @Test
    fun `another key (other machine or user) can't read`() {
        val dir = tempDir()
        SecretVault(dir, MemoryGuard()).write("a", "x".toByteArray())
        assertNull(SecretVault(dir, MemoryGuard()).read("a"))
    }

    @Test
    fun `a key store that can't answer now never gets its key replaced`() {
        val dir = tempDir()
        val guard = MemoryGuard()
        SecretVault(dir, guard).write("identity", "chiavi".toByteArray())
        val original = guard.key!!.copyOf()
        // Keyring locked at login, D-Bus not up yet, DPAPI error...
        val failing = object : KeyGuard by guard {
            var fail = true
            override fun load(): ByteArray? = if (fail) throw java.io.IOException("locked") else guard.load()
        }
        val vault = SecretVault(dir, failing)
        assertThrows(app.kumo.desktop.KeyStoreUnavailable::class.java) { vault.ensureKey() }
        assertNull(vault.read("identity"))
        assertThrows(app.kumo.desktop.KeyStoreUnavailable::class.java) { vault.write("other", byteArrayOf(1)) }
        assertArrayEquals(original, guard.key)
        // Unlocked: the same vault opens with the same key, data intact.
        failing.fail = false
        assertArrayEquals("chiavi".toByteArray(), vault.read("identity"))
    }

    @Test
    fun `first start with a key store that fails creates the key (nothing to lose)`() {
        val dir = tempDir()
        val guard = MemoryGuard()
        val failing = object : KeyGuard by guard {
            override fun load(): ByteArray? = throw java.io.IOException("no D-Bus")
        }
        SecretVault(dir, failing).write("a", byteArrayOf(1))
        assertEquals(SecretVault.KEY_LEN, guard.key?.size)
    }

    @Test
    fun `plaintext link files from older builds are sealed on first read`() {
        val dir = tempDir()
        val guard = MemoryGuard()
        val oldKey = ByteArray(32) { it.toByte() }
        File(dir, "device.key").writeBytes(oldKey)
        val store = LinkStore(SecretVault(dir, guard))
        assertArrayEquals(oldKey, store.deviceKey.privateKey)
        assertFalse(File(dir, "device.key").readBytes().contentEquals(oldKey))
        store.save(PhoneLink(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "Telefono"))
        val again = LinkStore(SecretVault(dir, guard))
        assertArrayEquals(oldKey, again.deviceKey.privateKey)
        assertEquals("Telefono", again.phone()?.name)
    }

    @Test
    fun `portable - passphrase opens the folder, a wrong one doesn't and can't overwrite`() {
        val dir = tempDir()
        val file = File(dir, "master.pass")
        val first = PassphraseGuard(file)
        first.create("correct horse battery".toCharArray())
        SecretVault(dir, first).write("phone.link", "dati".toByteArray())
        assertTrue(file.isFile)

        // Another start (or another computer): locked until the passphrase is typed.
        val wrong = PassphraseGuard(file)
        assertFalse(wrong.unlock("sbagliata!!".toCharArray()))
        val blob = file.readBytes()
        // Locked: the vault can't read, and can't replace the key with a new one.
        assertNull(SecretVault(dir, wrong).read("phone.link"))
        assertThrows(app.kumo.desktop.KeyStoreUnavailable::class.java) { SecretVault(dir, wrong).write("x", byteArrayOf(1)) }
        assertArrayEquals(blob, file.readBytes())

        val right = PassphraseGuard(file)
        assertTrue(right.unlock("correct horse battery".toCharArray()))
        assertArrayEquals("dati".toByteArray(), SecretVault(dir, right).read("phone.link"))
    }

    @Test
    fun `DPAPI protects the master key on Windows`() {
        assumeTrue(System.getProperty("os.name").lowercase().startsWith("windows"))
        val dir = tempDir()
        val guard = DpapiGuard(File(dir, "master.dpapi"))
        val key = ByteArray(32) { (it * 7).toByte() }
        guard.store(key)
        assertFalse(File(dir, "master.dpapi").readBytes().contentEquals(key))
        assertArrayEquals(key, guard.load())
        SecretVault(dir, guard).write("f", "ok".toByteArray())
        assertArrayEquals("ok".toByteArray(), SecretVault(dir, DpapiGuard(File(dir, "master.dpapi"))).read("f"))
    }

    /**
     * Linux Secret Service through secret-tool, opt-in (KUMO_SECRET_SERVICE_TEST=1) because it
     * needs an unlocked keyring (e.g. gnome-keyring-daemon in a dbus session). Uses its own
     * account name, so the app's real key is never read or replaced.
     */
    @Test
    fun `Secret Service keeps the master key on Linux`() {
        assumeTrue(System.getenv("KUMO_SECRET_SERVICE_TEST") == "1")
        val account = "test-" + java.util.UUID.randomUUID()
        val guard = SecretToolGuard(account)
        try {
            assertNull(guard.load())
            val dir = tempDir()
            SecretVault(dir, guard).write("f", "ok".toByteArray())
            val stored = guard.load()
            assertEquals(SecretVault.KEY_LEN, stored?.size)
            // A new start: the key comes back from the keyring, not from a file.
            assertTrue(dir.listFiles()!!.none { it.name.contains("master") })
            assertArrayEquals("ok".toByteArray(), SecretVault(dir, SecretToolGuard(account)).read("f"))
            // Another account name (another app / user) doesn't get it.
            assertNull(SecretToolGuard(account + "-other").load())
        } finally {
            guard.delete()
        }
        assertNull(guard.load())
    }
}
