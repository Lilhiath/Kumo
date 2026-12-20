import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.net.Geocoder
import app.kumo.desktop.net.TorHttp
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.Locations
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.parsePlainLocation
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

/** Shared locations on the desktop: phone-compatible format, no edits, HTTPS only through Tor. */
class LocationTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private fun store(): PeerStore {
        val dir = TestDirs.create("kumo-loc")
        return PeerStore(MessageDb.open(dir, SecretVault(dir, MemoryGuard())), AttachmentStore(dir))
    }

    private fun PeerStore.newContact(): Long {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        return authorizePeer(key, Hello("Anna", ByteArray(32) { 7 }, createInviteToken(), postQuantum = true))!!
    }

    @Test
    fun `the format is the phone's`() {
        val body = Locations.encode(45.4642035, 9.189982, "Duomo\ndi Milano")!!
        assertEquals("⁣⁡📍 Duomo di Milano\nhttps://www.openstreetmap.org/?mlat=45.46420&mlon=9.18998#map=17/45.46420/9.18998", body)
        val p = Locations.parse(body)!!
        assertEquals(45.4642, p.lat, 1e-9)
        assertEquals("Duomo di Milano", p.label)
        // What older versions show, and what the linked phone sends to the phone tab.
        val plain = Locations.plain(body)
        assertFalse(plain.contains('⁣'))
        assertEquals(p, parsePlainLocation(plain.removePrefix("📍 ")))
        assertNull(Locations.encode(90.0, 0.0, "polo"))
        assertNull(Locations.parse("📍 Roma\nhttps://www.openstreetmap.org/?mlat=41.9&mlon=12.5"))
        assertNull(parsePlainLocation("Roma\nhttps://evil.example/?mlat=41.9&mlon=12.5"))
    }

    @Test
    fun `a location can't be edited, nor a text turned into one`() {
        val s = store()
        val id = s.newContact()
        val loc = Locations.encode(41.9, 12.5, "Roma")!!
        assertTrue(s.sendText(id, loc))
        val mine = s.messages(id).last()
        assertNotNull(Locations.parse(mine.body))
        assertFalse(s.editMyMessage(mine.id, "altro"))
        assertTrue(s.sendText(id, "ciao"))
        assertFalse(s.editMyMessage(s.messages(id).last().id, loc))

        val u1 = UUID.randomUUID().toString()
        assertTrue(s.incomingText(id, u1, loc, null, viewOnce = false))
        s.incomingEdit(id, u1, "spostata")
        assertEquals(loc, s.messages(id).first { it.uuid == u1 }.body)
        val u2 = UUID.randomUUID().toString()
        assertTrue(s.incomingText(id, u2, "testo", null, viewOnce = false))
        s.incomingEdit(id, u2, Locations.encode(10.0, 10.0, "Altrove")!!)
        assertEquals("testo", s.messages(id).first { it.uuid == u2 }.body)
        s.incomingEdit(id, u2, "testo modificato")
        assertEquals("testo modificato", s.messages(id).first { it.uuid == u2 }.body)
    }

    @Test
    fun `nothing leaves without Tor, and only over https`() {
        val http = TorHttp { null }
        assertFalse(http.ready)
        assertTrue(runCatching { runBlocking { http.get("https://tile.openstreetmap.org/0/0/0.png", 1000) } }.isFailure)
        assertTrue(runCatching { runBlocking { TorHttp { 9 }.get("http://example.org/", 1000) } }.isFailure)
    }

    @Test
    fun `the host name goes to Tor unresolved`() {
        val server = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        var atyp = -1
        var host: String? = null
        val t = thread {
            server.accept().use { s ->
                val i = DataInputStream(s.getInputStream()); val o = s.getOutputStream()
                // SOCKS5 greeting: version, methods; answer "no authentication".
                i.readUnsignedByte(); val n = i.readUnsignedByte(); i.readNBytes(n)
                o.write(byteArrayOf(5, 0)); o.flush()
                // CONNECT request: ver, cmd, rsv, atyp, address, port.
                i.readUnsignedByte(); i.readUnsignedByte(); i.readUnsignedByte()
                atyp = i.readUnsignedByte()
                if (atyp == 3) host = String(i.readNBytes(i.readUnsignedByte()), Charsets.US_ASCII)
                // Refused: the test only looks at what was asked.
                o.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
            }
        }
        val http = TorHttp { server.localPort }
        assertTrue(runCatching { runBlocking { http.get("https://nominatim.openstreetmap.org/search?q=x", 1000) } }.isFailure)
        t.join(5000)
        server.close()
        assertEquals("domain name, not an IP resolved here", 3, atyp)
        assertEquals("nominatim.openstreetmap.org", host)
    }

    @Test
    fun `responses are bounded`() {
        fun read(s: String, max: Int = 100) = TorHttp.readResponseKeepAlive(ByteArrayInputStream(s.toByteArray()), max)
        assertEquals("hello" to true, read("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello").let { String(it.first) to it.second })
        assertEquals("hello", String(read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nhel\r\n2\r\nlo\r\n0\r\n\r\n").first))
        assertFalse(read("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok").second)
        assertTrue(runCatching { read("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n") }.isFailure)
        assertTrue(runCatching { read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nFFFF\r\n") }.isFailure)
        assertTrue(runCatching { read("HTTP/1.1 200 OK\r\n\r\n" + "x".repeat(200)) }.isFailure)
        assertTrue(runCatching { read("HTTP/1.1 429 Too Many\r\nContent-Length: 0\r\n\r\n") }.exceptionOrNull() is TorHttp.HttpError)
    }

    /** Real network, only with KUMO_TOR_TEST=1: one tile and one reverse lookup, through Tor. */
    @Test
    fun `a tile and a place name arrive through Tor`() = runBlocking {
        org.junit.Assume.assumeTrue(System.getenv("KUMO_TOR_TEST") == "1")
        val dir = TestDirs.create("kumo-loc-tor")
        val tor = app.kumo.desktop.tor.TorRuntime(dir)
        try {
            tor.start()
            val http = TorHttp { tor.socksPort.takeIf { it > 0 } }
            val deadline = System.currentTimeMillis() + 240_000
            var tile: ByteArray? = null
            while (tile == null && System.currentTimeMillis() < deadline) {
                tile = runCatching { http.KeepAlive("tile.openstreetmap.org").use { it.get("/0/0/0.png", 300 * 1024, "image/png") } }.getOrNull()
                if (tile == null) kotlinx.coroutines.delay(5_000)
            }
            val img = org.jetbrains.skia.Image.makeFromEncoded(tile!!)
            assertEquals(256, img.width)
            val name = Geocoder(http).reverse(45.46420, 9.18998)
            assertTrue(name, name!!.contains("Duomo"))
        } finally {
            tor.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Nominatim results`() {
        val r = Geocoder.parse(JSONObject("""{"lat":"45.4641","lon":"9.1919","name":"","place_rank":30,
            "display_name":"12, Via Roma, Centro, Milano, Lombardia, 20121, Italia"}"""))!!
        assertEquals("Via Roma 12", r.name)
        assertEquals("Centro, Milano", r.detail)
        assertEquals(18.0, r.zoom, 0.0)
        assertNull(Geocoder.parse(JSONObject("""{"lat":"95","lon":"9","display_name":"x"}""")))
    }
}
