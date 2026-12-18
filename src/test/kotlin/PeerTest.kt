import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID

/** Desktop account peer protocol: invites, authorization rules and a real Noise session. */
class PeerTest {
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

    private fun account() = Account(Files.createTempDirectory("kumo-peer").toFile().apply { deleteOnExit() })

    /** A phone, as far as the handshake is concerned. */
    private class FakePhone {
        val priv = X25519.generatePrivateKey()
        val keys = KeyPair(X25519.publicFromPrivate(priv), priv)
        val onion: ByteArray = Ed25519Sign.KeyPair.newKeyPair().publicKey
    }

    @Test
    fun `invite round trip and parsing from any text`() {
        val inv = PeerInvite(true, ByteArray(32) { 1 }, ByteArray(8) { 2 }, ByteArray(32) { 3 }, postQuantum = true)
        val text = inv.toText()
        assertTrue(text.startsWith("kumo://i/"))
        assertEquals(99, text.length - "kumo://i/".length)
        for (wrapped in listOf("Ciao! $text grazie", "https://kumo-messenger.netlify.app/i#" + inv.encode(), "tuio://i/" + inv.encode())) {
            val p = assertNotNull(PeerInvite.parse(wrapped)).let { PeerInvite.parse(wrapped)!! }
            assertTrue(p.hidden && p.postQuantum)
            assertArrayEquals(inv.publicKey, p.publicKey); assertArrayEquals(inv.token, p.token); assertArrayEquals(inv.onionKey, p.onionKey)
        }
        // Wrong version or length: refused.
        assertNull(PeerInvite.parse("kumo://i/" + inv.encode().replaceFirst("Ag", "Aw")))
        assertNull(PeerInvite.parse("kumo://i/" + inv.encode().dropLast(4)))
    }

    @Test
    fun `hello never carries direct addresses and sanitizes names`() {
        val j = JSONObject(String(Hello("Desk", ByteArray(32), null, true).encode()))
        assertFalse(j.has("d"))
        val evil = JSONObject().put("n", "Ann‮gnp.exe\n").put("t", PeerWire.b64(ByteArray(9))).toString().toByteArray()
        val h = Hello.decode(evil)
        assertEquals("Anngnp.exe", h.name)
        assertNull(h.token) // wrong length
    }

    @Test
    fun `invite token works once, unknown keys are refused`() {
        val a = account()
        val phone = FakePhone()
        assertNull(a.store.authorizePeer(phone.keys.publicKey, Hello("P", phone.onion, null, true)))
        assertNull(a.store.authorizePeer(phone.keys.publicKey, Hello("P", phone.onion, ByteArray(8), true)))
        val token = a.store.createInviteToken()
        val id = a.store.authorizePeer(phone.keys.publicKey, Hello("P", phone.onion, token, true))
        assertNotNull(id)
        // Same key again: known contact. Another key with the used token: refused.
        assertEquals(id, a.store.authorizePeer(phone.keys.publicKey, Hello("P", phone.onion, null, true)))
        assertNull(a.store.authorizePeer(FakePhone().keys.publicKey, Hello("X", phone.onion, token, true)))
        // Expired token: refused.
        val old = a.store.createInviteToken(validityMs = -1)
        assertNull(a.store.authorizePeer(FakePhone().keys.publicKey, Hello("Y", phone.onion, old, true)))
    }

    @Test
    fun `delete for everyone, tombstones, view once and disappearing texts`() {
        val a = account()
        val phone = FakePhone()
        val id = a.store.authorizePeer(phone.keys.publicKey, Hello("P", phone.onion, a.store.createInviteToken(), true))!!
        val u1 = UUID.randomUUID().toString()
        assertTrue(a.store.incomingText(id, u1, "segreto", null, viewOnce = false))
        assertFalse(a.store.incomingText(id, u1, "segreto", null, viewOnce = false)) // duplicate
        a.store.incomingDelete(id, u1)
        assertFalse(a.store.messages(id).any { "segreto" in it.body })
        // Deleted before arriving: it never shows up.
        val u2 = UUID.randomUUID().toString()
        a.store.incomingDelete(id, u2)
        assertFalse(a.store.incomingText(id, u2, "tardi", null, viewOnce = false))
        // View once: the content is never stored.
        a.store.incomingText(id, UUID.randomUUID().toString(), "foto della password", null, viewOnce = true)
        assertFalse(a.store.messages(id).any { "password" in it.body })
        // Disappearing: countdown from when the chat is seen, then gone.
        a.store.incomingText(id, UUID.randomUUID().toString(), "a tempo", 60_000, viewOnce = false)
        assertNull(a.store.messages(id).first { it.body == "a tempo" }.expiresAt)
        a.store.markSeen(id)
        assertNotNull(a.store.messages(id).first { it.body == "a tempo" }.expiresAt)
        a.db.tx { c -> c.createStatement().use { it.executeUpdate("UPDATE messages SET expires_at = 1 WHERE expires_at IS NOT NULL") } }
        a.store.purgeExpired()
        assertFalse(a.store.messages(id).any { it.body == "a tempo" })
    }

