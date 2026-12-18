import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.Pairing
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.link.LinkProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * A linked computer that survives between runs (opt-in: KUMO_LINK_CHECK_DIR = a scratch folder),
 * to check a phone build that can't pair by text, e.g. a minified release over the paired debug
 * build: the first run pairs (paste pair.txt into the debug build's QR text field), later runs only
 * reconnect and read the chat named KUMO_LINK_CHAT (list, 150 + older, voice note as PCM).
 * Test data only: the key of this throwaway identity is kept in a plain file in that folder.
 */
class LinkedPhoneCheckTest {
    private class FileGuard(private val f: File) : KeyGuard {
        override fun load() = f.takeIf { it.exists() }?.readBytes()
        override fun store(key: ByteArray) = f.writeBytes(key)
        override fun delete() { f.delete() }
        override val label = "test"
    }

    @Test
    fun `linked computer against the installed phone build`() = runBlocking {
        val dir = System.getenv("KUMO_LINK_CHECK_DIR")?.let(::File)
        assumeTrue(dir != null)
        dir!!.mkdirs()
        val log = File(dir, "log.txt")
        fun step(s: String) = log.appendText("${System.currentTimeMillis() / 1000} $s\n")
        val links = LinkStore(SecretVault(File(dir, "vault").apply { mkdirs() }, FileGuard(File(dir, "test.key"))))
        val tor = TorRuntime(File(dir, "tordata"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            tor.start()
            step("tor online")
            val phone = links.phone() ?: run {
                val pairing = Pairing.start(tor, links)
                File(dir, "pair.txt").writeText(pairing.qr.encode())
                step("pair.txt written")
                try { withTimeout(900_000) { pairing.await() } } finally { pairing.close() }.also { step("paired") }
            }
            val session = PhoneSession(tor, links, phone)
            session.start(scope)
            try {
                val state = withTimeout(600_000) { session.state.first { it is PhoneState.Connected || it == PhoneState.Removed } }
                check(state is PhoneState.Connected) { "phone refused this computer: $state" }
                step("connected")
                val chats = session.chats
                val list = withTimeout(120_000) { chats.chats.first { it != null }!! }
                step("chat list: ${list.size} chats")
                val name = System.getenv("KUMO_LINK_CHAT") ?: return@runBlocking step("DONE (no KUMO_LINK_CHAT)")
                val chat = list.first { it.name == name }
                chats.open(chat.id)
                val first = withTimeout(120_000) { chats.messages.first { it != null }!! }
                step("opened '$name': ${first.size} messages, more=${chats.more.value}")
                if (chats.more.value) {
                    chats.loadMore()
                    val all = withTimeout(120_000) { chats.messages.first { (it?.size ?: 0) > first.size }!! }
                    step("after 'load older': ${all.size} messages")
                }
                val voice = chats.messages.value!!.firstOrNull { it.kind == LinkProtocol.K_VOICE }
                if (voice != null) {
                    val pcm = withTimeout(300_000) { chats.fetchBytes(voice.id, LinkProtocol.W_AUDIO, 16 shl 20) }
                        ?: error("voice note refused")
                    step("voice note as PCM: ${pcm.size} bytes (${"%.2f".format(pcm.size / (2.0 * LinkProtocol.PCM_RATE))} s)")
                }
                step("DONE")
            } finally {
                session.stop()
            }
        } catch (e: Throwable) {
            step("FAILED ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            scope.cancel(); tor.stop()
        }
    }
}
