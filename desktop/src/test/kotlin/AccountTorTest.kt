import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.AccountState
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Real Tor, opt-in (KUMO_TOR_TEST=1, takes minutes): the account's onion is published and answers
 * through Tor, in a throwaway data directory.
 */
class AccountTorTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `account onion becomes reachable`() = runBlocking {
        assumeTrue(System.getenv("KUMO_TOR_TEST") == "1")
        val dir = TestDirs.create("kumo-tor")
        val tor = TorRuntime(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vault = SecretVault(dir, MemoryGuard())
            val service = AccountService(tor, DesktopIdentity.create(vault, "Test"), MessageDb.open(dir, vault), app.kumo.desktop.account.AttachmentStore(dir))
            service.start(scope)
            tor.start()
            val end = withTimeout(300_000) {
                service.state.first { it is AccountState.Reachable || it is AccountState.Error && it.message.contains("raggiungibile") }
            }
            check(end == AccountState.Reachable) { "not reachable: $end" }
            // Republish + NEWNYM (what the self-check does after two failures): same address, still reachable.
            val onion = tor.republish(service.identity.onionSeed(), service.identity.onionPublicKey, 1)
            check(onion == com.example.tuio.crypto.Onion.address(service.identity.onionPublicKey))
            tor.newIdentity()
            val socket = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
            socket.use { s ->
                tor.republish(service.identity.onionSeed(), service.identity.onionPublicKey, s.localPort)
                val deadline = System.currentTimeMillis() + 240_000
                var ok = false
                while (!ok && System.currentTimeMillis() < deadline) {
                    ok = runCatching {
                        java.net.Socket(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", tor.socksPort))).use {
                            it.connect(java.net.InetSocketAddress.createUnresolved(onion, TorRuntime.VIRTUAL_PORT), 60_000)
                        }
                    }.isSuccess
                    if (!ok) Thread.sleep(5_000)
                }
                check(ok) { "not reachable after republish" }
            }
            service.stop()
        } finally {
            scope.cancel()
            tor.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `two accounts on one Tor are both reachable`() = runBlocking {
        assumeTrue(System.getenv("KUMO_TOR_TEST") == "1")
        val dir = TestDirs.create("kumo-tor")
        val tor = TorRuntime(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val slots = app.kumo.desktop.account.AccountSlots(dir, SecretVault(dir, MemoryGuard()))
            val services = listOf("Uno", "Due").map { name ->
                val slot = slots.newSlot()
                DesktopIdentity.create(slot.vault, name)
                AccountService(tor, slot.loadIdentity()!!, slot.openDb(), slot.attachments())
            }
            check(services[0].identity.onionAddress != services[1].identity.onionAddress)
            services.forEach { it.start(scope) }
            tor.start()
            withTimeout(420_000) {
                services.forEach { s -> s.state.first { it == AccountState.Reachable } }
            }
            services.forEach { it.stop() }
        } finally {
            scope.cancel()
            tor.stop()
            dir.deleteRecursively()
        }
    }
}