    @Test
    fun `replies, reactions and opt-in read receipts over Noise`() {
        val a = account()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            val invite = PeerInvite(true, a.identity.noise.publicKey, a.store.createInviteToken(), a.identity.onionPublicKey, true)
            val phone = FakePhone()
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val ch = Noise.initiate(s, phone.keys, invite.publicKey, Hello("Phone", phone.onion, invite.token, true).encode(), postQuantum = true).channel
                fun next(type: Byte): JSONObject {
                    while (true) { val f = ch.receive(); if (f.isNotEmpty() && f[0] == type) return PeerWire.json(f) }
                }
                val u1 = UUID.randomUUID().toString()
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", u1).put("body", "prima")))
                next(PeerWire.ACK)
                // A reply to it, and one quoting a bogus id (ignored, not an error).
                val u2 = UUID.randomUUID().toString()
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", u2).put("body", "risposta").put("r", u1)))
                next(PeerWire.ACK)
                val u3 = UUID.randomUUID().toString()
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", u3).put("body", "strana").put("r", "../x")))
                next(PeerWire.ACK)
                val id = a.store.chats().single().contact.id
                val msgs = a.store.messages(id).associateBy { it.uuid }
                assertEquals(u1, msgs[u2]!!.replyTo)
                assertNull(msgs[u3]!!.replyTo)

                // Read receipts are off by default: seeing the chat sends nothing.
                assertFalse(a.store.readReceipts())
                a.store.markSeen(id)
                assertTrue(a.store.pendingReceipts(id).isEmpty())

                // The desktop replies and reacts; the phone receives both.
                a.store.sendText(id, "ok", replyTo = u2)
                a.store.setReaction(msgs[u1]!!.id, "👍")
                a.store.setReaction(msgs[u3]!!.id, "not an emoji from the set") // stored as "removed"
                node.wake(id)
                val sent = next(PeerWire.TEXT)
                assertEquals("ok", sent.getString("body")); assertEquals(u2, sent.getString("r"))
                val reactions = listOf(next(PeerWire.REACTION), next(PeerWire.REACTION)).associate { it.getString("id") to it.getString("e") }
                assertEquals("👍", reactions[u1]); assertEquals("", reactions[u3])
                ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", sent.getString("id"))))

                // The phone reacts to the desktop's message: bidi controls are dropped, ZWJ emoji kept.
                ch.send(PeerWire.frame(PeerWire.REACTION, JSONObject().put("id", sent.getString("id")).put("e", "‮👨‍💻")))
                // Opt in: only messages seen from now on are confirmed.
                a.store.setReadReceipts(true)
                val u4 = UUID.randomUUID().toString()
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", u4).put("body", "letto?")))
                next(PeerWire.ACK)
                a.store.markSeen(id)
                node.wake(id)
                val read = next(PeerWire.READ).getJSONArray("ids")
                assertEquals(listOf(u4), (0 until read.length()).map { read.getString(it) })
                assertEquals("👨‍💻", a.store.messages(id).first { it.uuid == sent.getString("id") }.peerReaction)
                // Removing it, then an over-long reaction: protocol violation, session closed.
                ch.send(PeerWire.frame(PeerWire.REACTION, JSONObject().put("id", sent.getString("id")).put("e", "")))
                ch.send(PeerWire.frame(PeerWire.REACTION, JSONObject().put("id", u1).put("e", "x".repeat(17))))
                assertTrue(runCatching { while (true) ch.receive() }.isFailure)
                assertNull(a.store.messages(id).first { it.uuid == sent.getString("id") }.peerReaction)
                assertNull(a.store.messages(id).first { it.uuid == u1 }.peerReaction)
                assertTrue(a.store.pendingReactions(id).isEmpty())
            }
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
    }

    @Test
    fun `a phone connects with the invite, exchanges texts and acks over Noise`() {
        val a = account()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            val invite = PeerInvite(true, a.identity.noise.publicKey, a.store.createInviteToken(), a.identity.onionPublicKey, true)
            val phone = FakePhone()

            // A stranger without a token gets no answer at all.
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val r = runCatching { Noise.initiate(s, FakePhone().keys, invite.publicKey, Hello("?", phone.onion, null, true).encode(), postQuantum = true) }
                assertTrue(r.exceptionOrNull() is EOFException)
            }

            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val res = Noise.initiate(s, phone.keys, invite.publicKey, Hello("Phone", phone.onion, invite.token, true).encode(), postQuantum = invite.postQuantum)
                assertTrue(res.postQuantum)
                assertEquals("Desk", Hello.decode(res.remotePayload).name)
                val ch = res.channel
                val uuid = UUID.randomUUID().toString()
                ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", uuid).put("body", "ciao computer")))
                // The profile hello ({h}, see ProfileVoiceTest) may come before or after the ack.
                var ack: ByteArray
                do { ack = ch.receive() } while (ack.isNotEmpty() && ack[0] == PeerWire.PROFILE)
                assertEquals(PeerWire.ACK, ack[0])
                assertEquals(uuid, PeerWire.json(ack).getString("id"))
                val contact = a.store.chats().single().contact
                assertEquals("Phone", contact.name)
                assertEquals("ciao computer", a.store.messages(contact.id).single().body)

                // The desktop answers on the same session; the phone acks it.
                a.store.sendText(contact.id, "ciao telefono")
                node.wake(contact.id)
                var text: ByteArray
                do { text = ch.receive() } while (text.isEmpty() || text[0] == PeerWire.PROFILE)
                assertEquals(PeerWire.TEXT, text[0])
                val j = PeerWire.json(text)
                assertEquals("ciao telefono", j.getString("body"))
                ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", j.getString("id"))))
                // Malformed id: the desktop closes the session.
                ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", "../../x")))
                val deadline = System.currentTimeMillis() + 10_000
                while (a.store.messages(contact.id).last().state != "DELIVERED" && System.currentTimeMillis() < deadline) Thread.sleep(50)
                assertEquals("DELIVERED", a.store.messages(contact.id).last().state)
                assertTrue(runCatching { while (true) ch.receive() }.isFailure)
            }
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
    }
}
