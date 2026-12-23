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
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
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

    /**
     * Mode A checks that need real data on the phone: this account (the phone's contact) sends a
     * voice note (synthetic tone, never real audio) and 160 texts; then a second identity of this
     * computer links as the phone's screen (paste pair.txt into the phone's debug field), opens the
     * chat (150 + older), plays the voice note as PCM decoded by the phone, and gets a notification.
     */
    private suspend fun linkedMode(
        service: AccountService, tor: TorRuntime, contact: app.kumo.desktop.peer.Contact, dir: File, out: File,
        scope: CoroutineScope, step: (String) -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        val store = service.store
        val w = app.kumo.desktop.account.OggOpus.Writer()
        val frame = ShortArray(app.kumo.desktop.account.OggOpus.FRAME)
        var n = 0L
        repeat(4 * 50) {
            for (i in frame.indices) frame[i] = (kotlin.math.sin(2 * Math.PI * 440 * n++ / 48_000) * 10_000).toInt().toShort()
            w.frame(frame)
        }
        app.kumo.desktop.account.AccountFiles.sendVoice(store, contact.id, w.finish())
        repeat(160) { store.sendText(contact.id, "messaggio ${it + 1}") }
        service.node.wake(contact.id)
        withTimeout(1_200_000) {
            while (store.messages(contact.id).count { it.outgoing && it.state in setOf("DELIVERED", "READ") } < 161) delay(2_000)
        }
        step("voice note + 160 texts delivered to the phone")

        val links = app.kumo.desktop.link.LinkStore(SecretVault(File(dir, "link").apply { mkdirs() }, MemoryGuard()))
        val pairing = app.kumo.desktop.link.Pairing.start(tor, links)
        File(out, "pair.txt").writeText(pairing.qr.encode())
        step("pair.txt written")
        val phone = try { withTimeout(900_000) { pairing.await() } } finally { pairing.close() }
        step("paired with the phone")
        val session = app.kumo.desktop.link.PhoneSession(tor, links, phone)
        session.start(scope)
        try {
            withTimeout(600_000) { session.state.first { it is app.kumo.desktop.link.PhoneState.Connected } }
            step("linked session connected")
            val chats = session.chats
            // The phone hides the preview of unread chats ("New message"): ours is the one with 161 unread.
            fun ours(c: app.kumo.desktop.link.ChatItem) = !c.group && c.unread >= 150
            val chat = withTimeoutOrNull(120_000) { chats.chats.first { l -> l?.any(::ours) == true }!!.first(::ours) }
                ?: error("chat not in the list: ${chats.chats.value?.size} chats, previews=${chats.chats.value?.map { it.text.take(12) }}")
            step("chat found in the phone's list: preview='${chat.text}', unread=${chat.unread}")
            chats.open(chat.id)
            // Messages of a contact added from a remote invite wait for approval on the phone, and
            // the phone never serves those: the chat is empty here until they are accepted there.
            val pending = withTimeout(120_000) { chats.messages.first { it != null }!! }
            step("before approval: ${pending.size} messages served; accept the chat on the phone now")
            check(pending.isEmpty()) { "pending messages served" }
            // Accepting one message serves that one; "Always accept" releases the rest.
            val first = withTimeout(900_000) { chats.messages.first { (it?.size ?: 0) >= com.example.tuio.link.LinkProtocol.MSG_WINDOW }!! }
            step("opened: ${first.size} messages, more=${chats.more.value}")
            check(first.size == com.example.tuio.link.LinkProtocol.MSG_WINDOW && chats.more.value) { "first window" }
            chats.loadMore()
            val all = withTimeout(120_000) { chats.messages.first { it != null && it.size > first.size }!! }
            step("after 'load older': ${all.size} messages, more=${chats.more.value}, oldest text='${all.firstOrNull { it.kind == com.example.tuio.link.LinkProtocol.K_TEXT }?.text}'")
            check(all.any { it.text == "messaggio 1" } && !chats.more.value) { "older messages" }
            val voice = all.first { it.kind == com.example.tuio.link.LinkProtocol.K_VOICE }
            val pcm = withTimeout(300_000) { chats.fetchBytes(voice.id, com.example.tuio.link.LinkProtocol.W_AUDIO, 16 shl 20) }
                ?: error("voice note refused by the phone")
            var peak = 0
            for (i in 0 until pcm.size - 1 step 2) peak = maxOf(peak, kotlin.math.abs(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()))
            val seconds = pcm.size / (2.0 * com.example.tuio.link.LinkProtocol.PCM_RATE)
            step("voice note as PCM from the phone: ${pcm.size} bytes, ${"%.2f".format(seconds)} s, peak=$peak")
            check(seconds in 3.5..4.5 && peak > 3_000) { "voice PCM" }

            chats.open(null)
            // The phone doesn't notify a chat open on its own screen: leave it there, then create notify.go.
            step("chat closed here; leave the chat on the phone, then create notify.go")
            val go = File(out, "notify.go").apply { delete() }
            withTimeout(900_000) { while (!go.exists()) delay(1_000) }
            // Subscribed before the message is sent, so the notification can't be missed.
            val notice = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                withTimeout(600_000) { chats.notices.first { it.chat == chat.id } }
            }
            store.sendText(contact.id, "notifica di prova")
            service.node.wake(contact.id)
            val got = notice.await()
            step("notification from the phone: title='${got.title}' text='${got.text}'")
        } finally {
            session.stop()
        }
    }

    /**
     * Approval from a linked computer (KUMO_INTEROP_APPROVE=1, phone 1.20.5+): this account, a contact
     * the phone added from a remote invite, sends three texts that wait for approval there; a second
     * identity of this computer links as the phone's screen (paste pair.txt into the phone's debug
     * field) and sees them as placeholders without content, accepts the first, rejects the second,
     * then "always accept" releases the third. Texts are checked, never logged.
     */
    private suspend fun approveMode(
        service: AccountService, tor: TorRuntime, contact: app.kumo.desktop.peer.Contact, dir: File, out: File,
        scope: CoroutineScope, step: (String) -> Unit,
    ) {
        val P = com.example.tuio.link.LinkProtocol
        val store = service.store
        val texts = List(3) { "approva ${it + 1} ${System.nanoTime()}" }
        texts.forEach { store.sendText(contact.id, it) }
        service.node.wake(contact.id)
        withTimeout(900_000) {
            while (store.messages(contact.id).count { it.outgoing && it.body in texts && it.state in setOf("DELIVERED", "READ") } < 3) delay(2_000)
        }
        step("3 texts delivered to the phone")
        val links = app.kumo.desktop.link.LinkStore(SecretVault(File(dir, "link").apply { mkdirs() }, MemoryGuard()))
        val pairing = app.kumo.desktop.link.Pairing.start(tor, links)
        File(out, "pair.txt").writeText(pairing.qr.encode())
        step("pair.txt written")
        val phone = try { withTimeout(900_000) { pairing.await() } } finally { pairing.close() }
        step("paired with the phone")
        val session = app.kumo.desktop.link.PhoneSession(tor, links, phone)
        session.start(scope)
        try {
            withTimeout(600_000) { session.state.first { it is app.kumo.desktop.link.PhoneState.Connected } }
            step("linked session connected")
            val chats = session.chats
            fun ours(c: app.kumo.desktop.link.ChatItem) = !c.group && c.unread >= 3
            val chat = withTimeout(120_000) { chats.chats.first { l -> l?.any(::ours) == true }!!.first(::ours) }
            step("chat in the list: unread=${chat.unread}, preview kind=${chat.kind}")
            chats.open(chat.id)
            val pending = withTimeout(120_000) { chats.messages.first { l -> l != null && l.count { it.pending } >= 3 }!! }.filter { it.pending }.takeLast(3)
            check(pending.all { it.text.isEmpty() && it.size == -1L && it.quote == null }) { "placeholders carry content" }
            step("3 placeholders without content, auto=${chats.autoAccept.value}")
            check(chats.messageAction(pending[0].id, P.A_ACCEPT))
            withTimeout(120_000) { chats.messages.first { l -> l?.firstOrNull { it.id == pending[0].id }?.let { !it.pending && it.text == texts[0] } == true } }
            step("first accepted: its text arrived")
            check(chats.messageAction(pending[1].id, P.A_REJECT))
            withTimeout(120_000) { chats.messages.first { l -> l != null && l.none { it.id == pending[1].id } } }
            step("second rejected: gone")
            check(chats.chatAction(chat.id, P.A_ACCEPT_ALL))
            withTimeout(120_000) {
                chats.messages.first { l -> l?.firstOrNull { it.id == pending[2].id }?.let { !it.pending && it.text == texts[2] } == true }
            }
            step("accept-all: third arrived, auto=${chats.autoAccept.value}")
            withTimeout(60_000) { chats.autoAccept.first { it } }
            check(chats.messages.value!!.none { it.pending }) { "still pending" }
        } finally {
            session.stop()
        }
    }

    /**
     * The phone 1.20.6 message actions from a linked computer (KUMO_INTEROP_EXTRA=1): this account sends
     * two texts and a small document; a second identity of this computer links as the phone's screen
     * (paste pair.txt into the phone's debug field), accepts them, then stars, pins, reacts, reads the
     * info, asks the phone to download the document and forwards a text to another chat (deleted
     * there afterwards). Texts are checked, never logged.
     */
    private suspend fun extraMode(
        service: AccountService, tor: TorRuntime, contact: app.kumo.desktop.peer.Contact, dir: File, out: File,
        scope: CoroutineScope, step: (String) -> Unit,
    ) {
        val P = com.example.tuio.link.LinkProtocol
        val store = service.store
        val texts = List(2) { "extra ${it + 1} ${System.nanoTime()}" }
        texts.forEach { store.sendText(contact.id, it) }
        val doc = File(dir, "nota-${System.nanoTime() % 100000}.txt").apply { writeText("prova ".repeat(2000)) }
        app.kumo.desktop.account.AccountFiles.send(store, contact.id, doc)
        service.node.wake(contact.id)
        withTimeout(900_000) {
            while (store.messages(contact.id).count { it.outgoing && it.state in setOf("DELIVERED", "READ") } < 3) delay(2_000)
        }
        step("2 texts + 1 document delivered to the phone")
        val links = app.kumo.desktop.link.LinkStore(SecretVault(File(dir, "link").apply { mkdirs() }, MemoryGuard()))
        val pairing = app.kumo.desktop.link.Pairing.start(tor, links)
        File(out, "pair.txt").writeText(pairing.qr.encode())
        step("pair.txt written")
        val phone = try { withTimeout(900_000) { pairing.await() } } finally { pairing.close() }
        step("paired with the phone")
        val session = app.kumo.desktop.link.PhoneSession(tor, links, phone)
        session.start(scope)
        try {
            val connected = withTimeout(600_000) { session.state.first { it is app.kumo.desktop.link.PhoneState.Connected } } as app.kumo.desktop.link.PhoneState.Connected
            step("linked session connected, caps=${connected.caps}")
            check(P.CAP_EXTRA in connected.caps) { "phone without CAP_EXTRA" }
            val chats = session.chats
            fun ours(c: app.kumo.desktop.link.ChatItem) = !c.group && c.unread >= 3
            val chat = withTimeout(120_000) { chats.chats.first { l -> l?.any(::ours) == true }!!.first(::ours) }
            chats.open(chat.id)
            withTimeout(120_000) { chats.messages.first { l -> l != null && l.count { it.pending } >= 3 } }
            check(chats.chatAction(chat.id, P.A_ACCEPT_ALL))
            suspend fun until(label: String, ok: (List<app.kumo.desktop.link.MsgItem>) -> Boolean) {
                withTimeoutOrNull(120_000) { chats.messages.first { l -> l != null && ok(l) } } ?: error("timeout: $label")
                step(label)
            }
            until("accepted: 2 texts and the document") { l -> l.none { it.pending } && texts.all { t -> l.any { it.text == t } } && l.any { it.kind == P.K_FILE } }
            val first = chats.messages.value!!.first { it.text == texts[0] }
            val second = chats.messages.value!!.first { it.text == texts[1] }
            check(first.forwardable) { "text not forwardable" }

            check(chats.messageAction(first.id, P.A_STAR))
            until("starred") { l -> l.first { it.id == first.id }.starred }
            check(chats.messageAction(first.id, P.A_UNSTAR))
            until("unstarred") { l -> !l.first { it.id == first.id }.starred }

            check(chats.messageAction(first.id, P.A_PIN_MSG))
            withTimeout(120_000) { chats.pinned.first { it?.id == first.id && it.text == texts[0] } }
            step("pinned at the top")
            check(chats.chatAction(chat.id, P.A_UNPIN_MSG))
            withTimeout(120_000) { chats.pinned.first { it == null } }
            step("unpinned")

            check(chats.messageAction(first.id, P.A_REACT, mapOf("emoji" to "👍")))
            until("reacted") { l -> l.first { it.id == first.id }.my == "👍" }
            check(chats.requestMsgInfo(first.id))
            val info = withTimeout(60_000) { chats.msgInfo.first { it?.id == first.id }!! }
            step("info: reactions=${info.reactions.map { (it.name == null) to it.emoji }}")
            check(info.reactions.any { it.name == null && it.emoji == "👍" }) { "my reaction missing in the info" }
            withTimeout(300_000) { while (store.messages(contact.id).none { it.body == texts[0] && it.peerReaction == "👍" }) delay(2_000) }
            step("the reaction reached this account")

            val file = chats.messages.value!!.first { it.kind == P.K_FILE }
            step("document state on the phone: ${file.state}")
            if (file.state == "OFFERED") {
                check(chats.messageAction(file.id, P.A_DOWNLOAD))
                until("download asked: document on the phone") { l -> l.first { it.id == file.id }.media }
            }

            val target = chats.chats.value!!.firstOrNull { it.id != chat.id && !it.group && !it.blocked }
            if (target == null) step("no other chat to forward to: skipped")
            else {
                check(chats.messageAction(second.id, P.A_FORWARD, mapOf("to" to target.id.toString())))
                delay(3_000)
                chats.open(target.id)
                val copy = withTimeout(120_000) { chats.messages.first { l -> l?.any { it.outgoing && it.text == texts[1] } == true }!! }
                    .last { it.outgoing && it.text == texts[1] }
                step("forwarded to another chat")
                check(chats.messageAction(copy.id, P.A_DELETE_ME))
                withTimeout(120_000) { chats.messages.first { l -> l != null && l.none { it.id == copy.id } } }
                step("forwarded copy deleted there")
                chats.open(chat.id)
                withTimeout(120_000) { chats.messages.first { l -> l?.any { it.text == texts[0] } == true } }
            }

            // Send options: a timed text, a scheduled one moved then sent now, a voice note from memory.
            val timed = "a tempo ${System.nanoTime()}"
            check(chats.sendText(timed, expireMs = 5 * 60_000L))
            until("timed text sent from here") { l -> l.any { it.outgoing && it.text == timed && it.expireMs == 5 * 60_000L } }
            withTimeout(300_000) { while (store.messages(contact.id).none { it.body == timed }) delay(2_000) }
            step("timed text reached this account, timer=${store.messages(contact.id).first { it.body == timed }.expireMs}")
            val later = "programmato ${System.nanoTime()}"
            check(chats.sendText(later, at = System.currentTimeMillis() + 3_600_000L))
            until("scheduled on the phone") { l -> l.any { it.text == later && it.state == "SCHEDULED" } }
            val sched = chats.messages.value!!.first { it.text == later }
            val moved = System.currentTimeMillis() + 7_200_000L
            check(chats.messageAction(sched.id, P.A_RESCHEDULE, mapOf("at" to moved.toString())))
            // The phone moves it onto its own clock: equal within the trip's time.
            until("rescheduled") { l -> kotlin.math.abs(l.first { it.id == sched.id }.at - moved) < 60_000 }
            check(store.messages(contact.id).none { it.body == later }) { "scheduled text left early" }
            check(chats.messageAction(sched.id, P.A_SEND_NOW))
            until("sent now") { l -> l.firstOrNull { it.text == later }?.state.let { it != null && it != "SCHEDULED" } }
            withTimeout(300_000) { while (store.messages(contact.id).none { it.body == later }) delay(2_000) }
            step("scheduled text reached this account after send-now")
            val w = app.kumo.desktop.account.OggOpus.Writer()
            val frame = ShortArray(app.kumo.desktop.account.OggOpus.FRAME)
            var n = 0L
            repeat(2 * 50) {
                for (i in frame.indices) frame[i] = (kotlin.math.sin(2 * Math.PI * 440 * n++ / 48_000) * 10_000).toInt().toShort()
                w.frame(frame)
            }
            check(chats.sendVoice(chat.id, w.finish())) { "voice note refused by the phone" }
            until("voice note queued on the phone") { l -> l.any { it.outgoing && it.kind == P.K_VOICE } }
            withTimeout(300_000) { while (store.messages(contact.id).none { !it.outgoing && it.file?.mime?.startsWith("audio/") == true }) delay(2_000) }
            step("voice note reached this account")

            // Chat management: search, starred, archive, contact settings and notes, clear, delete.
            val hits = chats.find(P.W_SEARCH, texts[0].substringAfterLast(' ')) ?: error("search refused")
            check(hits.any { it.chat == chat.id && it.id == first.id }) { "search missed the text" }
            step("search found the text (${hits.size} hits)")
            check(chats.messageAction(second.id, P.A_STAR))
            until("starred again") { l -> l.first { it.id == second.id }.starred }
            val stars = chats.find(P.W_STARRED) ?: error("starred refused")
            check(stars.any { it.id == second.id }) { "starred list without the message" }
            step("starred list has it")
            check(chats.chatAction(chat.id, P.A_ARCHIVE))
            withTimeout(120_000) { chats.chats.first { l -> l?.firstOrNull { it.id == chat.id }?.archived == true } }
            step("archived, still listed")
            check(chats.chatAction(chat.id, P.A_UNARCHIVE))
            withTimeout(120_000) { chats.chats.first { l -> l?.firstOrNull { it.id == chat.id }?.archived == false } }
            step("taken out of the archive")
            suspend fun card(label: String, ok: (app.kumo.desktop.link.ChatInfo) -> Boolean) {
                withTimeoutOrNull(60_000) {
                    while (true) {
                        check(chats.requestInfo(chat.id))
                        val i = withTimeoutOrNull(10_000) { chats.info.first { it?.chat == chat.id && ok(it) } }
                        if (i != null) break
                        delay(1_000)
                    }
                } ?: error("timeout: $label")
                step(label)
            }
            check(chats.chatAction(chat.id, P.A_CALLS_OFF))
            card("calls off") { it.flag("callsOff") }
            check(chats.chatAction(chat.id, P.A_CALLS_ON))
            card("calls on") { !it.flag("callsOff") }
            check(chats.chatAction(chat.id, P.A_AUTO_ON))
            card("auto-accept on") { it.flag("auto") }
            check(chats.chatAction(chat.id, P.A_AUTO_OFF))
            card("auto-accept off") { !it.flag("auto") }
            check(chats.chatAction(chat.id, P.A_NOTES, mapOf("n" to "1", "l0" to "Città", "v0" to "Roma")))
            card("note saved") { it["x0l"] == "Città" && it["x0v"] == "Roma" }
            check(chats.chatAction(chat.id, P.A_NOTES, mapOf("n" to "0")))
            card("notes cleared") { it["x0l"] == null && it["x0v"] == null }
            // People: an invite to send, own and bad invites refused, a group made and managed from
            // here, a group invite received and accepted from here.
            suspend fun <T> poll(label: String, ms: Long = 300_000, get: () -> T?): T =
                (withTimeoutOrNull(ms) { var v = get(); while (v == null) { delay(2_000); v = get() }; v } ?: error("timeout: $label")).also { step(label) }
            suspend fun cardOf(id: Long, label: String, ok: (app.kumo.desktop.link.ChatInfo) -> Boolean): app.kumo.desktop.link.ChatInfo {
                var got: app.kumo.desktop.link.ChatInfo? = null
                withTimeoutOrNull(300_000) {
                    while (got == null) {
                        check(chats.requestInfo(id))
                        got = withTimeoutOrNull(10_000) { chats.info.first { it?.chat == id && ok(it) } }
                        if (got == null) delay(2_000)
                    }
                } ?: error("timeout: $label")
                step(label)
                return got!!
            }
            val inv = chats.people(P.P_INVITE_LINK, mapOf("name" to "InvitoPC", "mode" to "HIDDEN"))
            check(inv.ok && inv.link != null && inv.text?.contains(inv.link!!) == true) { "no invite link" }
            val invited = poll("invite link made, invited chat listed") { chats.chats.value?.firstOrNull { it.name == "InvitoPC" } }
            check(chats.people(P.P_ADD_CONTACT, mapOf("link" to inv.link!!, "name" to "Io")).reason == P.R_OWN) { "own invite accepted" }
            check(chats.people(P.P_ADD_CONTACT, mapOf("link" to "ciao", "name" to "Io")).reason == P.R_BAD) { "bad invite accepted" }
            step("own and bad invites refused")
            check(chats.chatAction(invited.id, P.A_DELETE_CHAT))
            poll("invited chat deleted") { chats.chats.value?.takeIf { l -> l.none { it.id == invited.id } } }

            val made = chats.people(P.P_NEW_GROUP, mapOf("name" to "Gruppo PC", "n" to "1", "c0" to chat.id.toString()))
            check(made.ok && made.chat != null) { "group not created" }
            val group = made.chat!!
            step("group created from here")
            val gInv = poll("this account got the group invite") { service.node.groups.invites().firstOrNull { it.groupName == "Gruppo PC" } }
            service.node.groups.acceptInvite(gInv.id)?.let { service.node.wake(it) }
            val joined = cardOf(group, "this account joined the group") { it["members"] == "2" && it.flag("admin") }
            val other = (0 until 2).first { !joined.flag("m${it}me") }
            val key = joined["m${other}k"]!!
            check(chats.chatAction(group, P.A_GROUP_ADMIN, mapOf("k" to key)))
            cardOf(group, "made admin") { c -> (0 until 2).any { c["m${it}k"] == key && c.flag("m${it}a") } }
            check(chats.chatAction(group, P.A_GROUP_RENAME, mapOf("name" to "Gruppo PC 2")))
            cardOf(group, "renamed") { it["name"] == "Gruppo PC 2" }
            check(chats.chatAction(group, P.A_GROUP_REMOVE, mapOf("k" to key)))
            cardOf(group, "member removed") { it["members"] == "1" }
            check(chats.chatAction(group, P.A_GROUP_LEAVE))
            cardOf(group, "left the group") { it["state"] != null && it["state"] != "ACTIVE" }
            check(chats.chatAction(group, P.A_DELETE_CHAT))
            poll("group chat deleted") { chats.chats.value?.takeIf { l -> l.none { it.id == group } } }

            val mine = service.node.groups.createGroup("Dal PC", listOf(contact.id))
            service.node.wakeAll()
            val got = poll("group invite listed here") { chats.invites.value.firstOrNull { it.group == "Dal PC" && !it.accepted } }
            check(chats.people(P.P_INVITE_ACCEPT, mapOf("id" to got.id.toString())).ok) { "accept refused" }
            poll("the phone joined this account's group") { service.node.groups.group(mine)?.members?.takeIf { it.size == 2 } }
            val theirs = poll("group chat on the phone") { chats.chats.value?.firstOrNull { it.group && it.name == "Dal PC" } }
            check(chats.chatAction(theirs.id, P.A_DELETE_CHAT))
            poll("left and deleted on the phone") { chats.chats.value?.takeIf { l -> l.none { it.id == theirs.id } } }

            // The draft is kept by the phone.
            check(chats.chatAction(chat.id, P.A_DRAFT, mapOf("text" to "bozza dal pc")))
            poll("draft kept on the phone") { chats.chats.value?.firstOrNull { it.id == chat.id && it.draft == "bozza dal pc" } }
            check(chats.chatAction(chat.id, P.A_DRAFT, mapOf("text" to "")))
            poll("draft removed") { chats.chats.value?.firstOrNull { it.id == chat.id && it.draft == null } }

            // Scheduled from here, then this computer goes away: the phone sends it on its own. The
            // time is given with a computer clock 10 minutes behind: the phone corrects it (without
            // the correction it would be in the past and leave at once, never SCHEDULED).
            val alone = "senza pc ${System.nanoTime()}"
            val skew = 10 * 60_000L
            check(chats.sendFrame?.invoke(mapOf(
                "t" to P.T_SEND, "chat" to chat.id.toString(), "text" to alone,
                "at" to (System.currentTimeMillis() - skew + 40_000).toString(), "now" to (System.currentTimeMillis() - skew).toString(),
            )) == true)
            until("scheduled with a wrong computer clock") { l -> l.any { it.text == alone && it.state == "SCHEDULED" } }
            session.stop()
            step("linked session closed (computer off)")
            withTimeout(300_000) { while (store.messages(contact.id).none { it.body == alone }) delay(2_000) }
            step("the phone sent the scheduled text on its own")

            val again = app.kumo.desktop.link.PhoneSession(tor, links, phone)
            again.start(scope)
            try {
                withTimeout(600_000) { again.state.first { it is app.kumo.desktop.link.PhoneState.Connected } }
                step("linked session back")
                val c2 = again.chats
                withTimeout(120_000) { c2.chats.first { l -> l?.any { it.id == chat.id } == true } }
                c2.open(chat.id)
                check(c2.chatAction(chat.id, P.A_CLEAR))
                withTimeoutOrNull(120_000) { c2.messages.first { l -> l != null && l.none { it.text in texts } } } ?: error("timeout: chat cleared")
                step("chat cleared")
                check(c2.chatAction(chat.id, P.A_DELETE_CHAT))
                withTimeout(120_000) { c2.chats.first { l -> l != null && l.none { it.id == chat.id } } }
                step("chat deleted on the phone")
            } finally {
                again.stop()
            }
        } finally {
            session.stop()
        }
    }

    /**
     * Voice calls with the phone, both directions: the computer calls (answer on the phone), then
     * waits for a call from the phone (answered here). Only counters are logged, never audio.
     */
    private suspend fun callMode(service: AccountService, step: (String) -> Unit) {
        val calls = service.calls
        val contact = service.store.chats().first().contact
        suspend fun hold(label: String) {
            repeat(4) {
                delay(5_000)
                val s = calls.state.value
                step("$label: state=${s::class.simpleName} codec=${(s as? app.kumo.desktop.call.CallState.Active)?.codec} in/decoded/peak=${calls.audioStats()}")
                if (s !is app.kumo.desktop.call.CallState.Active) return
            }
        }
        var answered = false
        for (attempt in 1..3) {
            step("computer calls the phone (attempt $attempt): answer on the phone")
            calls.start(contact.id)
            val s = withTimeout(180_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Active || it is app.kumo.desktop.call.CallState.Ended } }
            step("outgoing: $s")
            if (s is app.kumo.desktop.call.CallState.Active) {
                hold("computer->phone")
                calls.hangUp()
                answered = true
                break
            }
            withTimeout(10_000) { calls.state.first { it == app.kumo.desktop.call.CallState.Idle } }
            delay(5_000)
        }
        withTimeout(10_000) { calls.state.first { it == app.kumo.desktop.call.CallState.Idle } }
        step("outgoing answered=$answered; now call the computer from the phone")
        withTimeout(900_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Incoming } }
        step("incoming call from the phone: answering")
        calls.accept()
        withTimeout(30_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Active } }
        hold("phone->computer")
        if (calls.state.value is app.kumo.desktop.call.CallState.Active) calls.hangUp()
        withTimeout(10_000) { calls.state.first { it == app.kumo.desktop.call.CallState.Idle } }
        step("notices: " + service.store.messages(contact.id).filter { it.kind == "NOTICE" }.joinToString { it.body })
    }

    /**
     * Video calls with the phone (KUMO_INTEROP_VIDEO=1), both directions: the computer video-calls
     * (answer with the camera on the phone), then waits for a video call from the phone (answered
     * here with the camera). The computer's camera is the camera program's test pattern, never a
     * real camera. Logged: sizes, rotation and how many pictures arrived, never the pictures.
     */
    private suspend fun videoMode(service: AccountService, step: (String) -> Unit) = kotlinx.coroutines.coroutineScope {
        val calls = service.calls
        val contact = service.store.chats().first().contact
        suspend fun watch(label: String): Int {
            var pictures = 0
            var last: Any? = null
            // 30 s: past the silence watchdog (20 s), which must leave a working call alone.
            repeat(300) { i ->
                delay(100)
                val pic = calls.video.value?.remote?.value
                if (pic != null && pic !== last) { pictures++; last = pic }
                if (i % 50 == 49) step("$label: state=${calls.state.value::class.simpleName} myCamera=${calls.cameraSending.value} " +
                    "theirCamera=${calls.remoteCamera.value} picture=${pic?.width}x${pic?.height} rotation=${pic?.rotation} " +
                    "pictures=$pictures problem=${calls.video.value?.problem?.value}")
                if (calls.state.value !is app.kumo.desktop.call.CallState.Active) return pictures
            }
            return pictures
        }
        step("computer video-calls the phone: answer WITH the camera on the phone")
        calls.start(contact.id, video = true)
        val s = withTimeout(180_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Active || it is app.kumo.desktop.call.CallState.Ended } }
        step("outgoing: $s")
        if (s is app.kumo.desktop.call.CallState.Active) {
            val n = watch("computer->phone")
            step("computer->phone RESULT pictures=$n video=${s.video}")
            calls.hangUp()
        }
        withTimeout(15_000) { calls.state.first { it == app.kumo.desktop.call.CallState.Idle } }
        step("now video-call the computer from the phone")
        val inc = withTimeout(900_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Incoming } } as app.kumo.desktop.call.CallState.Incoming
        step("incoming from the phone: video=${inc.video}, answering with the camera")
        calls.accept(withCamera = true)
        withTimeout(30_000) { calls.state.first { it is app.kumo.desktop.call.CallState.Active } }
        val n = watch("phone->computer")
        step("phone->computer RESULT pictures=$n")
        if (calls.state.value is app.kumo.desktop.call.CallState.Active) calls.hangUp()
        withTimeout(15_000) { calls.state.first { it == app.kumo.desktop.call.CallState.Idle } }
        step("video done")
    }

    @Test
    fun `talks with a real phone`() = runBlocking {
        val out = System.getenv("KUMO_INTEROP_DIR")?.let(::File)
        assumeTrue(out != null)
        out!!.mkdirs()
        val log = File(out, "log.txt").apply { writeText("") }
        fun step(s: String) = log.appendText("${System.currentTimeMillis() / 1000} $s\n")
        val dir = TestDirs.create("kumo-interop")
        val tor = TorRuntime(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vault = SecretVault(dir, MemoryGuard())
            // A synthetic tone instead of the microphone, nothing played: no real audio in tests.
            var phase = 0L
            val media = app.kumo.desktop.call.CallMedia(
                source = { n -> ShortArray(n) { (kotlin.math.sin(2 * Math.PI * 440 * phase++ / 16_000) * 8000).toInt().toShort() } },
                playback = false, tones = false,
                // Video: the camera program's moving test pattern, never the real camera.
                video = if (System.getenv("KUMO_INTEROP_VIDEO") != "1") null else app.kumo.desktop.call.VideoTools(
                    app.kumo.desktop.tor.NativeTools.videoDecoder()!!, app.kumo.desktop.tor.NativeTools.camera(), testPattern = true,
                ),
            )
            val service = AccountService(tor, DesktopIdentity.create(vault, "Computer"), MessageDb.open(dir, vault), app.kumo.desktop.account.AttachmentStore(dir), media)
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
            if (System.getenv("KUMO_INTEROP_EXTRA") == "1") {
                extraMode(service, tor, contact, dir, out, scope, ::step)
            } else if (System.getenv("KUMO_INTEROP_APPROVE") == "1") {
                approveMode(service, tor, contact, dir, out, scope, ::step)
            } else if (System.getenv("KUMO_INTEROP_VIDEO") == "1") {
                videoMode(service, ::step)
            } else if (System.getenv("KUMO_INTEROP_CALL") == "1") {
                callMode(service, ::step)
            } else if (System.getenv("KUMO_INTEROP_LINKED") == "1") {
                linkedMode(service, tor, contact, dir, out, scope, ::step)
            } else if (System.getenv("KUMO_INTEROP_POLL") == "1") {
                // The computer creates a group and a poll: vote on the phone, then send a poll from the phone.
                val groups = service.node.groups
                val groupId = groups.createGroup("Sondaggi", listOf(contact.id))
                service.node.wakeAll()
                step("group created, invite queued")
                withTimeout(900_000) { while ((groups.group(groupId)?.members?.size ?: 0) < 2) delay(1_000) }
                step("phone joined")
                groups.sendPoll(groupId, "Dove ci vediamo?", listOf("Mare", "Montagna", "Lago"), multi = false)
                service.node.wakeAll()
                val mine = store.messages(groupId).last { it.outgoing }
                step("poll sent")
                withTimeout(900_000) { while ((groups.polls(groupId)[mine.id]?.totalVoters ?: 0) == 0) delay(1_000) }
                val v = groups.polls(groupId)[mine.id]!!
                step("phone voted: " + v.poll.options.indices.joinToString { i -> "${v.poll.options[i]}=${v.count(i)}" })
                val theirs = withTimeout(900_000) {
                    while (true) {
                        store.messages(groupId).firstOrNull { !it.outgoing && it.id in groups.polls(groupId) }?.let { return@withTimeout it }
                        delay(1_000)
                    }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                val p = groups.polls(groupId)[theirs.id]!!.poll
                step("poll from the phone: options=${p.options.size} multi=${p.multi}")
                groups.vote(theirs.id, if (p.multi) listOf(0, 1) else listOf(1))
                service.node.wakeAll()
                withTimeout(300_000) { while (groups.outbox(contact.id).isNotEmpty()) delay(1_000) }
                step("my vote sent")
                delay(60_000) // time to look at the phone
            } else if (System.getenv("KUMO_INTEROP_ADMIN") == "1") {
                // The computer creates a group with a (generated) photo; accept the invite on the phone and write in it.
                val groups = service.node.groups
                val groupId = groups.createGroup("Dal computer", listOf(contact.id))
                val img = java.awt.image.BufferedImage(400, 400, java.awt.image.BufferedImage.TYPE_INT_RGB)
                img.createGraphics().apply { color = java.awt.Color(120, 60, 200); fillRect(0, 0, 400, 400); color = java.awt.Color.YELLOW; fillRect(100, 100, 200, 200); dispose() }
                groups.setGroupPhoto(groupId, app.kumo.desktop.account.ProfilePhoto.compact(img))
                service.node.wakeAll()
                step("group created, invite queued")
                withTimeout(900_000) { while ((groups.group(groupId)?.members?.size ?: 0) < 2) delay(1_000) }
                step("phone joined: epoch=${groups.group(groupId)!!.epoch}")
                val first = withTimeout(900_000) {
                    while (true) { store.messages(groupId).firstOrNull { !it.outgoing && it.kind == "TEXT" }?.let { return@withTimeout it }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                step("signed group text from '${first.senderName}'")
                groups.sendText(groupId, "benvenuto nel gruppo del computer", replyTo = first.uuid)
                groups.renameGroup(groupId, "Dal computer (rinominato)")
                service.node.wakeAll()
                withTimeout(600_000) { while (store.messages(groupId).none { it.outgoing && it.state in setOf("DELIVERED", "READ") }) delay(1_000) }
                withTimeout(300_000) { while (groups.outbox(contact.id).isNotEmpty()) delay(1_000) }
                step("reply delivered, rename sent")
                delay(60_000) // time to look at the phone
            } else if (System.getenv("KUMO_INTEROP_4F2") == "1") {
                // Profile photo and a voice note from the computer (a synthetic tone: never real audio).
                val img = java.awt.image.BufferedImage(512, 512, java.awt.image.BufferedImage.TYPE_INT_RGB)
                img.createGraphics().apply {
                    color = java.awt.Color(0, 168, 132); fillRect(0, 0, 512, 512)
                    color = java.awt.Color.WHITE; fillOval(128, 128, 256, 256); dispose()
                }
                val src = File(dir, "avatar.png").also { javax.imageio.ImageIO.write(img, "png", it) }
                store.setMyPhoto(app.kumo.desktop.account.ProfilePhoto.fromFile(src))
                service.node.wakeAll()
                val w = app.kumo.desktop.account.OggOpus.Writer()
                val frame = ShortArray(app.kumo.desktop.account.OggOpus.FRAME)
                var n = 0L
                repeat(4 * 50) {
                    for (i in frame.indices) frame[i] = (kotlin.math.sin(2 * Math.PI * 440 * n++ / 48_000) * 10_000).toInt().toShort()
                    w.frame(frame)
                }
                app.kumo.desktop.account.AccountFiles.sendVoice(store, contact.id, w.finish())
                service.node.wake(contact.id)
                step("photo set, voice note offered")
                withTimeout(900_000) {
                    while (store.messages(contact.id).none { it.outgoing && it.file != null && it.state in setOf("DELIVERED", "READ") }) delay(1_000)
                }
                step("voice note delivered to the phone")
                withTimeout(900_000) { while (store.messages(contact.id).none { it.outgoing && it.file != null && it.state == "READ" }) delay(1_000) }
                step("voice note seen on the phone; waiting for the phone's photo")
                withTimeout(900_000) { while (store.peerPhotoTs(contact.id) == 0L) delay(1_000) }
                step("phone photo received: ${store.contactPhoto(contact.id)?.size} bytes")
            } else if (System.getenv("KUMO_INTEROP_GROUPS") == "1") {
                // Create a group on the phone with this contact and write in it.
                val groups = service.node.groups
                val inv = withTimeout(900_000) {
                    while (true) { groups.invites().firstOrNull()?.let { return@withTimeout it }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                step("group invite received: members=${inv.members}")
                service.node.wake(groups.acceptInvite(inv.id))
                val groupId = withTimeout(600_000) {
                    while (true) { store.chats().firstOrNull { it.contact.isGroup }?.let { return@withTimeout it.contact.id }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                val g = groups.group(groupId)!!
                step("joined: state=${g.state} members=${g.members.size} signKeys=${g.members.count { it.signKey != null }}")
                val first = withTimeout(900_000) {
                    while (true) { store.messages(groupId).firstOrNull { !it.outgoing && it.kind == "TEXT" }?.let { return@withTimeout it }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                step("group text received from '${first.senderName}'")
                groups.setReaction(first.id, "👍")
                groups.sendText(groupId, "ciao dal computer al gruppo", replyTo = first.uuid)
                service.node.wake(groupId)
                withTimeout(600_000) { while (store.messages(groupId).none { it.outgoing && it.state in setOf("DELIVERED", "READ") }) delay(1_000) }
                step("group reply delivered (phone acked)")
                withTimeout(900_000) { while (store.messages(groupId).count { !it.outgoing && it.kind == "TEXT" } < 2) delay(1_000) }
                step("second group text received")
                groups.leave(groupId)
                service.node.wake(groupId)
                withTimeout(300_000) { while (groups.outbox(contact.id).isNotEmpty()) delay(1_000) }
                step("left the group")
            } else if (System.getenv("KUMO_INTEROP_4E") == "1") {
                // Reactions, replies, read receipts (opted in) and a voice note from the phone.
                store.setReadReceipts(true)
                store.sendText(contact.id, "reagisci e rispondi a questo")
                service.node.wake(contact.id)
                val mine = withTimeout(600_000) {
                    while (true) { store.messages(contact.id).firstOrNull { it.outgoing && it.peerReaction != null }?.let { return@withTimeout it }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                step("phone reacted: ${mine.peerReaction}")
                val reply = withTimeout(600_000) {
                    while (true) { store.messages(contact.id).firstOrNull { !it.outgoing && it.replyTo == mine.uuid }?.let { return@withTimeout it }; delay(1_000) }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                step("phone replied quoting our message")
                store.setReaction(reply.id, "❤️")
                store.sendText(contact.id, "risposta dal computer", replyTo = reply.uuid)
                store.markSeen(contact.id)
                service.node.wake(contact.id)
                withTimeout(300_000) { while (store.pendingReactions(contact.id).isNotEmpty() || store.pendingReceipts(contact.id).isNotEmpty()) delay(1_000) }
                step("reaction, reply and read receipt sent")
                val voice = withTimeout(900_000) {
                    while (true) {
                        store.messages(contact.id).firstOrNull { !it.outgoing && it.file?.mime == "audio/mp4" && it.file?.state == "DONE" }?.let { return@withTimeout it }
                        delay(1_000)
                    }
                    @Suppress("UNREACHABLE_CODE") error("")
                }
                val f = voice.file!!
                val bytes = store.files.openInput(f.ref!!, f.key!!).use { it.readBytes() }
                var peak = 0
                var rate = 0
                val seconds = app.kumo.desktop.account.VoiceDecoder.decode(bytes) { fmt, pcm ->
                    rate = fmt.sampleRate
                    for (i in 0 until pcm.size - 1 step 2) peak = maxOf(peak, kotlin.math.abs(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()))
                    true
                }
                step("voice note received: name=${f.name} size=${f.size} seconds=${"%.1f".format(seconds)} rate=$rate peak=$peak")
                File(out, "voice_note.m4a").writeBytes(bytes)
            } else if (System.getenv("KUMO_INTEROP_FILES") == "1") {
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
