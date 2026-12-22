package com.example.tuio

import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.example.tuio.link.LinkProtocol
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/** Linking a computer: QR format, message codec and the pairing handshake (phone ↔ computer). */
class LinkProtocolTest {

    private fun keyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

    @Test
    fun `QR round trip and rejection of foreign or damaged codes`() {
        val qr = LinkProtocol.Qr(random(32), random(32), random(LinkProtocol.SECRET_LEN))
        val text = qr.encode()
        // A link the phone's camera opens in Kumo; the data after '#' never reaches the website.
        assertTrue(text.startsWith("https://kumo-messenger.netlify.app/l#"))
        val payload = text.substringAfter('#')
        // Every format: the new link, kumo://l/ (web page button), the old prefix (desktop 0.1.0-0.1.4).
        for (form in listOf(text, " $text ", "kumo://l/$payload", LinkProtocol.QR_PREFIX + payload, "https://kumo-messenger.netlify.app/l.html#$payload")) {
            val back = LinkProtocol.Qr.parse(form)!!
            assertArrayEquals(qr.deviceKey, back.deviceKey)
            assertArrayEquals(qr.onionKey, back.onionKey)
            assertArrayEquals(qr.secret, back.secret)
        }
        assertNull(LinkProtocol.Qr.parse("https://evil.example/l#$payload"))
        assertNull(LinkProtocol.Qr.parse("https://kumo-messenger.netlify.app/i#$payload"))
        assertNull(LinkProtocol.Qr.parse("$text&x=1"))
        assertNull(LinkProtocol.Qr.parse("https://kumo.app/i/abc"))
        assertNull(LinkProtocol.Qr.parse(text.dropLast(4)))
        assertNull(LinkProtocol.Qr.parse(LinkProtocol.QR_PREFIX + "!!!"))
    }

    @Test
    fun `field codec keeps unicode and rejects truncated input`() {
        val fields = mapOf("t" to "pair", "name" to "Ivan's PC 💻", "empty" to "")
        val bytes = LinkProtocol.encode(fields)
        assertEquals(fields, LinkProtocol.decode(bytes))
        assertEquals(emptyMap<String, String>(), LinkProtocol.decode(bytes.copyOf(bytes.size - 1)))
    }

    @Test
    fun `a full data chunk fits in one encrypted frame`() {
        val chunk = random(LinkProtocol.DATA_CHUNK)
        val frame = LinkProtocol.encode(mapOf(
            "t" to LinkProtocol.T_DATA, "req" to "r" + "9".repeat(31), "data" to LinkProtocol.b64(chunk),
        ))
        assertTrue(frame.size <= Noise.MAX_MESSAGE - 16)
        assertArrayEquals(chunk, LinkProtocol.unb64(LinkProtocol.decode(frame).getValue("data")))
    }

    @Test
    fun `secret check`() {
        val s = random(16)
        assertTrue(LinkProtocol.secretMatches(s, LinkProtocol.b64(s)))
        assertFalse(LinkProtocol.secretMatches(s, LinkProtocol.b64(random(16))))
        assertFalse(LinkProtocol.secretMatches(s, null))
        assertFalse(LinkProtocol.secretMatches(s, "not base64 !"))
    }

    /** The computer side of the pairing, as in the desktop app. */
    private suspend fun computer(server: Socket, device: KeyPair, secret: ByteArray) =
        Noise.respond(server, device) { _, payload ->
            val f = LinkProtocol.decode(payload)
            if (f["t"] == LinkProtocol.T_PAIR && LinkProtocol.secretMatches(secret, f["secret"])) {
                LinkProtocol.encode(mapOf("t" to LinkProtocol.T_PAIRED, "name" to "PC", "platform" to "Windows"))
            } else null
        }

    private fun pairHello(secret: ByteArray, onion: ByteArray) = LinkProtocol.encode(
        mapOf("t" to LinkProtocol.T_PAIR, "secret" to LinkProtocol.b64(secret), "name" to "Ivan", "onion" to LinkProtocol.b64(onion))
    )

    @Test
    fun `pairing - computer learns the phone, phone learns the computer`() = withSockets { client, server ->
        val phone = keyPair()
        val device = keyPair()
        val secret = random(16)
        val onion = random(32)
        coroutineScope {
            val pc = async(Dispatchers.IO) { computer(server, device, secret) }
            val r = Noise.initiate(client, phone, device.publicKey, pairHello(secret, onion), postQuantum = true)
            val reply = LinkProtocol.decode(r.remotePayload)
            assertEquals(LinkProtocol.T_PAIRED, reply["t"])
            assertEquals("PC", reply["name"])
            r.channel.send(LinkProtocol.encode(mapOf("t" to LinkProtocol.T_PAIR_OK)))
            val pcSide = pc.await()!!
            assertTrue(pcSide.postQuantum)
            assertArrayEquals(phone.publicKey, pcSide.remoteStatic)
            val hello = LinkProtocol.decode(pcSide.remotePayload)
            assertArrayEquals(onion, LinkProtocol.unb64(hello.getValue("onion")))
            assertEquals(LinkProtocol.T_PAIR_OK, LinkProtocol.decode(pcSide.channel.receive())["t"])
        }
    }

    @Test
    fun `pairing - wrong secret is refused`() = withSockets { client, server ->
        val phone = keyPair()
        val device = keyPair()
        coroutineScope {
            // Refused: the computer closes without answering (as the desktop app does).
            val pc = async(Dispatchers.IO) { computer(server, device, random(16)).also { if (it == null) server.close() } }
            try {
                Noise.initiate(client, phone, device.publicKey, pairHello(random(16), random(32)), postQuantum = true)
                fail("the computer must not answer")
            } catch (_: IOException) {
            }
            assertNull(pc.await())
        }
    }

    @Test
    fun `pairing - a phone dialing an impostor computer fails`() = withSockets { client, server ->
        val phone = keyPair()
        val secret = random(16)
        coroutineScope {
            // The QR said device key A, but whoever answers has key B (even knowing the secret).
            val pc = async(Dispatchers.IO) { runCatching { computer(server, keyPair(), secret) }.also { server.close() } }
            try {
                Noise.initiate(client, phone, keyPair().publicKey, pairHello(secret, random(32)), postQuantum = true)
                fail("handshake with the wrong computer must fail")
            } catch (_: Exception) {
            }
            client.close()
            assertTrue(pc.await().isFailure)
        }
    }

    private fun withSockets(block: suspend (client: Socket, server: Socket) -> Unit) = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { ss ->
            val accepted = async(Dispatchers.IO) { ss.accept() }
            val client = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
            val server = accepted.await()
            client.soTimeout = 10_000; server.soTimeout = 10_000
            try {
                block(client, server)
            } finally {
                client.close(); server.close()
            }
        }
    }
}
