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
        val dir = Files.createTempDirectory("kumo-tor").toFile()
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
            service.stop()
        } finally {
            scope.cancel()
            tor.stop()
            dir.deleteRecursively()
        }
    }
}
