import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AccountSlots
import app.kumo.desktop.account.DesktopIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Several desktop accounts on one computer: separate folders, one master key. */
class AccountSlotsTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        var broken = false
        override fun load(): ByteArray? { if (broken) throw IOException("locked"); return key }
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `the first account stays in the data folder, the others get their own`() {
        val dir = TestDirs.create("kumo-slots")
        val vault = SecretVault(dir, MemoryGuard())
        val slots = AccountSlots(dir, vault)
        assertEquals(emptyList<Any>(), slots.list())

        val first = slots.newSlot()
        assertEquals(dir, first.dir)
        DesktopIdentity.create(first.vault, "Primo")
        first.openDb().close()

        val second = slots.newSlot()
        assertEquals(File(dir, "accounts/2"), second.dir)
        DesktopIdentity.create(second.vault, "Secondo")
        second.openDb().close()
        assertTrue(File(second.dir, "kumo.db").isFile)

        val third = slots.newSlot()
        assertEquals(File(dir, "accounts/3"), third.dir)

        assertEquals(listOf("Primo", "Secondo"), slots.list().map { it.loadIdentity()!!.name })
        // Different identities, not copies of each other.
        val ids = slots.list().map { it.loadIdentity()!!.onionAddress }
        assertNotEquals(ids[0], ids[1])
    }

    @Test
    fun `a half-made folder is reused, one with a database is never touched`() {
        val dir = TestDirs.create("kumo-slots")
        val slots = AccountSlots(dir, SecretVault(dir, MemoryGuard()))
        DesktopIdentity.create(slots.newSlot().vault, "Primo")
        File(dir, "accounts/2").mkdirs() // crash right after creating the folder
        assertEquals(File(dir, "accounts/2"), slots.newSlot().dir)
        File(dir, "accounts/2/kumo.db").writeText("x") // database without identity: leave it alone
        assertEquals(File(dir, "accounts/3"), slots.newSlot().dir)
    }

    @Test
    fun `an account's file can't be passed off as another's`() {
        val dir = TestDirs.create("kumo-slots")
        val root = SecretVault(dir, MemoryGuard())
        val a = root.scoped("accounts/2")
        val b = root.scoped("accounts/3")
        a.write("account.identity", "chiavi di A".toByteArray())
        assertArrayEquals("chiavi di A".toByteArray(), a.read("account.identity"))
        File(dir, "accounts/3").mkdirs()
        File(dir, "accounts/2/account.identity").copyTo(File(dir, "accounts/3/account.identity"))
        File(dir, "accounts/2/account.identity").copyTo(File(dir, "account.identity"))
        assertNull(b.read("account.identity"))
        assertNull(root.read("account.identity"))
        assertThrows(IllegalArgumentException::class.java) { root.scoped("../elsewhere") }
    }

    @Test
    fun `the master key is never replaced while another account's files exist`() {
        val dir = TestDirs.create("kumo-slots")
        val guard = MemoryGuard()
        val root = SecretVault(dir, guard)
        root.scoped("accounts/2").write("account.identity", "chiavi".toByteArray())
        val original = guard.key!!.copyOf()
        // Nothing sealed in the data folder itself, only in accounts/2: still a key worth keeping.
        guard.broken = true
        assertThrows(Exception::class.java) { SecretVault(dir, guard).scoped("accounts/2").read("account.identity") ?: error("unreadable") }
        guard.broken = false
        assertArrayEquals(original, guard.key)
        assertArrayEquals("chiavi".toByteArray(), SecretVault(dir, guard).scoped("accounts/2").read("account.identity"))
    }
}
