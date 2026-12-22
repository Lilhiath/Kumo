import app.kumo.desktop.SecretVault
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.Pairing
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import app.kumo.desktop.tor.BridgePlan
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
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
 * A real linked phone (an emulator with Kumo 1.20.3+, opt-in: KUMO_PHONE_E2E=1, several minutes).
 * This computer runs headless: real Tor, pairing, session. The QR text is written to
 * KUMO_PHONE_E2E_QR (open it on the phone, e.g. adb shell am start -d '<link>', and confirm).
 * Then: capabilities, card, picture, a file, a place and (in a group) a poll, each checked in the
 * phone's own chat as it comes back over the session.
 */
class PhoneE2ETest {
    private class MemoryGuard : app.kumo.desktop.KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun log(s: String) = println("E2E: $s")

    private suspend fun chatWhere(session: PhoneSession, id: Long, ok: (app.kumo.desktop.link.ChatItem) -> Boolean) =
        withTimeout(60_000) { session.chats.chats.first { l -> l?.firstOrNull { it.id == id }?.let(ok) == true } }

    private suspend fun msgsWhere(session: PhoneSession, ok: (List<app.kumo.desktop.link.MsgItem>) -> Boolean) =
        withTimeout(120_000) { session.chats.messages.first { it != null && ok(it) } }!!

    /** Chat and message actions (phone 1.20.4), each seen coming back from the phone; all undone at the end. */
    private suspend fun actions(session: PhoneSession, target: app.kumo.desktop.link.ChatItem, placeId: Long) {
        val c = session.chats
        check(c.canAct.value) { "chat ${target.name} is read-only" }
        // Reaction, then removed.
        check(c.messageAction(placeId, LinkProtocol.A_REACT, mapOf("emoji" to "👍")))
        msgsWhere(session) { l -> l.firstOrNull { it.id == placeId }?.my == "👍" }
        check(c.messageAction(placeId, LinkProtocol.A_REACT, mapOf("emoji" to "")))
        msgsWhere(session) { l -> l.firstOrNull { it.id == placeId }?.my == null }
        log("reaction added and removed")
        // A reply that quotes the place, edited, then deleted for me.
        val text = "E2E reply ${System.currentTimeMillis()}"
        check(c.sendText(text, replyTo = placeId))
        val reply = msgsWhere(session) { l -> l.any { it.text == text } }.last { it.text == text }
        check(reply.quote?.missing == false && reply.quote?.mine == true && reply.quote?.kind == LinkProtocol.K_LOCATION) { "quote: ${reply.quote}" }
        check(c.messageAction(reply.id, LinkProtocol.A_EDIT, mapOf("text" to "$text edited")))
        // Still queued (contact offline) it is simply replaced, without the "edited" mark: only the text is checked.
        msgsWhere(session) { l -> l.firstOrNull { it.id == reply.id }?.text == "$text edited" }
        check(c.messageAction(reply.id, LinkProtocol.A_DELETE_ME))
        msgsWhere(session) { l -> l.none { it.id == reply.id } }
        log("reply with quote, edited, deleted")
        // A refused action: editing someone else's (or a missing) message.
        check(c.messageAction(Long.MAX_VALUE, LinkProtocol.A_EDIT, mapOf("text" to "x")))
        withTimeout(60_000) { c.refusals.first { it.what == LinkProtocol.T_MSG_ACT } }
        log("unknown message refused")
        // Chat actions: mute, pin, rename, block, all undone.
        check(c.chatAction(target.id, LinkProtocol.A_MUTE, mapOf("until" to Long.MAX_VALUE.toString())))
        chatWhere(session, target.id) { it.muted }
        check(c.chatAction(target.id, LinkProtocol.A_UNMUTE))
        chatWhere(session, target.id) { !it.muted }
        log("muted and unmuted")
        if (!target.pinned) {
            check(c.chatAction(target.id, LinkProtocol.A_PIN))
            chatWhere(session, target.id) { it.pinned }
            check(c.chatAction(target.id, LinkProtocol.A_UNPIN))
            chatWhere(session, target.id) { !it.pinned }
            log("pinned and unpinned")
        }
        val renamed = (target.name.take(30) + " E2E")
        check(c.chatAction(target.id, LinkProtocol.A_RENAME, mapOf("name" to renamed)))
        chatWhere(session, target.id) { it.name == renamed }
        check(c.chatAction(target.id, LinkProtocol.A_RENAME, mapOf("name" to target.name)))
        chatWhere(session, target.id) { it.name == target.name }
        log("renamed and back")
        if (!target.blocked) {
            check(c.chatAction(target.id, LinkProtocol.A_BLOCK))
            chatWhere(session, target.id) { it.blocked }
            check(c.chatAction(target.id, LinkProtocol.A_UNBLOCK))
            chatWhere(session, target.id) { !it.blocked }
            log("blocked and unblocked")
        }
    }

