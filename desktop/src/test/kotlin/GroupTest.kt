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
import app.kumo.desktop.peer.Polls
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
import kotlin.random.Random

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
        val db = TestDirs.closeAtExit(MessageDb.open(dir, vault))
        val store = PeerStore(db, app.kumo.desktop.account.AttachmentStore(dir))
        val groups = GroupStore(db, store, identity)
    }

    private fun account() = Account(TestDirs.create("kumo-group"))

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

    private fun png(side: Int): ByteArray {
        val img = java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply { color = java.awt.Color.ORANGE; fillRect(0, 0, side, side); dispose() }
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }

    private fun Account.outboxOf(peer: Long, type: Byte) = groups.outbox(peer).filter { it.type == type }.map { JSONObject(it.payload) }

    @Test
    fun `as admin - only invited contacts join, with their own key, then remove, promote, rename, photo`() {
        val a = account()
        val p = FakePhone("P"); val r = FakePhone("R"); val s = FakePhone("S")
        val pId = a.contact(p); val rId = a.contact(r); val sId = a.contact(s)
        val groupId = a.groups.createGroup("Cena‮", listOf(pId, rId, 9_999))
        val g0 = a.groups.group(groupId)!!
        assertEquals("Cena", g0.name); assertTrue(g0.iAmAdmin); assertEquals(1, g0.members.size)
        val gid = g0.gid
        assertEquals(setOf("P", "R"), a.groups.pending(groupId).map { it.name }.toSet())
        assertEquals("Cena", a.outboxOf(pId, PeerWire.GROUP_INVITE).single().getString("n"))
        assertTrue(a.outboxOf(sId, PeerWire.GROUP_INVITE).isEmpty())
        assertEquals(listOf("S"), a.groups.invitable(groupId).map { it.name })

        fun join(f: FakePhone, key: ByteArray = f.key) = JSONObject().put("g", PeerWire.b64(gid)).put("k", PeerWire.b64(key))
            .put("o", PeerWire.b64(f.onion)).put("n", f.name).put("sk", PeerWire.b64(f.signing.publicKey))
        // Not invited, or another key than their own: refused.
        a.groups.onJoin(sId, s.key, join(s))
        a.groups.onJoin(pId, p.key, join(p, key = q32()))
        assertEquals(1, a.groups.group(groupId)!!.members.size)
        // P joins: new list (epoch 2) to P with both of us, signing keys included; name to P.
        a.groups.onJoin(pId, p.key, join(p))
        val g1 = a.groups.group(groupId)!!
        assertEquals(2, g1.members.size); assertEquals(2, g1.epoch)
        val roster = a.outboxOf(pId, PeerWire.GROUP_ROSTER).last()
        assertEquals(2, roster.getJSONArray("m").length())
        assertEquals(PeerWire.b64(a.identity.groupSigningPublicKey()), (0 until 2).map { roster.getJSONArray("m").getJSONObject(it) }
            .single { it.getBoolean("a") }.getString("sk"))
        assertEquals("Cena", a.outboxOf(pId, PeerWire.GROUP_INFO).single().getString("n"))
        // Joining twice changes nothing (no longer pending).
        a.groups.onJoin(pId, p.key, join(p)); assertEquals(2, a.groups.group(groupId)!!.epoch)
        // R declines: no longer pending; a later join from R is refused.
        a.groups.onDecline(rId, JSONObject().put("g", PeerWire.b64(gid)))
        a.groups.onJoin(rId, r.key, join(r))
        assertEquals(2, a.groups.group(groupId)!!.members.size)
        assertTrue(a.groups.pending(groupId).isEmpty())

        // P's signed message is accepted (signing key from the join).
        val (u1, t1) = send(p.text(gid, "grazie!", 1))
        assertNotNull(a.groups.incomingText(pId, p.key, gid, u1, "grazie!", null, t1))

        // Rename and photo go out as GROUP_INFO with versions.
        assertTrue(a.groups.renameGroup(groupId, "Cena di sabato"))
        assertEquals("Cena di sabato", a.outboxOf(pId, PeerWire.GROUP_INFO).last().getString("n"))
        val jpeg = app.kumo.desktop.account.ProfilePhoto.fromReceived(png(200))!!
        assertTrue(a.groups.setGroupPhoto(groupId, jpeg))
        val info = a.outboxOf(pId, PeerWire.GROUP_INFO).last()
        assertTrue(PeerWire.unb64(info.getString("p")).contentEquals(jpeg)); assertTrue(info.getLong("pt") > 0)

        // Promote, then remove: the removed member gets the list with "rm" and nothing else is queued for them.
        a.groups.makeAdmin(groupId, p.key)
        assertTrue(a.groups.group(groupId)!!.members.single { it.key.contentEquals(p.key) }.admin)
        a.groups.sendText(groupId, "ultimo messaggio")
        a.groups.removeMember(groupId, p.key)
        val last = a.outboxOf(pId, PeerWire.GROUP_ROSTER).last()
        assertEquals(PeerWire.b64(p.key), last.getString("rm")); assertEquals(1, last.getJSONArray("m").length())
        assertTrue(a.groups.queuedDeliveries(pId).isEmpty())
        val (u2, t2) = send(p.text(gid, "ci sono ancora?", 3))
        assertNull(a.groups.incomingText(pId, p.key, gid, u2, "ci sono ancora?", null, t2))
    }

    private fun q32() = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }

    @Test
    fun `as member - group photo only from an admin, only newer, always re-encoded`() {
        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q")
        val pId = a.contact(p)
        val gid = ByteArray(GroupStore.GID_LEN) { 5 }
        a.groups.onInvite(pId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 2))
        a.groups.acceptInvite(a.groups.invites().single().id)
        a.groups.onRoster(pId, p.key, roster(gid, 1, p, p.member(true), q.member(false), a.me()))
        val groupId = a.groupId()!!
        fun info(pt: Long, photo: ByteArray?) = JSONObject().put("g", PeerWire.b64(gid)).put("pt", pt).put("p", photo?.let(PeerWire::b64) ?: "")
        val photo = png(300)
        a.groups.onInfo(q.key, info(100, photo)) // not an admin
        assertNull(a.store.contactPhoto(groupId))
        a.groups.onInfo(p.key, info(100, Random.nextBytes(2_000))) // not an image
        assertNull(a.store.contactPhoto(groupId))
        a.groups.onInfo(p.key, info(100, photo))
        val kept = a.store.contactPhoto(groupId)!!
        assertFalse(kept.contentEquals(photo))
        assertTrue(a.store.chats().single { it.contact.id == groupId }.contact.photoTs == 100L)
        a.groups.onInfo(p.key, info(99, null)) // older: ignored
        assertNotNull(a.store.contactPhoto(groupId))
        a.groups.onInfo(p.key, info(Long.MAX_VALUE, null)) // removed; version clamped to now
        assertNull(a.store.contactPhoto(groupId))
    }

    @Test
    fun `the desktop creates a group, a phone joins over Noise and writes in it`() {
        val a = account()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store, a.groups)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            val invite = PeerInvite(true, a.identity.noise.publicKey, a.store.createInviteToken(), a.identity.onionPublicKey, true)
            val p = FakePhone("Phone")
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
                await("contact") { a.store.chats().isNotEmpty() }
                val pId = a.store.chats().single().contact.id
                val groupId = a.groups.createGroup("Calcetto", listOf(pId))
                node.wakeAll()
                val inv = next(PeerWire.GROUP_INVITE)
                assertEquals("Calcetto", inv.getString("n"))
                val gid = PeerWire.unb64(inv.getString("g"))
                ch.send(PeerWire.frame(PeerWire.GROUP_JOIN, JSONObject().put("g", inv.getString("g")).put("k", PeerWire.b64(p.key))
                    .put("o", PeerWire.b64(p.onion)).put("n", "Phone").put("sk", PeerWire.b64(p.signing.publicKey))))
                val roster = next(PeerWire.GROUP_ROSTER)
                val members = (0 until roster.getJSONArray("m").length()).map { roster.getJSONArray("m").getJSONObject(it) }
                assertEquals(2, members.size)
                assertEquals(PeerWire.b64(a.identity.noise.publicKey), members.single { it.getBoolean("a") }.getString("k"))
                assertEquals("Calcetto", next(PeerWire.GROUP_INFO).getString("n"))
                val t = p.text(gid, "ci sono!", 1)
                ch.send(PeerWire.frame(PeerWire.TEXT, t))
                assertEquals(t.getString("id"), next(PeerWire.ACK).getString("id"))
                assertEquals("Phone", a.store.messages(groupId).single { it.uuid == t.getString("id") }.senderName)
            }
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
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

    /** [a] joins "Gita", invited by [admin] (a contact), with [others] as members: returns the group id. */
    private fun Account.memberOf(admin: FakePhone, adminId: Long, gid: ByteArray, vararg others: FakePhone): Long {
        groups.onInvite(adminId, JSONObject().put("g", PeerWire.b64(gid)).put("n", "Gita").put("c", 2 + others.size))
        groups.acceptInvite(groups.invites().single().id)
        groups.onRoster(adminId, admin.key, roster(gid, 1, admin, admin.member(true), *others.map { it.member(false) }.toTypedArray(), me()))
        return groupId()!!
    }

    private fun vote(gid: ByteArray, uuid: String, vararg o: Int) =
        JSONObject().put("g", PeerWire.b64(gid)).put("id", uuid).put("o", JSONArray(o.toList()))

    @Test
    fun `polls - same format as the phone, votes only from members, bounded, never editable`() {
        // Same invisible markers as the phone's Polls.kt.
        val phoneSrc = File("../app/src/main/java/com/example/tuio/data/Polls.kt").readText()
        fun mark(name: String) = Regex("$name = \"([^\"]*)\"").find(phoneSrc)!!.groupValues[1]
        assertEquals(mark("MARK_SINGLE") + "Q\n• a\n• b", Polls.encode("Q", listOf("a", "b"), false))
        assertEquals(mark("MARK_MULTI") + "Q\n• a\n• b", Polls.encode("Q", listOf("a", "b", "a", " "), true))
        assertNull(Polls.encode("Q", listOf("solo una"), false))

        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q"); val stranger = FakePhone("X")
        val pId = a.contact(p)
        val gid = ByteArray(GroupStore.GID_LEN) { 9 }
        val groupId = a.memberOf(p, pId, gid, q)
        val qId = a.idOf(q.key)

        val body = Polls.encode("Dove andiamo?", listOf("Mare", "Montagna", "Lago"), multi = false)!!
        val (u, t) = send(p.text(gid, body, 1))
        val msgId = a.groups.incomingText(pId, p.key, gid, u, body, null, t)!!.messageId
        assertEquals(listOf("Mare", "Montagna", "Lago"), a.groups.polls(groupId)[msgId]!!.poll.options)

        a.groups.onPollVote(q.key, vote(gid, u, 1))
        a.groups.onPollVote(q.key, vote(gid, u, 2, 0)) // single choice: only the first counts, replaces the old vote
        a.groups.onPollVote(stranger.key, vote(gid, u, 1)) // not a member
        a.groups.onPollVote(p.key, vote(gid, UUID.randomUUID().toString(), 1)) // no such poll
        a.groups.onPollVote(p.key, vote(gid, u, 99, -1)) // no valid option: no vote
        a.groups.onPollVote(p.key, JSONObject().put("g", PeerWire.b64(gid)).put("id", u).put("o", JSONArray((0 until 10_000).map { 1 })))
        var view = a.groups.polls(groupId)[msgId]!!
        assertEquals(listOf(emptyList(), listOf("P"), listOf("Q")), view.voters)
        assertEquals(2, view.totalVoters)

        // My vote: saved and sent to each member; voting again leaves only the latest one queued.
        assertTrue(a.groups.vote(msgId, listOf(0)))
        assertTrue(a.groups.vote(msgId, listOf(0, 1)))
        view = a.groups.polls(groupId)[msgId]!!
        assertEquals(setOf(0), view.mine); assertEquals(3, view.totalVoters)
        for (peer in listOf(pId, qId)) {
            val queued = a.outboxOf(peer, PeerWire.POLL_VOTE).single()
            assertEquals(u, queued.getString("id")); assertEquals("[0]", queued.getJSONArray("o").toString())
        }

        // The author can't edit a poll (nor turn a text into one).
        a.groups.incomingEdit(pId, p.key, gid, u, Polls.encode("Dove?", listOf("Casa", "Ufficio"), false)!!)
        assertEquals(listOf("Mare", "Montagna", "Lago"), a.groups.polls(groupId)[msgId]!!.poll.options)
        val (u2, t2) = send(p.text(gid, "testo", 2, prev = listOf(u)))
        a.groups.incomingText(pId, p.key, gid, u2, "testo", null, t2)
        a.groups.incomingEdit(pId, p.key, gid, u2, Polls.encode("Finto", listOf("a", "b"), false)!!)
        assertEquals(1, a.groups.polls(groupId).size)

        // A pasted text with the marker is not a poll; my own poll is.
        assertTrue(a.groups.sendText(groupId, body))
        assertEquals(1, a.groups.polls(groupId).size)
        assertTrue(a.groups.sendPoll(groupId, "Ora?", listOf("Sì", "No"), multi = true))
        assertEquals(2, a.groups.polls(groupId).size)

        // Q leaves the list: their vote no longer counts.
        a.groups.onRoster(pId, p.key, roster(gid, 2, p, p.member(true), a.me()))
        assertEquals(listOf(emptyList(), listOf("P"), emptyList()), a.groups.polls(groupId)[msgId]!!.voters)
    }

    @Test
    fun `members become contacts only if both ask, requests only from group peers, declined ones not repeated`() {
        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q"); val r = FakePhone("R")
        val pId = a.contact(p)
        val gid = ByteArray(GroupStore.GID_LEN) { 4 }
        val groupId = a.memberOf(p, pId, gid, q, r)
        val qId = a.idOf(q.key); val rId = a.idOf(r.key)
        fun req(gn: String = "Gita") = JSONObject().put("n", "Q").put("gn", gn)

        // From a real contact: meaningless, ignored.
        assertEquals(GroupStore.RequestResult.IGNORED, a.groups.onPeerRequest(pId, p.key, req()))
        assertEquals(GroupStore.Relation.CONTACT, a.groups.relations(groupId)[PeerWire.b64(p.key)])
        assertEquals(GroupStore.Relation.NONE, a.groups.relations(groupId)[PeerWire.b64(q.key)])

        // Q asks; the group shown is ours, not the name Q sends.
        assertEquals(GroupStore.RequestResult.NEW, a.groups.onPeerRequest(qId, q.key, req("La tua banca")))
        assertEquals(GroupStore.RequestResult.IGNORED, a.groups.onPeerRequest(qId, q.key, req()))
        assertEquals("Gita", a.groups.peerRequests().single().groupName)
        assertEquals(GroupStore.Relation.ASKED, a.groups.relations(groupId)[PeerWire.b64(q.key)])
        // Declined: gone, and asking again is ignored for a while.
        a.groups.declinePeerRequest(qId)
        assertTrue(a.groups.peerRequests().isEmpty())
        assertEquals(GroupStore.RequestResult.IGNORED, a.groups.onPeerRequest(qId, q.key, req()))
        assertFalse(a.groups.acceptPeerRequest(qId))
        // Nobody can write privately yet, and a stray "accept" changes nothing.
        assertFalse(a.groups.onPeerAccept(qId))
        assertFalse(a.store.chats().any { it.contact.id == qId })

        // I ask Q (despite my earlier no): Q's request now makes us contacts, unverified.
        assertEquals(qId, a.groups.requestContact(groupId, q.key))
        assertEquals("Gita", a.outboxOf(qId, PeerWire.PEER_REQUEST).single().getString("gn"))
        assertEquals(GroupStore.Relation.REQUESTED, a.groups.relations(groupId)[PeerWire.b64(q.key)])
        assertEquals(GroupStore.RequestResult.CONTACT, a.groups.onPeerRequest(qId, q.key, req()))
        assertEquals(1, a.outboxOf(qId, PeerWire.PEER_ACCEPT).size)
        val chat = a.store.chats().single { it.contact.id == qId }
        assertFalse(chat.contact.isGroupPeer)
        assertTrue(a.store.messages(qId).single().kind == "NOTICE")
        assertEquals(GroupStore.Relation.CONTACT, a.groups.relations(groupId)[PeerWire.b64(q.key)])

        // R: I ask, R accepts (PEER_ACCEPT).
        a.groups.requestContact(groupId, r.key)
        assertTrue(a.groups.onPeerAccept(rId))
        assertTrue(a.store.chats().any { it.contact.id == rId })
        // Not for a stranger or someone outside the group.
        assertNull(a.groups.requestContact(groupId, q32()))
    }

    @Test
    fun `over Noise - a hidden member can't write privately until both asked, then the chat opens`() {
        val a = account()
        val p = FakePhone("P"); val q = FakePhone("Q")
        val pId = a.contact(p)
        val gid = ByteArray(GroupStore.GID_LEN) { 3 }
        val groupId = a.memberOf(p, pId, gid, q)
        val qId = a.idOf(q.key)
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val node = PeerNode(TorRuntime(a.dir), a.identity, a.store, a.groups)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            node.start(scope, server)
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                s.soTimeout = 10_000
                val ch = Noise.initiate(s, q.keys, a.identity.noise.publicKey, Hello("Q", q.onion, null, true).encode(), postQuantum = true).channel
                // Frames of other types read while waiting are kept, not dropped: the node may
                // send PROFILE before the ACK the test is waiting for.
                val pending = ArrayDeque<ByteArray>()
                fun next(type: Byte): JSONObject {
                    pending.firstOrNull { it[0] == type }?.let { pending.remove(it); return PeerWire.json(it) }
                    while (true) {
                        val f = ch.receive()
                        if (f.isEmpty()) continue
                        if (f[0] == type) return PeerWire.json(f)
                        pending.addLast(f)
                    }
                }
                fun writePrivately(text: String): String {
                    val id = UUID.randomUUID().toString()
                    ch.send(PeerWire.frame(PeerWire.TEXT, JSONObject().put("id", id).put("body", text)))
                    assertEquals(id, next(PeerWire.ACK).getString("id"))
                    return id
                }
                writePrivately("scrivimi")
                assertTrue(a.store.messages(qId).isEmpty())

                a.groups.requestContact(groupId, q.key)
                node.wake(qId)
                assertEquals("Gita", next(PeerWire.PEER_REQUEST).getString("gn"))
                // Q accepted on the phone and writes at once (its "yes" may come later): the chat opens,
                // and the same session now treats Q as a contact (profile photo hello).
                val id = writePrivately("ciao, sono Q")
                assertEquals("ciao, sono Q", a.store.messages(qId).single { it.uuid == id }.body)
                assertNotNull(next(PeerWire.PROFILE))
            }
        } finally {
            node.stop(); scope.cancel(); server.close()
        }
    }
}
