import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Timed, scheduled, edited, deleted, pinned, "view once" messages, drafts and the Vault (1:1). */
class MessageFeaturesTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private val s: PeerStore = run {
        val dir = TestDirs.create("kumo-msg")
        PeerStore(MessageDb.open(dir, SecretVault(dir, MemoryGuard())), AttachmentStore(dir))
    }

    private fun contact(): Long {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val id = s.authorizePeer(key, Hello("Anna", ByteArray(32) { 7 }, s.createInviteToken(), postQuantum = true))!!
        s.onHandshake(id, true)
        return id
    }

    private fun mine(id: Long) = s.messages(id).last { it.outgoing }

    @Test
    fun `a timed message starts its countdown on my side when they read it`() {
        val id = contact()
        assertTrue(s.sendText(id, "sparisco", expireMs = 60 * 60_000L))
        val m = mine(id)
        assertEquals(60 * 60_000L, m.expireMs)
        assertNull(m.expiresAt)
        s.setState(m.id, "SENT")
        s.onRead(id, listOf(m.uuid))
        assertNotNull(mine(id).expiresAt)
        // Out of bounds: no timer.
        s.sendText(id, "x", expireMs = 5)
        assertNull(mine(id).expireMs)
    }

    @Test
    fun `scheduled messages wait, then go out dated now`() {
        val id = contact()
        val at = System.currentTimeMillis() + 3_600_000
        s.sendText(id, "dopo", scheduledAt = at)
        assertEquals("SCHEDULED", mine(id).state)
        assertTrue("not sent before its time", s.queued(id).isEmpty())
        assertTrue(s.releaseDueScheduled(at - 1000).isEmpty())
        assertEquals(setOf(id), s.releaseDueScheduled(at + 1000))
        assertEquals("QUEUED", mine(id).state)
        assertNull(mine(id).scheduledAt)
        s.sendText(id, "ora", scheduledAt = at)
        assertTrue(s.sendScheduledNow(s.messages(id).single { it.state == "SCHEDULED" }.id))
        assertEquals(2, s.queued(id).size)
    }

    @Test
    fun `an edit of a queued message replaces it, of a sent one is sent after`() {
        val id = contact()
        s.sendText(id, "primo")
        assertTrue(s.editMyMessage(mine(id).id, "primo corretto"))
        assertEquals("primo corretto", mine(id).body)
        assertFalse(mine(id).edited)
        assertTrue(s.pendingEdits(id).isEmpty())
        s.setState(mine(id).id, "SENT")
        assertTrue(s.editMyMessage(mine(id).id, "secondo"))
        assertTrue(mine(id).edited)
        val e = s.pendingEdits(id).single()
        assertEquals("secondo", e.text)
        assertTrue("reached for the edit", s.contactsToReach().any { it.id == id })
        s.markEditSent(e)
        assertTrue(s.pendingEdits(id).isEmpty())
    }

    @Test
    fun `delete for everyone tells the contact, a queued one simply goes`() {
        val id = contact()
        s.sendText(id, "mai partito")
        assertTrue(s.deleteForEveryone(mine(id).id))
        assertTrue(s.messages(id).isEmpty())
        assertTrue(s.outboxFor(id).isEmpty())
        s.sendText(id, "partito")
        val m = mine(id)
        s.setState(m.id, "DELIVERED")
        assertTrue(s.deleteForEveryone(m.id))
        assertEquals("NOTICE", s.messages(id).single().kind)
        val (type, payload) = s.outboxFor(id).single()
        assertEquals(PeerWire.DELETE, type)
        assertTrue(payload.contains(m.uuid))
        // A received message deleted for me can't come back as a duplicate.
        val uuid = UUID.randomUUID().toString()
        s.incomingText(id, uuid, "ciao", null, viewOnce = false)
        s.deleteForMe(s.messages(id).last().id)
        assertFalse(s.incomingText(id, uuid, "ciao", null, viewOnce = false))
    }

    @Test
    fun `pinned message goes both ways, only messages of the chat`() {
        val id = contact()
        s.sendText(id, "importante")
        val m = mine(id)
        s.setPinnedMessage(id, m.uuid)
        assertEquals(m.uuid, s.contact(id)!!.pinnedMsg)
        assertEquals(m.uuid, s.pendingPin(id))
        s.markPinSent(id, m.uuid)
        assertNull(s.pendingPin(id))
        s.incomingPin(id, UUID.randomUUID().toString())
        assertEquals("unknown message ignored", m.uuid, s.contact(id)!!.pinnedMsg)
        s.incomingPin(id, null)
        assertNull(s.contact(id)!!.pinnedMsg)
    }

    @Test
    fun `view once photos and videos are kept until opened, other files only as a notice`() {
        val id = contact()
        val sha = ByteArray(32)
        assertEquals(false, s.incomingFileOffer(id, UUID.randomUUID().toString(), "a.jpg", "image/jpeg", 10, sha, null, null, viewOnce = true, auto = false))
        val photo = s.messages(id).last()
        assertEquals(1, photo.viewOnce)
        s.incomingFileOffer(id, UUID.randomUUID().toString(), "v.mp4", "video/mp4", 10, sha, null, null, viewOnce = true, auto = false)
        assertEquals(1, s.messages(id).last().viewOnce)
        s.incomingFileOffer(id, UUID.randomUUID().toString(), "v.webm", "video/webm", 10, sha, null, null, viewOnce = true, auto = false)
        assertEquals("NOTICE", s.messages(id).last().kind)
        s.setReadReceipts(true)
        s.markViewOnceOpened(photo.id)
        assertEquals(2, s.messages(id).first().viewOnce)
        assertEquals(PeerWire.VIEW_ONCE_OPENED, s.outboxFor(id).single().first)
        assertTrue("never in search", s.search("a.jpg").isEmpty())
    }

    @Test
    fun `the Vault is never reached nor listed, its notes are just saved`() {
        val v = s.vaultId()
        assertEquals(v, s.vaultId())
        s.sendText(v, "nota privata", expireMs = 60_000, scheduledAt = System.currentTimeMillis() + 60_000)
        val m = s.messages(v).single()
        assertEquals("SAVED", m.state)
        assertNull(m.expireMs); assertNull(m.scheduledAt)
        assertTrue(s.queued(v).isEmpty())
        assertTrue(s.contactsToReach().none { it.id == v })
        assertTrue(s.chats().none { it.contact.id == v })
        assertNotNull(s.vaultChat())
        assertTrue(s.editMyMessage(m.id, "nota cambiata"))
        assertFalse(s.messages(v).single().edited)
        s.setPinnedMessage(v, m.uuid)
        assertNull("nothing to send", s.pendingPin(v))
    }

    @Test
    fun `drafts are kept and cleared when sent`() {
        val id = contact()
        s.saveDraft(id, "sto scrivendo")
        assertEquals("sto scrivendo", s.contact(id)!!.draft)
        s.sendText(id, "sto scrivendo")
        assertNull(s.contact(id)!!.draft)
    }
}