    @Test
    fun `linked phone - card, picture, file, place, poll`() = runBlocking {
        assumeTrue(System.getenv("KUMO_PHONE_E2E") == "1")
        val qrFile = File(System.getenv("KUMO_PHONE_E2E_QR") ?: error("KUMO_PHONE_E2E_QR missing"))
        val dir = TestDirs.create("kumo-e2e")
        val tor = TorRuntime(dir, { BridgePlan.Direct })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            withTimeout(300_000) { tor.start() }
            check(tor.state.value == TorState.Online)
            log("Tor online")
            val store = LinkStore(SecretVault(File(dir, "vault").apply { mkdirs() }, MemoryGuard()))
            val phone = Pairing.start(tor, store).use { p ->
                qrFile.writeText(p.qr.encode())
                log("QR written, waiting for the phone")
                withTimeout(600_000) { p.await() }
            }
            log("paired with ${phone.name}")
            val session = PhoneSession(tor, store, phone)
            session.start(scope)
            val connected = withTimeout(300_000) { session.state.first { it is PhoneState.Connected } } as PhoneState.Connected
            log("connected, caps=${connected.caps}")
            check(LinkProtocol.CAP_INFO in connected.caps && LinkProtocol.CAP_PUT in connected.caps) { "phone without the new protocol" }
            val chats = withTimeout(120_000) { session.chats.chats.first { !it.isNullOrEmpty() } }!!
            log("chats: ${chats.size}, with picture: ${chats.count { it.photo != null }}")

            // Card and picture of every chat that has one (pictures decoded as the UI does).
            for (c in chats) {
                check(session.chats.requestInfo(c.id))
                val info = withTimeout(60_000) { session.chats.info.first { it?.chat == c.id } }!!
                check(info["name"] == c.name) { "card name ${info["name"]} != ${c.name}" }
                if (info.flag("group")) check((info["members"]?.toIntOrNull() ?: 0) >= 1) { "group card without members" }
                else check(info["mode"] in setOf("FAST", "HIDDEN") && info["verification"] != null) { "contact card incomplete: ${info.fields.keys}" }
                log("card ok: ${if (info.flag("group")) "group" else "contact"} fields=${info.fields.size}")
                if (c.photo != null) {
                    val jpeg = withTimeout(60_000) { session.chats.fetchPhoto(c.id) }
                    check(jpeg != null && jpeg.size in 100..LinkProtocol.PHOTO_MAX_BYTES) { "picture of ${c.id}: ${jpeg?.size}" }
                    val img = org.apache.commons.imaging.Imaging.getBufferedImage(jpeg)
                    log("picture ok: ${jpeg.size} bytes, ${img.width}x${img.height}")
                }
            }

            // A file, a place and a poll, then the phone's chat must show them.
            val target = chats.firstOrNull { !it.group && it.kind != LinkProtocol.K_NOTE } ?: chats.first()
            val name = "kumo-e2e-${System.currentTimeMillis()}.txt"
            val file = File(dir, name).apply { writeBytes(ByteArray(LinkProtocol.DATA_CHUNK * 3 + 17) { ('a' + it % 26).code.toByte() }) }
            val started = System.currentTimeMillis()
            check(session.chats.sendFile(target.id, file, "e2e caption")) { "file refused" }
            log("file queued on the phone in ${System.currentTimeMillis() - started} ms")
            check(session.chats.sendLocation(target.id, 45.46421, 9.19, "E2E place"))
            session.chats.open(target.id)
            val msgs = withTimeout(120_000) {
                session.chats.messages.first { list ->
                    list != null && list.any { it.kind == LinkProtocol.K_FILE && it.text == name } && list.any { it.kind == LinkProtocol.K_LOCATION && "E2E place" in it.text }
                }
            }!!
            val sentFile = msgs.last { it.kind == LinkProtocol.K_FILE && it.text == name }
            check(sentFile.outgoing && sentFile.size == file.length()) { "file in chat: ${sentFile.size} bytes" }
            log("file and place in the chat (${target.name}), file ${sentFile.size} bytes, mime ${sentFile.mime}")
            // The phone gives the original back: same bytes.
            val back = withTimeout(60_000) { session.chats.fetchBytes(sentFile.id, LinkProtocol.W_FILE, 1 shl 20) }
            check(back != null && back.contentEquals(file.readBytes())) { "file read back differs" }
            log("file read back from the phone: identical")
            if (LinkProtocol.CAP_ACT in connected.caps) actions(session, target, msgs.last { it.kind == LinkProtocol.K_LOCATION && "E2E place" in it.text }.id)
            else log("phone older than 1.20.4: actions skipped")

            val group = chats.firstOrNull { it.group }
            if (group != null) {
                check(session.chats.sendPoll(group.id, "E2E poll?", listOf("Si", "No"), multi = false))
                session.chats.open(group.id)
                val polls = withTimeout(120_000) { session.chats.messages.first { l -> l != null && l.any { it.kind == LinkProtocol.K_POLL && it.text == "E2E poll?" } } }!!
                log("poll in the group (${group.name})")
                if (LinkProtocol.CAP_ACT in connected.caps && session.chats.canAct.value) {
                    val poll = polls.last { it.kind == LinkProtocol.K_POLL && it.text == "E2E poll?" }
                    check(poll.poll?.options == listOf("Si", "No")) { "poll options: ${poll.poll}" }
                    check(session.chats.messageAction(poll.id, LinkProtocol.A_VOTE, mapOf("c" to "1")))
                    withTimeout(60_000) { session.chats.messages.first { l -> l?.firstOrNull { it.id == poll.id }?.poll?.mine == setOf(1) } }
                    log("voted in the poll from the computer")
                }
            } else log("no group on the phone: poll skipped")

            // A poll in a 1:1 chat is refused by the phone, as on the phone itself.
            val single = chats.firstOrNull { !it.group && it.kind != LinkProtocol.K_NOTE }
            if (single != null) {
                val before = session.chats.errors.value
                check(session.chats.sendPoll(single.id, "never", listOf("a", "b"), multi = false))
                withTimeout(60_000) { session.chats.errors.first { it > before } }
                log("poll outside a group refused")
            } else log("no 1:1 chat on the phone: refused poll skipped")
            session.stop()
        } finally {
            scope.cancel()
            tor.stop()
        }
    }
}
