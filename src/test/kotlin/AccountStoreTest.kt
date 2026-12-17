import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import com.example.tuio.crypto.Onion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Desktop account: identity sealed in the vault, messages in an SQLCipher database. */
class AccountStoreTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun tempDir(): File = Files.createTempDirectory("kumo-account").toFile().apply { deleteOnExit() }

    @Test
    fun `identity is created once, reloads identical, never overwritten`() {
        val dir = tempDir()
        val vault = SecretVault(dir, MemoryGuard())
        val id = DesktopIdentity.create(vault, "  Ivan‮ PC\u0007 ")
        assertEquals("Ivan PC", id.name)
        assertTrue(id.onionAddress.endsWith(".onion") && id.onionAddress.length == 62)
        assertEquals(Onion.address(id.onionPublicKey), id.onionAddress)
        val again = DesktopIdentity.load(vault)!!
        assertArrayEquals(id.noise.publicKey, again.noise.publicKey)
        assertArrayEquals(id.onionSeed(), again.onionSeed())
        assertThrows(IllegalStateException::class.java) { DesktopIdentity.create(vault, "Altro") }
        assertFalse(String(File(dir, "account.identity").readBytes(), Charsets.ISO_8859_1).contains("Ivan"))
    }

    @Test
    fun `database is encrypted, reopens with its key, refuses without it`() {
        val dir = tempDir()
        val vault = SecretVault(dir, MemoryGuard())
        MessageDb.open(dir, vault).use { db ->
            assertEquals(3, db.schemaVersion)
            db.tx { c ->
                c.prepareStatement("INSERT INTO contacts(name, noise_key, onion_key, created_at) VALUES (?,?,?,?)").use {
                    it.setString(1, "Contatto segreto"); it.setBytes(2, ByteArray(32) { 1 }); it.setBytes(3, ByteArray(32) { 2 })
                    it.setLong(4, 1); it.executeUpdate()
                }
            }
        }
        val raw = File(dir, MessageDb.FILE).readBytes()
        val text = String(raw, Charsets.ISO_8859_1)
        assertFalse("plain SQLite header", text.startsWith("SQLite format 3"))
        assertFalse(text.contains("Contatto segreto"))
        assertFalse(text.contains("CREATE TABLE"))

        MessageDb.open(dir, vault).use { db ->
            val name = db.tx { c -> c.createStatement().use { s -> s.executeQuery("SELECT name FROM contacts").use { it.next(); it.getString(1) } } }
            assertEquals("Contatto segreto", name)
        }
        // Another machine/user (different master key): the database key can't be unsealed, and a
        // new key is never paired with the existing data.
        assertThrows(IllegalStateException::class.java) { MessageDb.open(dir, SecretVault(dir, MemoryGuard())) }
    }
}
