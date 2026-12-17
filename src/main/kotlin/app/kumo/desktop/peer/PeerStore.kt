package app.kumo.desktop.peer

import app.kumo.desktop.account.MessageDb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

data class Contact(
    val id: Long,
    val name: String,
    val noiseKey: ByteArray,
    val onionKey: ByteArray,
    /** PENDING (added from their invite, never connected) or ACTIVE. */
    val active: Boolean,
    val inviteToken: ByteArray?,
    val pq: Boolean,
    val lastSeen: Long?,
)

data class ChatMessage(
    val id: Long,
    val uuid: String,
    val outgoing: Boolean,
    /** TEXT, or NOTICE (local placeholder: never sent, never holding remote content). */
    val kind: String,
    val body: String,
    val timestamp: Long,
    val state: String,
    val edited: Boolean,
    val expiresAt: Long?,
)

data class ChatSummary(val contact: Contact, val last: ChatMessage?, val unread: Int)

/**
 * Contacts, invites and messages of the desktop account, on the encrypted [MessageDb].
 *
 * Everything coming from the network goes through [PeerWire] validation before reaching here,
 * and is bound to SQL only as parameters.
 */
class PeerStore(private val db: MessageDb) {
    private val random = SecureRandom()
    private val _changes = MutableStateFlow(0L)
    /** Bumped at every change, to refresh the screens. */
    val changes: StateFlow<Long> = _changes.asStateFlow()
    private fun changed() { _changes.value++ }

    // ---------------------------------------------------------------- Invites

    /** One-time token, valid [validityMs] (48 h like the phone's remote invites). */
    fun createInviteToken(validityMs: Long = INVITE_VALIDITY_MS): ByteArray = db.tx { c ->
        val now = System.currentTimeMillis()
        c.prepareStatement("DELETE FROM invites WHERE used = 0 AND expires_at <= ?").use { it.setLong(1, now); it.executeUpdate() }
        val token = ByteArray(PeerInvite.TOKEN_LEN).also(random::nextBytes)
        c.prepareStatement("INSERT INTO invites(token, created_at, expires_at) VALUES (?, ?, ?)").use {
            it.setBytes(1, token); it.setLong(2, now); it.setLong(3, now + validityMs); it.executeUpdate()
        }
        token
    }.also { changed() }

    fun pendingInvites(): Int = db.tx { c ->
        c.prepareStatement("SELECT COUNT(*) FROM invites WHERE used = 0 AND expires_at > ?").use {
            it.setLong(1, System.currentTimeMillis()); it.executeQuery().use { r -> r.next(); r.getInt(1) }
        }
    }

    /** Nobody can use the invites already handed out anymore. */
    fun revokeInvites() = db.tx { c -> c.createStatement().use { it.executeUpdate("DELETE FROM invites WHERE used = 0") } }.also { changed() }

