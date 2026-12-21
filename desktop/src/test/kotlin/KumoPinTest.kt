import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.lock.AppLock
import app.kumo.desktop.lock.KumoPin
import app.kumo.desktop.lock.Wipe
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Kumo PIN, anti-coercion PIN, lock and "erase everything" on the computer. */
class KumoPinTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private var now = 1_000_000L
    private val dir = TestDirs.create("kumo-pin")
    private val guard = MemoryGuard()
    private val vault = SecretVault(dir, guard)
    private fun pin() = KumoPin(vault) { now }

    @Test
    fun `main and anti-coercion PIN are told apart and survive a restart`() = runBlocking {
        val p = pin()
        assertFalse(p.isSet.value)
        assertTrue(p.setMain("1234"))
        assertFalse("same as the main one", p.setDuress("1234", KumoPin.DuressAction.EMPTY))
        assertTrue(p.setDuress("9876", KumoPin.DuressAction.WIPE))
        assertFalse("same as the anti-coercion one", p.setMain("9876"))
        val again = pin()
        assertTrue(again.isSet.value)
        assertTrue(again.duressSet.value)
        assertEquals(KumoPin.DuressAction.WIPE, again.duressAction)
        assertEquals(KumoPin.Result.MAIN, again.check("1234"))
        assertEquals(KumoPin.Result.DURESS, again.check("9876"))
        assertEquals(KumoPin.Result.WRONG, again.check("0000"))
    }

    @Test
    fun `the file doesn't show whether an anti-coercion PIN exists`() = runBlocking {
        val p = pin()
        p.setMain("1234")
        val file = File(dir, "lock.pin")
        val without = file.length()
        p.setDuress("5555", KumoPin.DuressAction.EMPTY)
        assertEquals(without, file.length())
        p.clearDuress()
        assertEquals(without, file.length())
        assertFalse(pin().duressSet.value)
        // Sealed: no hash in clear.
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("1234"))
    }

    @Test
    fun `after five wrong PINs there is a wait, also after a restart`() = runBlocking {
        val p = pin()
        p.setMain("1234")
        repeat(5) { assertEquals(KumoPin.Result.WRONG, p.check("1111")) }
        assertTrue(p.waitSeconds() > 0)
        assertEquals(KumoPin.Result.WAIT, pin().check("1234"))
        now += 31_000
        assertEquals(KumoPin.Result.MAIN, pin().check("1234"))
        assertEquals(0, pin().waitSeconds())
    }

    @Test
    fun `removing the PIN removes the anti-coercion one too`() = runBlocking {
        val p = pin()
        p.setMain("1234"); p.setDuress("5678", KumoPin.DuressAction.EMPTY)
        p.clearAll()
        assertFalse(p.isSet.value); assertFalse(p.duressSet.value)
        assertFalse(File(dir, "lock.pin").exists())
        assertEquals(KumoPin.Result.WRONG, pin().check("5678"))
    }

    @Test
    fun `lock, empty Kumo, automatic lock and hidden chats`() = runBlocking {
        val p = pin()
        p.setMain("1234"); p.setDuress("5678", KumoPin.DuressAction.EMPTY)
        assertEquals("no automatic lock until the user picks one", 0, pin().autoLockMinutes.value)
        p.setAutoLock(5)
        val lock = AppLock(pin()) { now }
        assertTrue("locked at start", lock.locked.value)
        assertEquals(KumoPin.Result.DURESS, lock.unlockWithPin("5678"))
        assertFalse(lock.locked.value); assertTrue(lock.decoy.value)
        assertFalse("never in the empty Kumo", lock.revealHidden("1234"))
        lock.onWindowAway(hidden = false)
        assertTrue("the empty Kumo locks when minimized", lock.locked.value)
        assertEquals(KumoPin.Result.MAIN, lock.unlockWithPin("1234"))
        assertFalse(lock.decoy.value)
        lock.onWindowAway(hidden = false)
        assertFalse("the real one waits for the automatic lock", lock.locked.value)
        assertTrue(lock.revealHidden("1234"))
        assertTrue(lock.hiddenShown.value)
        now += 4 * 60_000; lock.tick()
        assertFalse(lock.locked.value)
        now += 2 * 60_000; lock.tick()
        assertTrue("5 minutes without use", lock.locked.value)
        assertFalse(lock.hiddenShown.value)
    }

    @Test
    fun `the anti-coercion PIN set to erase destroys the key and the files`() = runBlocking {
        val p = pin()
        p.setMain("1234"); p.setDuress("5678", KumoPin.DuressAction.WIPE)
        vault.write("identity", "secret".toByteArray())
        File(dir, "acc").mkdirs(); File(dir, "acc/kumo.db").writeText("x")
        var wiped = false
        val lock = AppLock(pin()) { now }.apply { onWipe = { Wipe.now(dir, vault); wiped = true } }
        lock.unlockWithPin("5678")
        assertTrue(wiped)
        assertNull("master key gone", guard.key)
        assertTrue(lock.locked.value)
        assertTrue(dir.listFiles()!!.all { it.name == "wipe.pending" })
        Wipe.finishPending(dir)
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
