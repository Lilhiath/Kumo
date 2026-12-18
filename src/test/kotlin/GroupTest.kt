import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.peer.GroupInfo
import app.kumo.desktop.peer.GroupStore
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerInvite
import app.kumo.desktop.peer.PeerNode
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Noise
import com.example.tuio.data.Mentions
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID

/** Groups as a member: invite rules, member list trust, signed chain, tree relays, leaving. */
class GroupTest {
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
        val groups = GroupStore(db, store, identity)
    }

    private fun account() = Account(Files.createTempDirectory("kumo-group").toFile().apply { deleteOnExit() })

    /** A phone member: Noise key, onion key and its separate group signing key. */
    private class FakePhone(val name: String) {
        val priv = X25519.generatePrivateKey()
        val keys = KeyPair(X25519.publicFromPrivate(priv), priv)
        val onion: ByteArray = Ed25519Sign.KeyPair.newKeyPair().publicKey
        val signing: Ed25519Sign.KeyPair = Ed25519Sign.KeyPair.newKeyPair()
        val key: ByteArray get() = keys.publicKey

        fun member(admin: Boolean, signed: Boolean = true) = JSONObject().put("k", PeerWire.b64(key)).put("o", PeerWire.b64(onion))
            .put("n", name).put("a", admin).put("t", System.currentTimeMillis())
            .apply { if (signed) put("sk", PeerWire.b64(signing.publicKey)) }

        /** A text as the phone writes it (GroupManager: a, lc, ts, p, s). */
        fun text(gid: ByteArray, body: String, lamport: Long, prev: List<String> = emptyList(), uuid: String = UUID.randomUUID().toString(),
                 signer: Ed25519Sign.KeyPair = signing): JSONObject {
            val ts = System.currentTimeMillis()
            val sig = Ed25519Sign(signer.privateKey).sign(
                GroupStore.signedBytes(gid, uuid, key, lamport, ts, prev, "TEXT", body, "", 0, null, null, ""))
            return JSONObject().put("id", uuid).put("body", body).put("g", PeerWire.b64(gid))
                .put("a", PeerWire.b64(key)).put("lc", lamport).put("ts", ts).put("p", JSONArray(prev)).put("s", PeerWire.b64(sig))
        }
    }

    private fun Account.me(admin: Boolean = false) = JSONObject().put("k", PeerWire.b64(identity.noise.publicKey))
        .put("o", PeerWire.b64(identity.onionPublicKey)).put("n", "Desk").put("a", admin).put("t", System.currentTimeMillis())
        .put("sk", PeerWire.b64(identity.groupSigningPublicKey()))

    private fun roster(gid: ByteArray, epoch: Long, from: FakePhone, vararg members: JSONObject, name: String = "Gita") =
        JSONObject().put("g", PeerWire.b64(gid)).put("e", epoch).put("n", name).put("s", PeerWire.b64(from.key)).put("m", JSONArray(members.toList()))

    private fun Account.contact(f: FakePhone) = store.authorizePeer(f.key, Hello(f.name, f.onion, store.createInviteToken(), true))!!

    private fun Account.idOf(key: ByteArray): Long = db.tx { c ->
        c.prepareStatement("SELECT id FROM contacts WHERE noise_key = ?").use { it.setBytes(1, key); it.executeQuery().use { r -> r.next(); r.getLong(1) } }
    }

    private fun Account.groupId(): Long? = db.tx { c ->
        c.createStatement().use { it.executeQuery("SELECT contact_id FROM chat_groups").use { r -> if (r.next()) r.getLong(1) else null } }
    }

    private fun send(text: JSONObject) = text.getString("id") to text

    @Test
    fun `member list is trusted only from the inviter after accepting, then from admins with a newer epoch`() {
        val a = account()
        val p = FakePhone("P"); val r = FakePhone("R"); val q = FakePhone("Q")
        val pId = a.contact(p); val rId = a.contact(r)
        val gid = ByteArray(GroupStore.GID_LEN) { 7 }

        // A list nobody asked for: ignored.
        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), a.me()))
        assertNull(a.groupId())

        assertTrue(a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita‮").put("c", 3)))
        assertFalse(a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 3))) // same again
        val inv = a.groups.invites().single()
        assertEquals("Gita", inv.groupName) // bidi control dropped
        // Accepting sends my keys, including the group signing key, to the inviter only.
        assertEquals(pId, a.groups.acceptInvite(inv.id))
        val join = a.groups.outbox(pId).single { it.type == PeerWire.GROUP_JOIN }
        val jj = JSONObject(join.payload)
        assertEquals(PeerWire.b64(a.identity.noise.publicKey), jj.getString("k"))
        assertEquals(PeerWire.b64(a.identity.groupSigningPublicKey()), jj.getString("sk"))
        assertTrue(a.groups.outbox(rId).isEmpty())

        // Another contact (not the inviter, not an admin) cannot hand me a list.
        a.groups.onRoster(rId, r.key, roster(gid, 1, r, r.member(true), a.me()))
        assertNull(a.groupId())

        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), q.member(false), a.me()))
        val groupId = assertNotNull(a.groupId()).let { a.groupId()!! }
        val g = a.groups.group(groupId)!!
        assertEquals(GroupInfo.ACTIVE, g.state); assertEquals(3, g.members.size); assertFalse(g.iAmAdmin)
        assertTrue(a.groups.invites().isEmpty())
        // Q is not my contact: a hidden group peer, not a chat.
        assertFalse(a.store.chats().any { it.contact.name == "Q" })
        assertTrue(a.store.chats().any { it.contact.id == groupId && it.contact.isGroup })

        // Non-admin with a newer epoch, admin with the same epoch: both ignored.
        a.groups.onRoster(rId, r.key, roster(gid, 5, r, r.member(true), a.me()))
        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), a.me(), name = "Altro"))
        assertEquals(3, a.groups.group(groupId)!!.members.size)
        // The admin adds R with a newer epoch: accepted, with a notice.
        a.groups.onRoster(pId, p.key, roster(gid, 2, p, p.member(true), q.member(false), r.member(false), a.me()))
        assertEquals(4, a.groups.group(groupId)!!.members.size)
        assertTrue(a.store.messages(groupId).any { it.kind == "NOTICE" && "R" in it.body })
        // Removed by the admin: the group stays, read only.
        a.groups.onRoster(pId, p.key, roster(gid, 3, p, p.member(true), q.member(false)))
        assertEquals(GroupInfo.REMOVED, a.groups.group(groupId)!!.state)
        assertFalse(a.groups.sendText(groupId, "ci sono?"))
    }

    @Test
    fun `signed chain - relayed messages need a valid signature, mine verify with the phone's format`() {
        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q"); val r = FakePhone("R")
        val pId = a.contact(p); val rId = a.contact(r)
        val gid = ByteArray(GroupStore.GID_LEN) { 9 }
        a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 3))
        a.groups.acceptInvite(a.groups.invites().single().id)
        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), q.member(false), a.me()))
        val groupId = a.groupId()!!

        // Written by Q, passed on by P, signed by Q: accepted, shown with Q's name.
        val (u1, t1) = send(q.text(gid, "ciao da Q", 1))
        assertNotNull(a.groups.incomingText(pId, p.key, gid, u1, "ciao da Q", null, t1))
        assertEquals("Q", a.store.messages(groupId).single { it.uuid == u1 }.senderName)
        // Duplicate: ignored.
        assertNull(a.groups.incomingText(pId, p.key, gid, u1, "ciao da Q", null, t1))
        // Forged by P in Q's name (P's signing key): dropped.
        val (u2, t2) = send(q.text(gid, "sono Q, davvero", 2, signer = p.signing))
        assertNull(a.groups.incomingText(pId, p.key, gid, u2, "sono Q, davvero", null, t2))
        // Body changed after signing: dropped.
        val (u3, t3) = send(q.text(gid, "originale", 2))
        assertNull(a.groups.incomingText(pId, p.key, gid, u3, "modificato", null, t3.put("body", "modificato")))
        // Relayed without a signature: dropped.
        val u4 = UUID.randomUUID().toString()
        assertNull(a.groups.incomingText(pId, p.key, gid, u4, "senza firma", null,
            JSONObject().put("id", u4).put("g", PeerWire.b64(gid)).put("a", PeerWire.b64(q.key))))
        // From the author directly, unsigned (older phones): accepted, but never passed on.
        val u5 = UUID.randomUUID().toString()
        assertNotNull(a.groups.incomingText(pId, p.key, gid, u5, "vecchio telefono", null, JSONObject().put("id", u5).put("g", PeerWire.b64(gid))))
        // Not a member: nothing.
        val (u6, t6) = send(r.text(gid, "intruso", 1))
        assertNull(a.groups.incomingText(rId, r.key, gid, u6, "intruso", null, t6))
        // A message claiming to be mine: nothing.
        val u7 = UUID.randomUUID().toString()
        assertNull(a.groups.incomingText(pId, p.key, gid, u7, "falso", null,
            JSONObject().put("id", u7).put("g", PeerWire.b64(gid)).put("a", PeerWire.b64(a.identity.noise.publicKey))))
        assertFalse(a.store.messages(groupId).any { it.body in setOf("sono Q, davvero", "modificato", "senza firma", "intruso", "falso") })

        // Mine: mentions tokenized, signed with the group key over the phone's exact bytes, to every member.
        assertTrue(a.groups.sendText(groupId, "ciao @Q come va"))
        val mine = a.store.messages(groupId).last { it.outgoing }
        assertTrue(mine.body.contains(Mentions.id(q.key)))
        val qId = a.idOf(q.key)
        assertTrue(mine.id in a.groups.queuedDeliveries(pId) && mine.id in a.groups.queuedDeliveries(qId))
        val (type, f) = a.groups.frameFor(mine.id, q.key)!!
        assertEquals(PeerWire.TEXT, type)
        assertEquals(PeerWire.b64(a.identity.noise.publicKey), f.getString("a"))
        val prev = f.getJSONArray("p").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        Ed25519Verify(a.identity.groupSigningPublicKey()).verify(PeerWire.unb64(f.getString("s")), GroupStore.signedBytes(
            gid, f.getString("id"), a.identity.noise.publicKey, f.getLong("lc"), f.getLong("ts"), prev, "TEXT", f.getString("body"), "", 0, null, null, ""))
        assertTrue(f.getLong("lc") > 1)
        assertTrue(prev.isNotEmpty())
    }

    @Test
    fun `tree branch is passed on only when it comes from the author, leaving stops everything`() {
        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q")
        val pId = a.contact(p)
        val gid = ByteArray(GroupStore.GID_LEN) { 3 }
        a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 3))
        a.groups.acceptInvite(a.groups.invites().single().id)
        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), q.member(false), a.me()))
        val groupId = a.groupId()!!
        val qId = a.idOf(q.key)

        // Q (the author) sends me a tree branch with k = 1. Members other than Q: me and P; when I
        // come first in the per-message order, P is my branch.
        var relayed = 0; var notRelayed = 0; var n = 1L
        repeat(16) {
            val body = "albero $n"
            val (u, t) = send(q.text(gid, body, n++))
            val inc = a.groups.incomingText(qId, q.key, gid, u, body, null, t.put("tr", 1))!!
            if (inc.messageId in a.groups.queuedRelays(pId)) relayed++ else notRelayed++
        }
        assertTrue("relayed=$relayed notRelayed=$notRelayed", relayed > 0 && notRelayed > 0)
        // The same branch relayed by P (not the author): I don't pass it on.
        val (u, t) = send(q.text(gid, "via P", n++))
        val viaP = a.groups.incomingText(pId, p.key, gid, u, "via P", null, t.put("tr", 1))!!
        assertFalse(viaP.messageId in a.groups.queuedRelays(qId))

        // I leave: the others are told, nothing more is accepted or queued.
        a.groups.leave(groupId)
        assertEquals(GroupInfo.LEFT, a.groups.group(groupId)!!.state)
        assertTrue(a.groups.outbox(pId).any { it.type == PeerWire.GROUP_LEAVE })
        assertTrue(a.groups.queuedRelays(pId).isEmpty())
        val (u9, t9) = send(q.text(gid, "dopo", n))
        assertNull(a.groups.incomingText(pId, p.key, gid, u9, "dopo", null, t9))
        assertFalse(a.groups.sendText(groupId, "ancora qui?"))
        // An invite to a group I left is not shown again.
        assertFalse(a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 3)))
        a.groups.deleteGroup(groupId)
        assertNull(a.groupId())
    }

    @Test
    fun `a phone invites the desktop to a group over Noise and both sides verify the chain`() {
        val a = account()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store, a.groups)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            val invite = PeerInvite(true, a.identity.noise.publicKey, a.store.createInviteToken(), a.identity.onionPublicKey, true)
            val p = FakePhone("Phone"); val q = FakePhone("Q")
            val gid = ByteArray(GroupStore.GID_LEN).also { java.security.SecureRandom().nextBytes(it) }
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val ch = Noise.initiate(s, p.keys, invite.publicKey, Hello("Phone", p.onion, invite.token, true).encode(), postQuantum = true).channel
                fun next(type: Byte): JSONObject {
                    while (true) { val f = ch.receive(); if (f.isNotEmpty() && f[0] == type) return PeerWire.json(f) }
                }
                fun await(what: String, cond: () -> Boolean) {
                    val end = System.currentTimeMillis() + 10_000
                    while (!cond()) { check(System.currentTimeMillis() < end) { "timeout: $what" }; Thread.sleep(30) }
                }
                ch.send(PeerWire.frame(PeerWire.GROUP_INVITE, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 2)))
                await("invite") { a.groups.invites().isNotEmpty() }
                val inv = a.groups.invites().single()
                node.wake(a.groups.acceptInvite(inv.id))
                val join = next(PeerWire.GROUP_JOIN)
                assertEquals(PeerWire.b64(gid), join.getString("g"))
                val deskSk = PeerWire.unb64(join.getString("sk"))

                ch.send(PeerWire.frame(PeerWire.GROUP_ROSTER, roster(gid, 1, p, p.member(true), q.member(false),
                    a.me().put("sk", PeerWire.b64(deskSk)))))
                await("roster") { a.groupId() != null }
                val groupId = a.groupId()!!

                // A signed text from the phone: acked with the group id.
                val t = p.text(gid, "benvenuto nel gruppo", 1)
                ch.send(PeerWire.frame(PeerWire.TEXT, t))
                val ack = next(PeerWire.ACK)
                assertEquals(t.getString("id"), ack.getString("id")); assertEquals(PeerWire.b64(gid), ack.getString("g"))
                assertEquals("Phone", a.store.messages(groupId).single { it.uuid == t.getString("id") }.senderName)

                // Q's message relayed by the phone, with a forged copy: only the real one is kept.
                val good = q.text(gid, "da Q", 1, prev = listOf(t.getString("id")))
                val forged = q.text(gid, "finto Q", 2, signer = p.signing)
                ch.send(PeerWire.frame(PeerWire.TEXT, forged))
                ch.send(PeerWire.frame(PeerWire.TEXT, good))
                await("relayed") { a.store.messages(groupId).any { it.uuid == good.getString("id") } }
                assertFalse(a.store.messages(groupId).any { it.uuid == forged.getString("id") })

                // The desktop writes: the phone gets a TEXT with the group id and a chain signature
                // that verifies with the key it received in GROUP_JOIN.
                assertTrue(a.groups.sendText(groupId, "ciao a tutti", replyTo = t.getString("id")))
                node.wake(groupId)
                val mine = next(PeerWire.TEXT)
                assertEquals(PeerWire.b64(gid), mine.getString("g"))
                assertEquals(t.getString("id"), mine.getString("r"))
                val prev = mine.getJSONArray("p").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                Ed25519Verify(deskSk).verify(PeerWire.unb64(mine.getString("s")), GroupStore.signedBytes(
                    gid, mine.getString("id"), a.identity.noise.publicKey, mine.getLong("lc"), mine.getLong("ts"), prev, "TEXT",
                    mine.getString("body"), "", 0, null, mine.getString("r"), ""))
                ch.send(PeerWire.frame(PeerWire.ACK, JSONObject().put("id", mine.getString("id")).put("g", PeerWire.b64(gid))))
                val phoneId = a.idOf(p.key)
                await("delivered to the phone") {
                    a.db.tx { c ->
                        c.prepareStatement("SELECT d.state FROM group_deliveries d JOIN messages m ON m.id = d.message_id WHERE m.uuid = ? AND d.peer_id = ?").use {
                            it.setString(1, mine.getString("id")); it.setLong(2, phoneId)
                            it.executeQuery().use { r -> r.next() && r.getString(1) == "DELIVERED" }
                        }
                    }
                }
            }
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
    }
}
