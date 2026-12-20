import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Local chat organisation on the desktop account: block, archive, pin, mute, rename, star, search. */
class ChatOrganisationTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun store(): PeerStore {
        val dir = TestDirs.create("kumo-org")
        val vault = SecretVault(dir, MemoryGuard())
        return PeerStore(MessageDb.open(dir, vault), AttachmentStore(dir))
    }

    /** A contact that joined with one of my invites. */
    private fun PeerStore.newContact(name: String, key: ByteArray = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }): Pair<Long, ByteArray> {
        val token = createInviteToken()
        val id = authorizePeer(key, Hello(name, ByteArray(32) { 7 }, token, postQuantum = true))!!
        return id to key
    }

    private fun PeerStore.receive(id: Long, text: String) =
        assertTrue(incomingText(id, UUID.randomUUID().toString(), text, null, viewOnce = false))

    @Test
    fun `a blocked contact is refused, hidden and comes back when unblocked`() {
        val s = store()
        val (id, key) = s.newContact("Anna")
        s.setBlocked(id, true)
        assertNull(s.authorizePeer(key, Hello("Anna", null, null, postQuantum = true)))
        assertTrue(s.chats().none { it.contact.id == id })
        assertTrue(s.contactsToReach().none { it.id == id })
        assertEquals(listOf(id), s.blockedContacts().map { it.id })
        s.setBlocked(id, false)
        assertEquals(id, s.authorizePeer(key, Hello("Anna", null, null, postQuantum = true)))
        assertTrue(s.chats().any { it.contact.id == id })
    }

    @Test
    fun `calls can be switched off per contact, call notices land in the chat`() {
        val s = store()
        val (id, _) = s.newContact("Carla")
        assertFalse(s.contact(id)!!.callsOff)
        s.setCallsOff(id, true)
        assertTrue(s.contact(id)!!.callsOff)
        s.setCallsOff(id, false)
        assertFalse(s.contact(id)!!.callsOff)
        // A missed call is an incoming notice (unread, brings an archived chat back); my own isn't.
        s.setArchived(id, true)
        s.addCallNotice(id, "📞 Chiamata persa", missed = true)
        s.addCallNotice(id, "📞 Chiamata · 0:12", missed = false)
        val notices = s.messages(id).filter { it.kind == "NOTICE" }
        assertEquals(listOf(false, true), notices.map { it.outgoing })
        assertTrue(s.chats().any { it.contact.id == id })
        // Never for the Vault or groups.
        val vault = s.chats().firstOrNull { it.contact.isVault }?.contact?.id
        if (vault != null) { s.addCallNotice(vault, "x", missed = true); assertTrue(s.messages(vault).none { it.body == "x" }) }
    }

    @Test
    fun `archived chats leave the list and come back with a new message`() {
        val s = store()
        val (id, _) = s.newContact("Bruno")
        s.setArchived(id, true)
        assertTrue(s.chats().none { it.contact.id == id })
        assertEquals(listOf(id), s.chats(archived = true).map { it.contact.id })
        assertEquals(1, s.archivedCount())
        s.receive(id, "ciao")
        s.onIncoming(id)
        assertTrue(s.chats().any { it.contact.id == id })
        assertEquals(0, s.archivedCount())
    }

    @Test
    fun `at most four pinned chats, pinned first`() {
        val s = store()
        val ids = (1..5).map { s.newContact("C$it").first }
        ids.take(4).forEach { assertTrue(s.setPinned(it, true)) }
        assertFalse(s.setPinned(ids[4], true))
        s.receive(ids[4], "il più recente")
        assertEquals(ids.take(4).toSet(), s.chats().take(4).map { it.contact.id }.toSet())
        assertEquals(ids[4], s.chats().last().contact.id)
    }

    @Test
    fun `mute, local name, notes and verification stay on this computer`() {
        val s = store()
        val (id, _) = s.newContact("Carla")
        s.setMuted(id, Long.MAX_VALUE)
        assertTrue(s.contact(id)!!.muted)
        s.setMuted(id, System.currentTimeMillis() - 1)
        assertFalse(s.contact(id)!!.muted)
        s.rename(id, "  Carla (lavoro)‮ ")
        assertEquals("Carla (lavoro)", s.contact(id)!!.name)
        s.setNotes(id, "compleanno a maggio")
        assertEquals("compleanno a maggio", s.contact(id)!!.notes)
        s.setNotes(id, "   ")
        assertNull(s.contact(id)!!.notes)
        assertFalse(s.contact(id)!!.verified)
        s.setVerified(id, true)
        assertTrue(s.contact(id)!!.verified)
    }

    @Test
    fun `hidden chats leave the list, the search and the stars until shown`() {
        val s = store()
        val (id, _) = s.newContact("Franco")
        s.receive(id, "segreto importante")
        val m = s.search("segreto").single()
        s.setStarred(m.id, true)
        assertTrue(s.setPinned(id, true))
        s.setHidden(id, true)
        assertTrue(s.chats().none { it.contact.id == id })
        assertTrue(s.chats(archived = true).none { it.contact.id == id })
        assertEquals(listOf(id), s.chats(hidden = true).map { it.contact.id })
        assertFalse("hiding unpins", s.contactAny(id)!!.pinned)
        assertTrue(s.search("segreto").isEmpty())
        assertEquals(1, s.search("segreto", includeHidden = true).size)
        assertEquals(1, s.search("segreto", contactId = id).size)
        assertTrue(s.starredMessages().isEmpty())
        assertEquals(1, s.starredMessages(includeHidden = true).size)
        s.unhideAll()
        assertTrue(s.chats().any { it.contact.id == id })
    }

    @Test
    fun `search finds text in the right chat, wildcards are literal, stars are listed`() {
        val s = store()
        val (a, _) = s.newContact("Dario")
        val (b, _) = s.newContact("Elena")
        s.receive(a, "Ci vediamo al Bar Centrale")
        s.receive(b, "bar 100% pieno")
        s.receive(b, "nient'altro")
        assertEquals(2, s.search("bar").size)
        assertEquals(listOf(a), s.search("bar", contactId = a).map { it.contactId })
        assertEquals(1, s.search("100%").size)
        assertEquals(0, s.search("_ar").size)
        assertEquals(0, s.search("b").size) // too short
        val m = s.search("Centrale").single()
        s.setStarred(m.id, true)
        assertEquals(listOf(m.id), s.starredMessages().map { it.id })
        s.setBlocked(a, true)
        assertTrue(s.starredMessages().isEmpty())
        assertTrue(s.search("Centrale").isEmpty())
    }
}
