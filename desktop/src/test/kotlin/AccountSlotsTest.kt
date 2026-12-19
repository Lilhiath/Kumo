import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AccountSlots
import app.kumo.desktop.account.DesktopIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The desktop account: one per computer, in the data folder. */
class AccountSlotsTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `one account per computer`() {
        val dir = TestDirs.create("kumo-slots")
        val slots = AccountSlots(dir, SecretVault(dir, MemoryGuard()))
        assertNull(slots.current())
        val slot = slots.newSlot()
        assertEquals(dir, slot.dir)
        DesktopIdentity.create(slot.vault, "Primo")
        slot.openDb().close()
        assertEquals("Primo", slots.current()!!.loadIdentity()!!.name)
        assertThrows(IllegalStateException::class.java) { slots.newSlot() }
    }

    @Test
    fun `a new name is saved, keys and address stay`() {
        val dir = TestDirs.create("kumo-slots")
        val vault = SecretVault(dir, MemoryGuard())
        val id = DesktopIdentity.create(vault, "Primo")
        val onion = id.onionAddress
        id.rename("  Nuovo‮nome  ")
        assertEquals("Nuovonome", id.name)
        val again = DesktopIdentity.load(vault)!!
        assertEquals("Nuovonome", again.name)
        assertEquals(onion, again.onionAddress)
        assertThrows(IllegalArgumentException::class.java) { id.rename("   ") }
    }
}
