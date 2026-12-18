import app.kumo.desktop.tor.ConnectFailures
import app.kumo.desktop.tor.SelfCheckPolicy
import app.kumo.desktop.tor.SelfCheckPolicy.Action
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Self-check, NEWNYM and Tor state reset, without a real Tor. */
class ReachabilityTest {

    @Test
    fun `self-check republishes after two failures and resets state if still unreachable`() {
        val p = SelfCheckPolicy()
        assertEquals(Action.NONE, p.onUnreachable())
        assertEquals(Action.REPUBLISH, p.onUnreachable())
        assertEquals(Action.NONE, p.onUnreachable())
        assertEquals(Action.RESET_STATE, p.onUnreachable())
        // Reachable again: a new failure streak starts from republishing, not from a state reset.
        p.onReachable()
        assertEquals(Action.NONE, p.onUnreachable())
        assertEquals(Action.REPUBLISH, p.onUnreachable())
        // A success in between interrupts the streak.
        p.onReachable()
        assertEquals(Action.NONE, p.onUnreachable())
        p.onReachable()
        assertEquals(Action.NONE, p.onUnreachable())
    }

    @Test
    fun `newnym after three failed connects, at most every ten minutes, never without network`() {
        var now = 1_000_000L
        val f = ConnectFailures(now = { now })
        // Offline failures are not Tor's fault.
        repeat(10) { assertFalse(f.report(ok = false, networkUsable = false)) }
        assertFalse(f.report(false, true))
        assertFalse(f.report(false, true))
        assertTrue(f.report(false, true))
        // Three more right away: rate limited.
        repeat(5) { assertFalse(f.report(false, true)) }
        now += 10 * 60_000L
        assertTrue(f.report(false, true))
        // A success resets the count.
        now += 20 * 60_000L
        assertFalse(f.report(false, true))
        assertFalse(f.report(false, true))
        assertFalse(f.report(true, true))
        assertFalse(f.report(false, true))
        assertFalse(f.report(false, true))
        assertTrue(f.report(false, true))
    }

    @Test
    fun `state reset deletes only Tor's state, once`() {
        val dir = Files.createTempDirectory("kumo-reach").toFile()
        try {
            val tor = TorRuntime(dir)
            val torDir = File(dir, "tor").apply { mkdirs() }
            val state = File(torDir, "state").apply { writeText("Guard in EntryGuard ...") }
            val cache = File(torDir, "cached-microdesc-consensus").apply { writeText("x") }
            assertFalse(tor.applyPendingStateReset())
            assertTrue(state.exists())
            tor.requestStateReset()
            assertTrue(tor.stateResetPending)
            assertTrue(tor.applyPendingStateReset())
            assertFalse(state.exists())
            assertTrue(cache.exists())
            assertFalse(tor.stateResetPending)
            // Kumo's own files next to Tor's directory are never touched.
            state.writeText("new guards")
            assertFalse(tor.applyPendingStateReset())
            assertTrue(state.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `network change is announced to listeners`() = runBlocking {
        val dir = Files.createTempDirectory("kumo-reach").toFile()
        try {
            val tor = TorRuntime(dir)
            val got = async(start = CoroutineStart.UNDISPATCHED) { tor.networkChanges.first() }
            tor.onNetworkEvent() // Tor off: no NEWNYM, but listeners hear it
            withTimeout(5_000) { got.await() }
        } finally {
            dir.deleteRecursively()
        }
    }
}