    /**
     * Incoming handshake: known contact (not blocked) → its id. Unknown key with a valid,
     * unused, unexpired invite token → new contact (token consumed). Anything else → null.
     */
    fun authorizePeer(noiseKey: ByteArray, hello: Hello): Long? = db.tx { c ->
        findByKey(c, noiseKey)?.let { (id, blocked) -> return@tx id.takeIf { !blocked } }
        val token = hello.token ?: return@tx null
        val onion = hello.onionKey ?: return@tx null
        val now = System.currentTimeMillis()
        val inviteId = c.prepareStatement("SELECT id FROM invites WHERE token = ? AND used = 0 AND expires_at > ?").use {
            it.setBytes(1, token); it.setLong(2, now)
            it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
        } ?: return@tx null
        c.prepareStatement("UPDATE invites SET used = 1 WHERE id = ?").use { it.setLong(1, inviteId); it.executeUpdate() }
        c.prepareStatement(
            "INSERT INTO contacts(name, noise_key, onion_key, pq, created_at, status) VALUES (?, ?, ?, ?, ?, 'ACTIVE')",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use {
            it.setString(1, hello.name.ifBlank { "Kumo" }); it.setBytes(2, noiseKey); it.setBytes(3, onion)
            it.setInt(4, if (hello.postQuantum) 1 else 0); it.setLong(5, now); it.executeUpdate()
            it.generatedKeys.use { k -> k.next(); k.getLong(1) }
        }
    }.also { if (it != null) changed() }

    /** Adds the contact from THEIR invite: pending until our first connection with the token. */
    fun addFromInvite(invite: PeerInvite, name: String): Long = db.tx { c ->
        val clean = PeerWire.displayText(name, 40).ifBlank { "Kumo" }
        val existing = findByKey(c, invite.publicKey)?.first
        if (existing != null) {
            c.prepareStatement("UPDATE contacts SET name = ?, onion_key = ?, invite_token = ?, pq = MAX(pq, ?) WHERE id = ?").use {
                it.setString(1, clean); it.setBytes(2, invite.onionKey); it.setBytes(3, invite.token)
                it.setInt(4, if (invite.postQuantum) 1 else 0); it.setLong(5, existing); it.executeUpdate()
            }
            existing
        } else {
            c.prepareStatement(
                "INSERT INTO contacts(name, noise_key, onion_key, pq, created_at, status, invite_token) VALUES (?, ?, ?, ?, ?, 'PENDING', ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use {
                it.setString(1, clean); it.setBytes(2, invite.publicKey); it.setBytes(3, invite.onionKey)
                it.setInt(4, if (invite.postQuantum) 1 else 0); it.setLong(5, System.currentTimeMillis()); it.setBytes(6, invite.token)
                it.executeUpdate()
                it.generatedKeys.use { k -> k.next(); k.getLong(1) }
            }
        }
    }.also { changed() }

    /**
     * Handshake done: contact active, token consumed. Post-quantum support is remembered for good
     * (never reset by a later classic handshake: that would allow a downgrade).
     */
    fun onHandshake(contactId: Long, postQuantum: Boolean) = db.tx { c ->
        c.prepareStatement("UPDATE contacts SET status = 'ACTIVE', invite_token = NULL, last_seen = ?, pq = MAX(pq, ?) WHERE id = ?").use {
            it.setLong(1, System.currentTimeMillis()); it.setInt(2, if (postQuantum) 1 else 0); it.setLong(3, contactId); it.executeUpdate()
        }
    }.also { changed() }

    private fun findByKey(c: Connection, key: ByteArray): Pair<Long, Boolean>? =
        c.prepareStatement("SELECT id, blocked FROM contacts WHERE noise_key = ?").use {
            it.setBytes(1, key); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to (r.getInt(2) == 1) else null }
        }

    // ---------------------------------------------------------------- Contacts

    fun contact(id: Long): Contact? = db.tx { c ->
        c.prepareStatement("SELECT * FROM contacts WHERE id = ? AND blocked = 0").use {
            it.setLong(1, id); it.executeQuery().use { r -> if (r.next()) r.toContact() else null }
        }
    }

    /** Contacts to connect to: never connected yet, or with messages waiting to be sent. */
    fun contactsToReach(): List<Contact> = db.tx { c ->
        c.createStatement().use { s ->
            s.executeQuery(
                "SELECT * FROM contacts WHERE blocked = 0 AND (status = 'PENDING' OR id IN (SELECT contact_id FROM messages WHERE state = 'QUEUED'))"
            ).use { r -> buildList { while (r.next()) add(r.toContact()) } }
        }
    }

    fun chats(): List<ChatSummary> = db.tx { c ->
        val contacts = c.createStatement().use { s ->
            s.executeQuery("SELECT * FROM contacts WHERE blocked = 0").use { r -> buildList { while (r.next()) add(r.toContact()) } }
        }
        contacts.map { k ->
            val last = c.prepareStatement("SELECT * FROM messages WHERE contact_id = ? ORDER BY timestamp DESC, id DESC LIMIT 1").use {
                it.setLong(1, k.id); it.executeQuery().use { r -> if (r.next()) r.toMessage() else null }
            }
            val unread = c.prepareStatement("SELECT COUNT(*) FROM messages WHERE contact_id = ? AND outgoing = 0 AND state = 'RECEIVED'").use {
                it.setLong(1, k.id); it.executeQuery().use { r -> r.next(); r.getInt(1) }
            }
            ChatSummary(k, last, unread)
        }.sortedByDescending { it.last?.timestamp ?: 0 }
    }

    fun deleteContact(id: Long) = db.tx { c ->
        c.prepareStatement("DELETE FROM contacts WHERE id = ?").use { it.setLong(1, id); it.executeUpdate() }
    }.also { changed() }

    // ---------------------------------------------------------------- Messages

