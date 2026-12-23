import app.kumo.desktop.link.LinkedChats
import app.kumo.desktop.link.PeopleResult
import com.example.tuio.link.LinkProtocol
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The computer's side of the linked session: chat pictures and cards (phone 1.20.2). */
class LinkedChatsTest {
    private fun chats(sent: MutableList<Map<String, String>>) = LinkedChats().apply { sendFrame = { sent += it; true } }

    @Test
    fun `chat list carries photo version and muted, old phones none`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "1", "name" to "Anna", "photo" to "abcDEF123", "muted" to "1"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "2", "name" to "Old phone"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "3", "name" to "Bad", "photo" to "x".repeat(200)))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_END))
        val list = c.chats.value!!
        assertEquals("abcDEF123", list[0].photo)
        assertTrue(list[0].muted)
        assertNull(list[1].photo)
        assertFalse(list[1].muted)
        assertNull("oversized version ignored", list[2].photo)
    }

    @Test
    fun `photo request names the chat, without a message id`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val photo = async { c.fetchPhoto(7) }
        while (sent.isEmpty()) yield()
        val req = sent.single()
        assertEquals(LinkProtocol.T_GET, req["t"])
        assertEquals(LinkProtocol.W_PHOTO, req["what"])
        assertEquals("7", req["chat"])
        assertNull(req["id"])
        val jpeg = byteArrayOf(1, 2, 3)
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA_BEGIN, "req" to req["req"]!!, "size" to "3", "mime" to "image/jpeg"))
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA, "req" to req["req"]!!, "data" to LinkProtocol.b64(jpeg)))
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA_END, "req" to req["req"]!!))
        assertArrayEquals(jpeg, photo.await())
    }

    @Test
    fun `refused or oversized photo gives null`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val refused = async { c.fetchPhoto(1) }
        while (sent.isEmpty()) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_GET, "req" to sent.last()["req"]!!))
        assertNull(refused.await())
        val big = async { c.fetchPhoto(2) }
        while (sent.size < 2) yield()
        val r = sent.last()["req"]!!
        c.onFrame(mapOf("t" to LinkProtocol.T_DATA, "req" to r, "data" to LinkProtocol.b64(ByteArray(LinkProtocol.PHOTO_MAX_BYTES + 1))))
        assertNull(big.await())
        assertEquals("the phone is told to stop", LinkProtocol.T_CANCEL, sent.last()["t"])
    }

    private fun tempFile(size: Int): java.io.File = java.io.File.createTempFile("kumo-put", ".bin").apply {
        deleteOnExit()
        writeBytes(ByteArray(size) { (it % 251).toByte() })
    }

    @Test
    fun `file to the phone - chunks in order, then the phone's ok`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val file = tempFile(LinkProtocol.DATA_CHUNK * 2 + 100)
        val result = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(3, file, "didascalia") }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        val begin = sent.first()
        assertEquals(LinkProtocol.T_PUT, begin["t"])
        assertEquals("3", begin["chat"])
        assertEquals(file.length().toString(), begin["size"])
        assertEquals("didascalia", begin["caption"])
        val data = sent.filter { it["t"] == LinkProtocol.T_PUT_DATA }
        assertEquals(3, data.size)
        val joined = data.map { LinkProtocol.unb64(it["data"]!!) }.reduce { a, b -> a + b }
        assertArrayEquals(file.readBytes(), joined)
        assertTrue(data.all { it["req"] == begin["req"] })
        c.onFrame(mapOf("t" to LinkProtocol.T_PUT_OK, "req" to begin["req"]!!))
        assertTrue(result.await())
        assertTrue("done files leave the list", c.outgoing.value.isEmpty())
    }

    @Test
    fun `file refused by the phone, too big, or the session lost`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val refused = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, tempFile(100), null) }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_PUT, "req" to sent.first()["req"]!!))
        assertFalse(refused.await())
        assertTrue("a failure stays visible", c.outgoing.value.single().failed)
        c.dismiss(c.outgoing.value.single().req)
        assertTrue(c.outgoing.value.isEmpty())

        sent.clear()
        val lost = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, tempFile(100), null) }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        c.onDisconnected()
        assertFalse(lost.await())

        val empty = java.io.File.createTempFile("kumo-empty", ".bin").apply { deleteOnExit() }
        sent.clear()
        assertFalse(c.sendFile(1, empty, null))
        assertTrue("nothing sent for an empty file", sent.isEmpty())
    }

    @Test
    fun `cancel tells the phone and leaves no failure`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        // A slow phone: each frame takes a moment, so the cancel arrives mid-file.
        val c = LinkedChats().apply { sendFrame = { sent += it; Thread.sleep(2); true } }
        val file = tempFile(LinkProtocol.DATA_CHUNK * 200)
        val result = async(kotlinx.coroutines.Dispatchers.IO) { c.sendFile(1, file, null) }
        while (sent.count { it["t"] == LinkProtocol.T_PUT_DATA } < 3) yield()
        c.cancelSend(c.outgoing.value.single().req)
        assertFalse(result.await())
        assertEquals(LinkProtocol.T_CANCEL, sent.last()["t"])
        assertTrue(sent.none { it["t"] == LinkProtocol.T_PUT_END })
        assertTrue(c.outgoing.value.isEmpty())
    }

    @Test
    fun `poll and place requests`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        assertTrue(c.sendPoll(9, " Quando? ", listOf("Lun", " ", "Mar"), multi = true))
        assertEquals(mapOf("t" to LinkProtocol.T_SEND_POLL, "chat" to "9", "q" to "Quando?", "multi" to "1", "o0" to "Lun", "o1" to "Mar"), sent.last())
        assertTrue(c.sendLocation(9, 45.4642, 9.19, "Milano"))
        assertEquals("45.4642", sent.last()["lat"])
        assertEquals("Milano", sent.last()["label"])
    }

    @Test
    fun `card request and answer`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        assertTrue(c.requestInfo(5))
        assertEquals(mapOf("t" to LinkProtocol.T_INFO, "chat" to "5"), sent.single())
        c.onFrame(mapOf("t" to LinkProtocol.T_INFO, "chat" to "5", "name" to "Gruppo", "group" to "1", "members" to "2", "m0n" to "Io", "m0me" to "1", "m1n" to "Anna", "m1a" to "1"))
        val info = c.info.value!!
        assertEquals(5L, info.chat)
        assertTrue(info.flag("group"))
        assertEquals("Anna", info["m1n"])
        assertTrue(info.flag("m1a"))
        c.onFrame(mapOf("t" to LinkProtocol.T_INFO, "name" to "no chat"))
        assertEquals("a card without a chat is ignored", 5L, c.info.value!!.chat)
    }

    // ------------------------------------------------------------ Actions (phone 1.20.4)

    private fun openWith(c: LinkedChats, vararg msgs: Map<String, String>, act: String? = "1") {
        c.open(9)
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to "9"))
        msgs.forEach { c.onFrame(mapOf("t" to LinkProtocol.T_MSG, "chat" to "9") + it) }
        c.onFrame(buildMap { put("t", LinkProtocol.T_MSGS_END); put("chat", "9"); act?.let { put("act", it) } })
    }

    @Test
    fun `messages to approve are placeholders, accepted or rejected from here`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        c.open(9)
        assertEquals("asks for messages to approve too", "1", sent.last { it["t"] == LinkProtocol.T_OPEN }["pend"])
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to "9"))
        // Even if a phone sent content with it, a placeholder keeps none.
        c.onFrame(mapOf("t" to LinkProtocol.T_MSG, "chat" to "9", "id" to "1", "kind" to LinkProtocol.K_PENDING, "text" to "secret", "my" to "👍", "qt" to "q"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSG, "chat" to "9", "id" to "2", "kind" to LinkProtocol.K_PENDING, "pf" to "1", "size" to "2048"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to "9", "act" to "1", "auto" to "0"))
        val m = c.messages.value!!
        assertTrue(m[0].pending && m[0].text.isEmpty() && m[0].my == null && m[0].quote == null)
        assertEquals("a text: no size", -1L, m[0].size)
        assertTrue(m[1].pending)
        assertEquals(2048L, m[1].size)
        assertFalse(c.autoAccept.value)
        assertTrue(c.messageAction(1, LinkProtocol.A_ACCEPT))
        assertEquals(mapOf("t" to LinkProtocol.T_MSG_ACT, "chat" to "9", "id" to "1", "a" to LinkProtocol.A_ACCEPT), sent.last())
        assertTrue(c.chatAction(9, LinkProtocol.A_ACCEPT_ALL))
        assertEquals(LinkProtocol.A_ACCEPT_ALL, sent.last()["a"])
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to "9"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to "9", "auto" to "1"))
        assertTrue(c.autoAccept.value)
    }

    @Test
    fun `messages carry reactions, quotes and polls`() {
        val c = chats(CopyOnWriteArrayList())
        openWith(
            c,
            mapOf("id" to "1", "kind" to "text", "text" to "hi", "my" to "👍", "their" to "❤️"),
            mapOf("id" to "2", "kind" to "text", "text" to "re", "qo" to "1", "qk" to "photo", "qt" to "beach"),
            mapOf("id" to "3", "kind" to "text", "text" to "re", "qm" to "1"),
            mapOf("id" to "4", "kind" to "poll", "text" to "When?", "pm" to "1", "p0" to "Mon", "pn0" to "2", "p1" to "Tue", "pn1" to "x", "pmine" to "1,7"),
            mapOf("id" to "5", "kind" to "text", "text" to "old phone", "my" to "x".repeat(40)),
        )
        val m = c.messages.value!!
        assertEquals("👍", m[0].my)
        assertEquals("❤️", m[0].their)
        assertNull(m[0].quote)
        assertTrue(m[1].quote!!.mine)
        assertEquals("photo", m[1].quote!!.kind)
        assertEquals("beach", m[1].quote!!.text)
        assertTrue(m[2].quote!!.missing)
        val p = m[3].poll!!
        assertTrue(p.multi)
        assertEquals(listOf("Mon", "Tue"), p.options)
        assertEquals(listOf(2, 0), p.votes)
        assertEquals("choices out of range dropped", setOf(1), p.mine)
        assertNull("oversized reaction ignored", m[4].my)
        assertNull(m[4].poll)
        assertTrue(c.canAct.value)
    }

    @Test
    fun `older phones or read-only chats cannot act`() {
        val c = chats(CopyOnWriteArrayList())
        openWith(c, mapOf("id" to "1", "kind" to "text", "text" to "hi"), act = null)
        assertFalse(c.canAct.value)
        openWith(c, mapOf("id" to "1", "kind" to "text", "text" to "hi"), act = "0")
        assertFalse(c.canAct.value)
    }

    @Test
    fun `actions and replies name the chat and the message`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        openWith(c, mapOf("id" to "1", "kind" to "text", "text" to "hi"))
        sent.clear()
        assertTrue(c.sendText(" ok ", replyTo = 1))
        assertEquals(mapOf("t" to LinkProtocol.T_SEND, "chat" to "9", "text" to "ok", "reply" to "1"), sent.last())
        assertTrue(c.sendText("plain"))
        assertNull("no reply field without a reply", sent.last()["reply"])
        c.messageAction(1, LinkProtocol.A_REACT, mapOf("emoji" to "😂"))
        assertEquals(mapOf("t" to LinkProtocol.T_MSG_ACT, "chat" to "9", "id" to "1", "a" to LinkProtocol.A_REACT, "emoji" to "😂"), sent.last())
        c.chatAction(4, LinkProtocol.A_MUTE, mapOf("until" to "123"))
        assertEquals(mapOf("t" to LinkProtocol.T_CHAT_ACT, "chat" to "4", "a" to LinkProtocol.A_MUTE, "until" to "123"), sent.last() - "now")
    }

    @Test
    fun `refused actions are reported apart from refused sends`() = runBlocking {
        val c = chats(CopyOnWriteArrayList())
        val got = async { c.refusals.first() }
        yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_CHAT_ACT, "a" to LinkProtocol.A_PIN))
        val r = got.await()
        assertEquals(LinkProtocol.T_CHAT_ACT, r.what)
        assertEquals(LinkProtocol.A_PIN, r.a)
        assertEquals("not counted as a failed message", 0, c.errors.value)
    }

    @Test
    fun `blocked flag in the chat list`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "1", "name" to "Anna", "blocked" to "1"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "2", "name" to "Bob"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_END))
        assertTrue(c.chats.value!![0].blocked)
        assertFalse(c.chats.value!![1].blocked)
    }

    @Test
    fun `star, forward flag and the pinned message (phone 1_20_5)`() {
        val c = chats(CopyOnWriteArrayList())
        c.open(4)
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to "4"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSG, "chat" to "4", "id" to "1", "kind" to "text", "text" to "a", "star" to "1", "fw" to "1"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSG, "chat" to "4", "id" to "2", "kind" to "text", "text" to "b"))
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to "4", "pin" to "2", "pk" to "text", "pt" to "b"))
        val (a, b) = c.messages.value!!
        assertTrue(a.starred && a.forwardable)
        assertFalse(b.starred || b.forwardable)
        assertEquals(app.kumo.desktop.link.PinnedItem(2, "text", "b"), c.pinned.value)
        // Pinned but outside the messages sent: banner without a jump; none = no banner.
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to "4", "pk" to "photo", "pt" to ""))
        assertEquals(app.kumo.desktop.link.PinnedItem(null, "photo", ""), c.pinned.value)
        c.onFrame(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to "4"))
        assertNull(c.pinned.value)
    }

    @Test
    fun `timed and scheduled texts carry their fields, plain ones none`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        c.open(4)
        assertTrue(c.sendText("a"))
        assertFalse(sent.last().containsKey("exp") || sent.last().containsKey("at"))
        assertTrue(c.sendText("b", expireMs = 60_000))
        assertEquals("60000", sent.last()["exp"])
        assertTrue(c.sendText("c", at = 1_900_000_000_000))
        assertEquals("1900000000000", sent.last()["at"])
        // This computer's clock goes along, so the phone can correct a wrong one.
        val now = sent.last()["now"]!!.toLong()
        assertTrue(kotlin.math.abs(System.currentTimeMillis() - now) < 60_000)
        assertFalse("no clock without a time", sent[0].containsKey("now"))
        assertTrue(c.chatAction(4, LinkProtocol.A_MUTE, mapOf("until" to "5")))
        assertTrue(sent.last().containsKey("now"))
    }

    @Test
    fun `the phone's draft comes with the chat list`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "1", "name" to "Anna", "draft" to "a metà"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "2", "name" to "Bob", "draft" to " "))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_END))
        assertEquals(listOf("a metà", null), c.chats.value!!.map { it.draft })
    }

    @Test
    fun `a voice note goes from memory, with its own name`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val ogg = ByteArray(70_000) { it.toByte() }
        val done = async { c.sendVoice(4, ogg) }
        while (sent.none { it["t"] == LinkProtocol.T_PUT_END }) yield()
        val begin = sent.first { it["t"] == LinkProtocol.T_PUT }
        assertTrue(begin["name"]!!.matches(Regex("Vocale_\\d{8}_\\d{6}\\.ogg")))
        assertEquals("70000", begin["size"])
        assertNull(begin["exp"])
        val data = sent.filter { it["t"] == LinkProtocol.T_PUT_DATA }.flatMap { LinkProtocol.unb64(it["data"]!!).toList() }
        assertArrayEquals(ogg, data.toByteArray())
        c.onFrame(mapOf("t" to LinkProtocol.T_PUT_OK, "req" to begin["req"]!!))
        assertTrue(done.await())
    }

    @Test
    fun `archived chats are marked`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "1", "name" to "Anna", "archived" to "1"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHAT, "id" to "2", "name" to "Bob"))
        c.onFrame(mapOf("t" to LinkProtocol.T_CHATS_END))
        assertEquals(listOf(true, false), c.chats.value!!.map { it.archived })
    }

    @Test
    fun `search and starred messages are asked for and read`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val found = async { c.find(LinkProtocol.W_SEARCH, "ciao") }
        while (sent.none { it["t"] == LinkProtocol.T_FIND }) yield()
        val req = sent.last()
        assertEquals(LinkProtocol.W_SEARCH, req["what"])
        assertEquals("ciao", req["q"])
        c.onFrame(mapOf("t" to LinkProtocol.T_FOUND, "req" to "other", "f0c" to "9", "f0i" to "9"))
        c.onFrame(mapOf(
            "t" to LinkProtocol.T_FOUND, "req" to req["req"]!!,
            "f0c" to "4", "f0i" to "10", "f0a" to "500", "f0o" to "1", "f0k" to "text", "f0t" to "ciao a te",
            "f1c" to "5", "f1i" to "11", "f1s" to "Anna", "f1k" to "photo", "f1t" to "ciao",
            "f2c" to "bad", "f2i" to "12",
        ))
        val list = found.await()!!
        assertEquals(2, list.size)
        assertEquals(app.kumo.desktop.link.FoundItem(4, 10, 500, true, null, "text", "ciao a te"), list[0])
        assertEquals("Anna", list[1].sender)
        // Refused (an old phone, or nothing to search) = null, not an empty list.
        val refused = async { c.find(LinkProtocol.W_STARRED) }
        while (sent.count { it["t"] == LinkProtocol.T_FIND } < 2) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_FIND, "req" to sent.last()["req"]!!))
        assertNull(refused.await())
    }

    @Test
    fun `people requests are answered, refused with a reason, or lost`() = runBlocking {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        val link = async { c.people(LinkProtocol.P_INVITE_LINK, mapOf("name" to "Anna", "mode" to "FAST")) }
        while (sent.none { it["t"] == LinkProtocol.T_PEOPLE }) yield()
        val req = sent.last()
        assertEquals(LinkProtocol.P_INVITE_LINK, req["a"])
        assertEquals("Anna", req["name"])
        c.onFrame(mapOf("t" to LinkProtocol.T_PEOPLE_OK, "req" to req["req"]!!, "link" to "https://x/i#abc", "text" to "Join https://x/i#abc"))
        val r = link.await()
        assertTrue(r.ok)
        assertEquals("https://x/i#abc", r.link)
        val own = async { c.people(LinkProtocol.P_ADD_CONTACT, mapOf("link" to "l", "name" to "n")) }
        while (sent.count { it["t"] == LinkProtocol.T_PEOPLE } < 2) yield()
        c.onFrame(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_PEOPLE, "req" to sent.last()["req"]!!, "reason" to LinkProtocol.R_OWN))
        assertEquals(PeopleResult(false, reason = LinkProtocol.R_OWN), own.await())
        val lost = async { c.people(LinkProtocol.P_NEW_GROUP) }
        while (sent.count { it["t"] == LinkProtocol.T_PEOPLE } < 3) yield()
        c.onDisconnected()
        assertFalse(lost.await().ok)
    }

    @Test
    fun `group invites from the phone`() {
        val c = chats(CopyOnWriteArrayList())
        c.onFrame(mapOf(
            "t" to LinkProtocol.T_GROUP_INVITES,
            "i0i" to "5", "i0f" to "Anna", "i0n" to "Gita", "i0c" to "3",
            "i1i" to "6", "i1f" to "Bob", "i1n" to "Lavoro", "i1c" to "2", "i1a" to "1",
        ))
        assertEquals(
            listOf(app.kumo.desktop.link.GroupInviteItem(5, "Anna", "Gita", 3, false), app.kumo.desktop.link.GroupInviteItem(6, "Bob", "Lavoro", 2, true)),
            c.invites.value,
        )
        c.onFrame(mapOf("t" to LinkProtocol.T_GROUP_INVITES))
        assertTrue(c.invites.value.isEmpty())
    }

    @Test
    fun `message info is asked for and read`() {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val c = chats(sent)
        c.open(4)
        assertTrue(c.requestMsgInfo(9))
        assertEquals(mapOf("t" to LinkProtocol.T_MSG_INFO, "chat" to "4", "id" to "9"), sent.last())
        // Another chat's answer is ignored.
        c.onFrame(mapOf("t" to LinkProtocol.T_MSG_INFO, "chat" to "5", "id" to "9"))
        assertNull(c.msgInfo.value)
        c.onFrame(mapOf(
            "t" to LinkProtocol.T_MSG_INFO, "chat" to "4", "id" to "9", "sent" to "100",
            "m0n" to "Anna", "m0s" to "READ", "m0r" to "300", "m1n" to "Bob", "m1s" to "QUEUED",
            "r0e" to "👍", "r1n" to "Anna", "r1e" to "❤️",
            "h0t" to "first", "h0a" to "50",
        ))
        val info = c.msgInfo.value!!
        assertEquals(100L, info.long("sent"))
        assertEquals(listOf("Anna" to "READ", "Bob" to "QUEUED"), info.members.map { it.name to it.state })
        assertEquals(300L, info.members[0].read)
        assertEquals(listOf(null to "👍", "Anna" to "❤️"), info.reactions.map { it.name to it.emoji })
        assertEquals("first", info.history.single().text)
    }
}
