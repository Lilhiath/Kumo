import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.AccountState
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.PeerInvite
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Manual interoperability check with a real phone (opt-in: KUMO_INTEROP_DIR = a scratch folder).
 * Writes invite.txt there; open it on the phone (am start -d kumo://i/...), accept, and send
 * "ciao dal telefono". The desktop answers "ciao dal computer" and waits for the phone's ack.
 * Progress goes to log.txt in the same folder (no message contents are logged by the app itself).
 */
class PhoneInteropTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `talks with a real phone`() = runBlocking {
        val out = System.getenv("KUMO_INTEROP_DIR")?.let(::File)
        assumeTrue(out != null)
        out!!.mkdirs()
        val log = File(out, "log.txt").apply { writeText("") }
        fun step(s: String) = log.appendText("${System.currentTimeMillis() / 1000} $s\n")
        val dir = Files.createTempDirectory("kumo-interop").toFile()
        val tor = TorRuntime(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vault = SecretVault(dir, MemoryGuard())
            val service = AccountService(tor, DesktopIdentity.create(vault, "Computer"), MessageDb.open(dir, vault), app.kumo.desktop.account.AttachmentStore(dir))
            service.start(scope)
            tor.start()
            withTimeout(300_000) { service.state.first { it == AccountState.Reachable } }
            step("reachable")
            val token = service.store.createInviteToken()
            File(out, "invite.txt").writeText(PeerInvite(true, service.identity.noise.publicKey, token, service.identity.onionPublicKey, true).toText())
            step("invite written")
            val store = service.store
            val contact = withTimeout(600_000) {
                while (true) { store.chats().firstOrNull()?.let { return@withTimeout it.contact }; delay(1_000) }
                @Suppress("UNREACHABLE_CODE") error("")
            }
            step("contact connected: name='${contact.name}' pq=${contact.pq}")
            if (System.getenv("KUMO_INTEROP_FILES") == "1") {
                // Files both ways: a photo from the computer, then one shared from the phone.
                val img = java.awt.image.BufferedImage(800, 600, java.awt.image.BufferedImage.TYPE_INT_RGB)
                img.createGraphics().apply { color = java.awt.Color(0, 168, 132); fillRect(0, 0, 400, 600); dispose() }
                val src = File(dir, "dal_computer.jpg").also { javax.imageio.ImageIO.write(img, "jpg", it) }
                app.kumo.desktop.account.AccountFiles.send(store, contact.id, src)
                service.node.wake(contact.id)
                step("photo offered to the phone")
                withTimeout(900_000) {
                    while (store.messages(contact.id).none { it.outgoing && it.file != null && it.state in setOf("DELIVERED", "READ") }) delay(1_000)
                }
                step("photo delivered to the phone")
                val got = withTimeout(900_000) {
                    while (true) {
                        store.messages(contact.id).firstOrNull { !it.outgoing && it.file?.state == "DONE" }?.let { return@withTimeout it }
                        store.messages(contact.id).firstOrNull { !it.outgoing && it.file?.state == "FAILED" }?.let { error("phone file FAILED") }
                        delay(1_000)
                    }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                val decoded = app.kumo.desktop.account.AccountFiles.decodePhoto(store, got.file!!, 480)
                step("photo from the phone received: mime=${got.file!!.mime} size=${got.file!!.size} decoded=${decoded?.let { "${it.width}x${it.height}" }}")
            } else {
                withTimeout(600_000) {
                    while (store.messages(contact.id).none { !it.outgoing && it.body == "ciao dal telefono" }) delay(1_000)
                }
                step("received text from phone")
                store.sendText(contact.id, "ciao dal computer")
                service.node.wake(contact.id)
                withTimeout(600_000) {
                    while (store.messages(contact.id).none { it.outgoing && it.state in setOf("DELIVERED", "READ") }) delay(1_000)
                }
                step("reply delivered (phone acked)")
                withTimeout(300_000) {
                    while (store.messages(contact.id).none { it.outgoing && it.state == "READ" }) delay(1_000)
                }
                step("reply read on phone")
            }
            service.stop()
            step("DONE")
        } catch (e: Throwable) {
            step("FAILED ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            scope.cancel(); tor.stop(); dir.deleteRecursively()
        }
    }
}