    fun messages(contactId: Long, limit: Int = 500): List<ChatMessage> = db.tx { c ->
        c.prepareStatement("SELECT * FROM (SELECT * FROM messages WHERE contact_id = ? ORDER BY timestamp DESC, id DESC LIMIT ?) ORDER BY timestamp, id").use {
            it.setLong(1, contactId); it.setInt(2, limit)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.toMessage()) } }
        }
    }

    fun sendText(contactId: Long, text: String): Boolean {
        val body = text.trim().take(PeerWire.MAX_TEXT_CHARS)
        if (body.isEmpty()) return false
        insert(contactId, UUID.randomUUID().toString(), outgoing = true, kind = "TEXT", body = body, state = "QUEUED")
        changed()
        return true
    }

    fun queued(contactId: Long): List<ChatMessage> = db.tx { c ->
        c.prepareStatement("SELECT * FROM messages WHERE contact_id = ? AND outgoing = 1 AND state = 'QUEUED' ORDER BY timestamp, id").use {
            it.setLong(1, contactId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.toMessage()) } }
        }
    }

    fun setState(id: Long, state: String) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET state = ? WHERE id = ?").use { it.setString(1, state); it.setLong(2, id); it.executeUpdate() }
    }.also { changed() }

    /** Session dropped before the acknowledgement: sent again next time (the receiver drops duplicates). */
    fun requeueUnconfirmed(contactId: Long) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET state = 'QUEUED' WHERE contact_id = ? AND outgoing = 1 AND state = 'SENT'").use {
            it.setLong(1, contactId); it.executeUpdate()
        }
    }

    fun onAck(contactId: Long, uuid: String) = updateOutgoing(contactId, listOf(uuid), "DELIVERED", "('QUEUED', 'SENT')")
    fun onRead(contactId: Long, uuids: List<String>) = updateOutgoing(contactId, uuids, "READ", "('QUEUED', 'SENT', 'DELIVERED')")

    private fun updateOutgoing(contactId: Long, uuids: List<String>, state: String, from: String) {
        if (uuids.isEmpty()) return
        db.tx { c ->
            c.prepareStatement("UPDATE messages SET state = ? WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND state IN $from").use { st ->
                for (u in uuids) { st.setString(1, state); st.setLong(2, contactId); st.setString(3, u); st.addBatch() }
                st.executeBatch()
            }
        }
        changed()
    }

    /**
     * A received text. Disappearing ones keep their duration: the countdown starts when the
     * user opens the chat, as on the phone. "View once" texts are NOT stored: a placeholder only.
     * Returns false if it was a duplicate or deleted by the author before arriving.
     */
    fun incomingText(contactId: Long, uuid: String, body: String, expireMs: Long?, viewOnce: Boolean): Boolean {
        val inserted = if (viewOnce) {
            insert(contactId, uuid, outgoing = false, kind = "NOTICE", body = NOTICE_VIEW_ONCE, state = "RECEIVED")
        } else {
            insert(contactId, uuid, outgoing = false, kind = "TEXT", body = body, state = "RECEIVED",
                expireMs = expireMs?.takeIf { it in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS })
        }
        if (inserted) changed()
        return inserted
    }

    /** File announcement: files arrive in a later version; a local placeholder (no name from the sender). */
    fun incomingFileOffer(contactId: Long, uuid: String): Boolean =
        insert(contactId, uuid, outgoing = false, kind = "NOTICE", body = NOTICE_FILE, state = "RECEIVED").also { if (it) changed() }

    fun incomingEdit(contactId: Long, uuid: String, body: String) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET body = ?, edited = 1 WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'TEXT'").use {
            it.setString(1, body); it.setLong(2, contactId); it.setString(3, uuid); it.executeUpdate()
        }
    }.also { changed() }

    /**
     * The author deleted one of THEIR messages for everyone: removed (secure_delete overwrites
     * it) and a notice left. If it has not arrived yet, a bounded tombstone keeps it out.
     */
    fun incomingDelete(contactId: Long, uuid: String) = db.tx { c ->
        val n = c.prepareStatement("UPDATE messages SET kind = 'NOTICE', body = ?, edited = 0, expire_ms = NULL, expires_at = NULL WHERE contact_id = ? AND uuid = ? AND outgoing = 0").use {
            it.setString(1, NOTICE_DELETED); it.setLong(2, contactId); it.setString(3, uuid); it.executeUpdate()
        }
        if (n == 0) {
            val now = System.currentTimeMillis()
            val recent = c.prepareStatement("SELECT COUNT(*) FROM tombstones WHERE contact_id = ? AND created_at > ?").use {
                it.setLong(1, contactId); it.setLong(2, now - TOMBSTONE_KEEP_MS); it.executeQuery().use { r -> r.next(); r.getInt(1) }
            }
            if (recent < MAX_TOMBSTONES) c.prepareStatement("INSERT OR IGNORE INTO tombstones(contact_id, uuid, created_at) VALUES (?, ?, ?)").use {
                it.setLong(1, contactId); it.setString(2, uuid); it.setLong(3, now); it.executeUpdate()
            }
        }
    }.also { changed() }

    /** Chat open: received messages seen, disappearing ones start their countdown. */
    fun markSeen(contactId: Long) {
        val n = db.tx { c ->
            val now = System.currentTimeMillis()
            c.prepareStatement("UPDATE messages SET expires_at = ? + expire_ms WHERE contact_id = ? AND outgoing = 0 AND expire_ms IS NOT NULL AND expires_at IS NULL").use {
                it.setLong(1, now); it.setLong(2, contactId); it.executeUpdate()
            }
            c.prepareStatement("UPDATE messages SET state = 'SEEN' WHERE contact_id = ? AND outgoing = 0 AND state = 'RECEIVED'").use {
                it.setLong(1, contactId); it.executeUpdate()
            }
        }
        if (n > 0) changed()
    }

    /** Disappearing messages whose time is up, and old tombstones. */
    fun purgeExpired() {
        val n = db.tx { c ->
            val now = System.currentTimeMillis()
            c.prepareStatement("DELETE FROM tombstones WHERE created_at < ?").use { it.setLong(1, now - TOMBSTONE_KEEP_MS); it.executeUpdate() }
            c.prepareStatement("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?").use { it.setLong(1, now); it.executeUpdate() }
        }
        if (n > 0) changed()
    }

    fun unreadTotal(): Int = db.tx { c ->
        c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM messages WHERE outgoing = 0 AND state = 'RECEIVED'").use { it.next(); it.getInt(1) } }
    }

    private fun insert(
        contactId: Long, uuid: String, outgoing: Boolean, kind: String, body: String, state: String, expireMs: Long? = null,
    ): Boolean = db.tx { c ->
        if (!outgoing) {
            val tomb = c.prepareStatement("SELECT 1 FROM tombstones WHERE contact_id = ? AND uuid = ?").use {
                it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> r.next() }
            }
            if (tomb) return@tx false
        }
        c.prepareStatement(
            "INSERT OR IGNORE INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, expire_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        ).use {
            it.setString(1, uuid); it.setLong(2, contactId); it.setInt(3, if (outgoing) 1 else 0); it.setString(4, kind)
            it.setString(5, body); it.setLong(6, System.currentTimeMillis()); it.setString(7, state)
            if (expireMs != null) it.setLong(8, expireMs) else it.setNull(8, java.sql.Types.INTEGER)
            it.executeUpdate() > 0
        }
    }

    private fun ResultSet.toContact() = Contact(
        id = getLong("id"), name = getString("name"), noiseKey = getBytes("noise_key"), onionKey = getBytes("onion_key"),
        active = getString("status") == "ACTIVE", inviteToken = getBytes("invite_token"), pq = getInt("pq") == 1,
        lastSeen = getLong("last_seen").takeIf { !wasNull() },
    )

    private fun ResultSet.toMessage() = ChatMessage(
        id = getLong("id"), uuid = getString("uuid"), outgoing = getInt("outgoing") == 1, kind = getString("kind"),
        body = getString("body"), timestamp = getLong("timestamp"), state = getString("state"), edited = getInt("edited") == 1,
        expiresAt = getLong("expires_at").takeIf { !wasNull() },
    )

    companion object {
        const val INVITE_VALIDITY_MS = 48L * 60 * 60 * 1000
        private const val TOMBSTONE_KEEP_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_TOMBSTONES = 500
        const val NOTICE_VIEW_ONCE = "Messaggio \"visualizza una volta\": non si apre sul computer, che non lo conserva."
        const val NOTICE_FILE = "Ti ha inviato un file: la ricezione dei file sul computer arriverà in un prossimo aggiornamento."
        const val NOTICE_DELETED = "Messaggio eliminato"
    }
}
