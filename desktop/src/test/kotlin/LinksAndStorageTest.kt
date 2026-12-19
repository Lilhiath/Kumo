import app.kumo.desktop.KeyGuard
import app.kumo.desktop.Links
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksAndStorageTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `links are found, trimmed, only http and https`() {
        val found = Links.find("vedi https://example.org/a?b=1, poi www.kumo.app. e javascript:alert(1) o ftp://x.y")
        assertEquals(listOf("https://example.org/a?b=1", "https://www.kumo.app"), found.map { it.second })
        val text = "vedi https://example.org/a?b=1, poi"
        val (range, _) = Links.find(text).single()
        assertEquals("https://example.org/a?b=1", text.substring(range))
        assertEquals("xn--pple-43d.com", Links.host("https://аpple.com/"))
        assertEquals("evil.example", Links.host("https://bank.com@evil.example:8443/x"))
    }

    @Test
    fun `freeing space deletes the files, the messages stay`() {
        val dir = TestDirs.create("kumo-storage")
        val files = AttachmentStore(dir)
        val s = PeerStore(MessageDb.open(dir, SecretVault(dir, MemoryGuard())), files)
        val id = s.authorizePeer(ByteArray(32) { 3 }, Hello("Bea", ByteArray(32) { 7 }, s.createInviteToken(), postQuantum = true))!!
        fun add(name: String, mime: String) {
            val sealed = files.newSealed()
            files.openOutput(sealed).use { it.write(ByteArray(1000)) }
            files.commit(sealed.ref)
            s.sendFile(id, sealed.ref, sealed.key, name, mime, 1000, ByteArray(32))
        }
        add("a.jpg", "image/jpeg"); add("b.pdf", "application/pdf")
        s.messages(id).forEach { s.setState(it.id, "SENT") }
        val u = s.usage()
        assertEquals(1 to 1000L, u.byKind[PeerStore.FileKind.PHOTOS])
        assertEquals(2, u.perChat.single().count)
        assertTrue(files.usedBytes() > 0)
        assertEquals(1 to 1000L, s.deleteAttachments(PeerStore.FileKind.PHOTOS))
        assertEquals(2, s.messages(id).size)
        assertEquals("DELETED", s.messages(id).first { it.file?.name == "a.jpg" }.file!!.state)
        assertEquals("not older than a month", 0, s.deleteAttachments(PeerStore.FileKind.ALL, olderThanMs = 30L * 86_400_000).first)
        assertEquals(1, s.deleteAttachments(PeerStore.FileKind.ALL, contactId = id).first)
        assertEquals(0L, files.usedBytes())
    }
}
