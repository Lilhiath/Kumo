import app.kumo.desktop.KeyGuard
import app.kumo.desktop.PassphraseGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.tor.BridgeMode
import app.kumo.desktop.tor.BridgePlan
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.Bridges
import app.kumo.desktop.tor.OnionSelfCheck
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BridgesTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun tempDir() = Files.createTempDirectory("kumo-bridges").toFile().apply { deleteOnExit() }

    @Test
    fun `pasted lines - only known transports or plain bridges, nothing that can add Tor options`() {
        val obfs4 = Bridges.BUILTIN_OBFS4.first()
        val text = """
            Bridge $obfs4
            1.2.3.4:443 0123456789ABCDEF0123456789ABCDEF01234567
            [2001:db8::1]:9001 0123456789ABCDEF0123456789ABCDEF01234567
            evil 1.2.3.4:443 X
            obfs4 1.2.3.4:443 X cert=a${"\r"}SocksPort 0.0.0.0:9050
            obfs4 1.2.3.4:443 X cert=è
            UseBridges 0
            $obfs4
        """.trimIndent()
        val lines = Bridges.parse(text)
        // A carriage return splits a line: "SocksPort ..." becomes a line of its own and is dropped.
        assertEquals(listOf(obfs4, "1.2.3.4:443 0123456789ABCDEF0123456789ABCDEF01234567",
            "[2001:db8::1]:9001 0123456789ABCDEF0123456789ABCDEF01234567", "obfs4 1.2.3.4:443 X cert=a"), lines)
        assertEquals(obfs4, lines[0])
        assertTrue(lines.none { "SocksPort" in it || "UseBridges" in it })
        assertEquals("obfs4", Bridges.transportOf(lines[0]))
        assertEquals(null, Bridges.transportOf(lines[1]))
        assertEquals(20, Bridges.parse((1..40).joinToString("\n") { "obfs4 1.2.3.$it:443 X" }).size)
    }

    @Test
    fun `settings - custom bridges sealed, mode plain, never direct once bridges are chosen`() {
        val dir = tempDir()
        val vault = SecretVault(dir, MemoryGuard())
        val s = BridgeSettings(dir) { vault }
        assertEquals(BridgeMode.OFF, s.mode)
        assertEquals(BridgePlan.Direct, s.plan())

        val line = Bridges.BUILTIN_OBFS4[1]
        s.save(BridgeMode.CUSTOM, "Bridge $line\nnonsense")
        assertEquals(BridgePlan.Use(listOf(line)), s.plan())
        // On disk: the mode in clear, the bridge address only sealed.
        assertEquals("CUSTOM", File(dir, "bridges.mode").readText())
        val ip = line.split(' ')[1].substringBefore(':')
        assertTrue(dir.walkTopDown().filter { it.isFile }.none { String(it.readBytes(), Charsets.ISO_8859_1).contains(ip) })

        // Saving another mode with null keeps the sealed lines; the built-in sets need no vault.
        s.save(BridgeMode.SNOWFLAKE, null)
        assertEquals(BridgePlan.Use(Bridges.BUILTIN_SNOWFLAKE), s.plan())
        assertTrue(s.customText()!!.contains(line))

        // Custom but nothing valid: Tor must not start at all (never silently direct).
        s.save(BridgeMode.CUSTOM, "UseBridges 0")
        assertTrue(s.plan() is BridgePlan.Blocked)

        // Portable version, still locked: custom lines unreadable, Tor waits for the unlock.
        val pdir = tempDir()
        val guard = PassphraseGuard(File(pdir, "master.pass")).apply { create("passphrase-lunga".toCharArray()) }
        BridgeSettings(pdir) { SecretVault(pdir, guard) }.save(BridgeMode.CUSTOM, line)
        val locked = PassphraseGuard(File(pdir, "master.pass"))
        val ls = BridgeSettings(pdir) { SecretVault(pdir, locked) }
        assertEquals(null, ls.customText())
        assertTrue(ls.plan() is BridgePlan.Blocked)
        assertTrue(locked.unlock("passphrase-lunga".toCharArray()))
        assertEquals(BridgePlan.Use(listOf(line)), ls.plan())
    }

    @Test
    fun `Tor with blocked bridges stays off, without starting`() = runBlocking {
        val dir = tempDir()
        val tor = TorRuntime(dir) { BridgePlan.Blocked("bloccato") }
        tor.start()
        val s = tor.state.value
        assertTrue(s is TorState.Error && s.message == "bloccato")
        assertFalse(File(dir, "tor").resolve("torrc").exists())
    }

    /**
     * Real Tor through the built-in bridges, opt-in (KUMO_BRIDGE_TEST=obfs4 or snowflake, minutes):
     * needs lyrebird, e.g. KUMO_PT_DIR=build/app-resources/windows-x64 after `gradlew extractTransports`.
     */
    @Test
    fun `real Tor bootstraps through the built-in bridges and reaches an onion`() = runBlocking {
        val which = System.getenv("KUMO_BRIDGE_TEST")
        assumeTrue(which != null)
        val lines = if (which == "snowflake") Bridges.BUILTIN_SNOWFLAKE else Bridges.BUILTIN_OBFS4
        val dir = tempDir()
        val tor = TorRuntime(dir) { BridgePlan.Use(lines) }
        try {
            val started = System.currentTimeMillis()
            tor.start()
            val s = withTimeout(300_000) { tor.state.first { it == TorState.Online || it is TorState.Error } }
            check(s == TorState.Online) { "Tor: $s" }
            println("bootstrap via $which: ${(System.currentTimeMillis() - started) / 1000} s")
            assertTrue(tor.usingBridges)
            // Bridges were given over the control port: none in the torrc on disk.
            val torrc = File(dir, "tor/torrc").readText()
            assertFalse("Bridge" in torrc || "ClientTransportPlugin" in torrc)
            println("onion self-check: ${OnionSelfCheck.run(tor) / 1000} s")
        } finally {
            tor.stop()
            dir.deleteRecursively()
        }
    }
}
