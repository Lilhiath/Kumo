import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AccountFiles
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerNode
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.example.tuio.crypto.SecureChannel
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import javax.imageio.ImageIO

/** Files of the desktop account: encrypted store, transfers with a phone, safe decoding, export. */
class FilesTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private class Account {
        val dir: File = TestDirs.create("kumo-files")
        val vault = SecretVault(dir, MemoryGuard())
        val identity = DesktopIdentity.create(vault, "Desk")
        val db = TestDirs.closeAtExit(MessageDb.open(dir, vault))
        val store = PeerStore(db, AttachmentStore(dir))
    }

    private fun jpeg(w: Int = 640, h: Int = 480): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = java.awt.Color.ORANGE; g.fillRect(0, 0, w / 2, h); g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    @Test
    fun `attachments are encrypted at rest and tampering is detected`() {
        val dir = TestDirs.create("kumo-att")
        val files = AttachmentStore(dir)
        val s = files.newSealed()
        val plain = ("segreto ".repeat(300_000)).toByteArray() // > 1 segment
        files.openOutput(s).use { it.write(plain) }
        files.commit(s.ref)
        val onDisk = File(File(dir, "files"), s.ref)
        assertFalse(String(onDisk.readBytes(), Charsets.ISO_8859_1).contains("segreto"))
        assertArrayEquals(plain, files.openInput(s.ref, s.key).use { it.readAllBytes() })
        // Another key, or one flipped byte: unreadable.
        assertTrue(runCatching { files.openInput(s.ref, ByteArray(32)).use { it.readAllBytes() } }.isFailure)
        val bytes = onDisk.readBytes(); bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte(); onDisk.writeBytes(bytes)
        assertTrue(runCatching { files.openInput(s.ref, s.key).use { it.readAllBytes() } }.isFailure)
        // Refs are never paths.
        assertTrue(runCatching { files.openInput("../../etc", s.key) }.isFailure)
    }

    @Test
    fun `decompression bombs are refused before decoding`() {
        val a = Account()
        // A PNG header announcing 60000 x 60000 pixels (3.6 gigapixels).
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val ihdr = java.nio.ByteBuffer.allocate(13).putInt(60000).putInt(60000).put(8).put(2).put(0).put(0).put(0).array()
            val crc = java.util.zip.CRC32().apply { update("IHDR".toByteArray()); update(ihdr) }.value.toInt()
            write(java.nio.ByteBuffer.allocate(4).putInt(13).array()); write("IHDR".toByteArray()); write(ihdr)
            write(java.nio.ByteBuffer.allocate(4).putInt(crc).array())
        }.toByteArray()
        val f = File(a.dir, "bomb.png").apply { writeBytes(png) }
        val id = a.store.authorizePeer(ByteArray(32) { 7 }, Hello("P", ByteArray(32), a.store.createInviteToken(), true))!!
        AccountFiles.send(a.store, id, f)
        val m = a.store.messages(id).single()
        assertNull(AccountFiles.decodePhoto(a.store, m.file!!, 480))
        // A real photo decodes (pure Java) and is scaled down.
        AccountFiles.send(a.store, id, File(a.dir, "ok.jpg").apply { writeBytes(jpeg()) })
        val img = AccountFiles.decodePhoto(a.store, a.store.messages(id).last().file!!, 320)
        assertNotNull(img); assertEquals(320, img!!.width)
    }

    @Test
    fun `export writes the plaintext and marks it as downloaded from the Internet`() {
        val a = Account()
        val id = a.store.authorizePeer(ByteArray(32) { 9 }, Hello("P", ByteArray(32), a.store.createInviteToken(), true))!!
        val src = File(a.dir, "doc.pdf").apply { writeText("%PDF-1.4 prova") }
        AccountFiles.send(a.store, id, src)
        val target = File(a.dir, "out.pdf")
        AccountFiles.export(a.store, a.store.messages(id).single().file!!, target)
        assertEquals("%PDF-1.4 prova", target.readText())
        assertFalse(File(a.dir, "out.pdf.part").exists())
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertTrue(AccountFiles.readStream(target, "Zone.Identifier")!!.contains("ZoneId=3"))
        }
        assertTrue(AccountFiles.isRisky("fattura.pdf.exe") && !AccountFiles.isRisky("foto.jpg"))
    }

    /** A phone connected over real Noise, driving the desktop node. */
    private class Session(val a: Account) : AutoCloseable {
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket: Socket
        val ch: SecureChannel
        init {
            node.start(scope, server)
            val priv = X25519.generatePrivateKey()
            socket = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 15_000 }
            ch = Noise.initiate(socket, KeyPair(X25519.publicFromPrivate(priv), priv), a.identity.noise.publicKey,
                Hello("Phone", Ed25519Sign.KeyPair.newKeyPair().publicKey, a.store.createInviteToken(), true).encode(), postQuantum = true).channel
        }
        // Profile frames ({h} at the start of every session) are covered by ProfileVoiceTest.
        fun next(): ByteArray { while (true) { val f = ch.receive(); if (f.isNotEmpty() && f[0] != PeerWire.PROFILE) return f } }
        fun offer(uuid: String, name: String, data: ByteArray, sha: ByteArray = sha(data)) = ch.send(PeerWire.frame(PeerWire.FILE_OFFER,
            JSONObject().put("id", uuid).put("name", name).put("mime", "application/x-evil").put("size", data.size).put("sha", PeerWire.b64(sha))))
        fun sendData(uuid: String, name: String, data: ByteArray, sha: ByteArray = sha(data)) {
            ch.send(PeerWire.frame(PeerWire.FILE_HEADER, JSONObject().put("id", uuid).put("name", name).put("size", data.size).put("sha", PeerWire.b64(sha))))
            data.toList().chunked(PeerWire.CHUNK_SIZE).forEach { ch.send(PeerWire.frame(PeerWire.FILE_CHUNK, it.toByteArray())) }
            ch.send(PeerWire.frame(PeerWire.FILE_END))
        }
        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        override fun close() { node.stop(); scope.cancel(); server.close(); socket.close() }
    }

    @Test
    fun `a photo from the phone is requested, verified and stored encrypted`() {
        val a = Account()
        Session(a).use { s ->
            val photo = jpeg()
            val uuid = UUID.randomUUID().toString()
            s.offer(uuid, "../../Windows/foto.jpg", photo)
            // The partial ack and the request leave from different coroutines: either may come first.
            val (ack, req) = listOf(s.next(), s.next()).sortedBy { it[0] }
            assertEquals(PeerWire.ACK, ack[0]); assertEquals(1, PeerWire.json(ack).getInt("p")) // auto-download: partial ack
            assertEquals(PeerWire.FILE_REQUEST, req[0]); assertEquals(uuid, PeerWire.json(req).getString("id"))
            s.sendData(uuid, "foto.jpg", photo)
            val done = s.next()
            assertEquals(PeerWire.ACK, done[0]); assertFalse(PeerWire.json(done).has("p"))
            val m = a.store.messages(a.store.chats().single().contact.id).single()
            val f = m.file!!
            assertFalse(f.name.contains('/') || f.name.startsWith("."))
            assertEquals("image/jpeg", f.mime) // inferred locally, not the sender's
            assertEquals("DONE", f.state)
            assertArrayEquals(photo, a.store.files.openInput(f.ref!!, f.key!!).use { it.readAllBytes() })
            assertNotNull(AccountFiles.decodePhoto(a.store, f, 480))
        }
    }

    @Test
    fun `tampered or unrequested file data is rejected`() {
        val a = Account()
        Session(a).use { s ->
            // Data nobody asked for: read and thrown away, nothing stored.
            val stray = UUID.randomUUID().toString()
            s.sendData(stray, "x.jpg", jpeg())
            // A requested photo whose content does not match the announced hash: FAILED, session closed.
            val photo = jpeg(); val uuid = UUID.randomUUID().toString()
            s.offer(uuid, "foto.jpg", photo)
            s.next(); s.next() // partial ack, request
            // Same size, one byte changed, header claiming the announced hash.
            val other = photo.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
            s.sendData(uuid, "foto.jpg", other, sha = sha(photo))
            assertTrue(runCatching { s.next() }.isFailure)
            val msgs = a.store.messages(a.store.chats().single().contact.id)
            assertEquals(1, msgs.size)
            assertEquals("FAILED", msgs.single().file!!.state)
            assertNull(msgs.single().file!!.ref)
            assertEquals(0, File(a.dir, "files").listFiles()!!.size)
        }
    }

    @Test
    fun `a file sent from the computer reaches the phone intact`() {
        val a = Account()
        Session(a).use { s ->
            val id = a.store.chats().single().contact.id
            val data = ByteArray(150_000) { (it % 251).toByte() }
            AccountFiles.send(a.store, id, File(a.dir, "dati.bin").apply { writeBytes(data) })
            s.node.wake(id)
            val offer = s.next()
            assertEquals(PeerWire.FILE_OFFER, offer[0])
            val meta = PeerWire.json(offer)
            assertEquals("dati.bin", meta.getString("name")); assertEquals(data.size.toLong(), meta.getLong("size"))
            s.ch.send(PeerWire.frame(PeerWire.FILE_REQUEST, JSONObject().put("id", meta.getString("id"))))
            val header = s.next(); assertEquals(PeerWire.FILE_HEADER, header[0])
            val got = ByteArrayOutputStream()
            while (true) {
                val f = s.next()
                if (f[0] == PeerWire.FILE_END) break
                assertEquals(PeerWire.FILE_CHUNK, f[0]); got.write(f, 1, f.size - 1)
            }
            assertArrayEquals(data, got.toByteArray())
            assertArrayEquals(sha(data), PeerWire.unb64(meta.getString("sha")))
            // Someone asking for a file that is not ours in this chat gets nothing.
            s.ch.send(PeerWire.frame(PeerWire.FILE_REQUEST, JSONObject().put("id", UUID.randomUUID().toString())))
            val probe = UUID.randomUUID().toString()
            s.ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", probe).put("body", "ok?")))
            val reply = s.next()
            assertEquals(PeerWire.ACK, reply[0]); assertEquals(probe, PeerWire.json(reply).getString("id"))
        }
    }
}
