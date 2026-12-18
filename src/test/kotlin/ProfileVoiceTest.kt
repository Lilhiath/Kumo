import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.account.OggOpus
import app.kumo.desktop.account.ProfilePhoto
import app.kumo.desktop.account.VoiceDecoder
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerInvite
import app.kumo.desktop.peer.PeerNode
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Step 4f-2: Ogg Opus voice notes (round trip, hostile input) and profile photos (limits, exchange). */
class ProfileVoiceTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private class Account(val dir: File) {
        val vault = SecretVault(dir, MemoryGuard())
        val identity = DesktopIdentity.create(vault, "Desk")
        val db = MessageDb.open(dir, vault)
        val store = PeerStore(db, app.kumo.desktop.account.AttachmentStore(dir))
    }

    private fun account() = Account(Files.createTempDirectory("kumo-profile").toFile().apply { deleteOnExit() })

    /** [seconds] of a 440 Hz tone, encoded as the recorder does. */
    private fun tone(seconds: Double): ByteArray {
        val w = OggOpus.Writer()
        val frame = ShortArray(OggOpus.FRAME)
        var n = 0L
        repeat((seconds * OggOpus.RATE / OggOpus.FRAME).toInt()) {
            for (i in frame.indices) frame[i] = (sin(2 * PI * 440 * n++ / OggOpus.RATE) * 12_000).toInt().toShort()
            w.frame(frame)
        }
        return w.finish()
    }

    @Test
    fun `voice notes recorded here decode back, at a small size`() {
        val ogg = tone(3.0)
        assertTrue(OggOpus.isOgg(ogg))
        assertTrue("size ${ogg.size}", ogg.size in 3_000..20_000) // about 24 kbit/s
        var peak = 0; var rate = 0; var channels = 0
        val seconds = VoiceDecoder.decode(ogg) { f, pcm ->
            rate = f.sampleRate; channels = f.channels
            for (i in 0 until pcm.size - 1 step 2) peak = maxOf(peak, kotlin.math.abs(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()))
            true
        }
        assertEquals(48_000, rate); assertEquals(1, channels)
        assertTrue("seconds $seconds", seconds in 2.9..3.05)
        assertTrue("peak $peak", peak in 6_000..20_000)
    }

    @Test
    fun `hostile Ogg input only ever raises IOException`() {
        val ogg = tone(1.0)
        val rnd = Random(42)
        // Truncations, flipped bytes (the CRC catches most; the rest must still fail cleanly), junk.
        val cases = (1 until ogg.size step 97).map { ogg.copyOf(it) } +
            (0 until 300).map { ogg.copyOf().also { b -> repeat(1 + rnd.nextInt(4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() } } } +
            (0 until 50).map { byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte()) + rnd.nextBytes(rnd.nextInt(2_000)) }
        var ok = 0
        for (c in cases) {
            try { VoiceDecoder.decode(c) { _, _ -> true }; ok++ } catch (_: IOException) { }
        }
        // Clean truncations at a page boundary are valid shorter notes; nothing else may succeed silently
        // with garbage, and nothing may throw anything but IOException.
        assertTrue("decoded $ok of ${cases.size}", ok < cases.size)
        // A second logical stream (concatenated file) is refused.
        assertTrue(runCatching { VoiceDecoder.decode(ogg + tone(0.5)) { _, _ -> true } }.exceptionOrNull() is IOException)
    }

    private fun png(w: Int, h: Int, color: Color = Color(0, 168, 132)): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply { this.color = color; fillRect(0, 0, w, h); this.color = Color.WHITE; fillOval(w / 4, h / 4, w / 2, h / 2); dispose() }
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Test
    fun `profile photos are small re-encoded JPEGs and oversized ones are refused`() {
        val dir = Files.createTempDirectory("kumo-photo").toFile().apply { deleteOnExit() }
        val big = File(dir, "me.png").apply { writeBytes(png(3000, 2000)) }
        val mine = assertNotNull(ProfilePhoto.fromFile(big)).let { ProfilePhoto.fromFile(big)!! }
        assertTrue(mine.size <= PeerWire.MAX_PHOTO_BYTES)
        val img = ProfilePhoto.toImage(mine)!!
        assertEquals(PeerWire.PHOTO_PX, img.width); assertEquals(PeerWire.PHOTO_PX, img.height) // center square
        assertNull(ProfilePhoto.fromFile(File(dir, "x.png").apply { writeBytes(Random.nextBytes(5000)) }))

        // Received: re-encoded (never the same bytes), size and dimensions checked first.
        val received = png(300, 300)
        val kept = ProfilePhoto.fromReceived(received)!!
        assertFalse(kept.contentEquals(received))
        assertNull(ProfilePhoto.fromReceived(ByteArray(PeerWire.MAX_PHOTO_BYTES + 1)))
        assertNull(ProfilePhoto.fromReceived(png(8000, 8)))          // too wide for a profile photo
        assertNull(ProfilePhoto.fromReceived(Random.nextBytes(2000)))
        assertNull(ProfilePhoto.fromReceived(received.copyOf(received.size / 2)))
    }

    @Test
    fun `photos are exchanged with a phone over Noise, only newer and only from real contacts`() {
        val a = account()
        val dir = Files.createTempDirectory("kumo-photo").toFile().apply { deleteOnExit() }
        a.store.setMyPhoto(ProfilePhoto.fromFile(File(dir, "me.png").apply { writeBytes(png(600, 600)) }))
        val (myTs, myJpeg) = a.store.myPhoto()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            val invite = PeerInvite(true, a.identity.noise.publicKey, a.store.createInviteToken(), a.identity.onionPublicKey, true)
            val priv = X25519.generatePrivateKey()
            val keys = KeyPair(X25519.publicFromPrivate(priv), priv)
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val ch = Noise.initiate(s, keys, invite.publicKey, Hello("Phone", Ed25519Sign.KeyPair.newKeyPair().publicKey, invite.token, true).encode(), postQuantum = true).channel
                fun next(type: Byte, cond: (JSONObject) -> Boolean = { true }): JSONObject {
                    while (true) { val f = ch.receive(); if (f.isNotEmpty() && f[0] == type) PeerWire.json(f).takeIf(cond)?.let { return it } }
                }
                fun await(what: String, cond: () -> Boolean) {
                    val end = System.currentTimeMillis() + 10_000
                    while (!cond()) { check(System.currentTimeMillis() < end) { "timeout: $what" }; Thread.sleep(30) }
                }
                // The desktop says which version of mine it has (none).
                assertEquals(0L, next(PeerWire.PROFILE) { it.has("h") }.getLong("h"))
                // I have none of theirs: they send theirs.
                ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("h", 0)))
                val theirs = next(PeerWire.PROFILE) { it.has("t") }
                assertEquals(myTs, theirs.getLong("t"))
                assertTrue(PeerWire.unb64(theirs.getString("p")).contentEquals(myJpeg))

                val id = a.store.chats().single().contact.id
                // My photo arrives; it is kept re-encoded.
                val photo = png(256, 256)
                ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("t", 1_000L).put("p", PeerWire.b64(photo))))
                await("photo") { a.store.peerPhotoTs(id) == 1_000L }
                assertNotNull(a.store.contactPhoto(id)); assertFalse(a.store.contactPhoto(id)!!.contentEquals(photo))
                // An older version, a version from the future, a broken image: no effect / clamped.
                ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("t", 999L).put("p", "")))
                ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("t", 2_000L).put("p", PeerWire.b64(Random.nextBytes(3000)))))
                ch.send(PeerWire.frame(PeerWire.PROFILE, JSONObject().put("t", Long.MAX_VALUE).put("p", "")))
                await("removed") { a.store.peerPhotoTs(id) > 2_000L }
                assertNull(a.store.contactPhoto(id))
                assertTrue(a.store.peerPhotoTs(id) <= System.currentTimeMillis())

                // A new photo of mine reaches the open session by itself.
                a.store.setMyPhoto(null)
                node.wakeAll()
                val removed = next(PeerWire.PROFILE) { it.has("t") }
                assertEquals("", removed.getString("p"))
                assertTrue(removed.getLong("t") > myTs)
            }
            // A group peer (not a real contact) cannot set a photo.
            a.db.tx { c -> c.createStatement().use { it.executeUpdate("UPDATE contacts SET kind = 'GROUP_PEER'") } }
            val id = a.db.tx { c -> c.createStatement().use { it.executeQuery("SELECT id FROM contacts").use { r -> r.next(); r.getLong(1) } } }
            assertFalse(a.store.incomingPhoto(id, System.currentTimeMillis(), ProfilePhoto.fromReceived(png(64, 64))))
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
    }
}
