package app.kumo.desktop.peer

import app.kumo.desktop.account.MessageDb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import org.json.JSONObject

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
    /** CONTACT, GROUP (a group chat) or GROUP_PEER (a group member who is not my contact). */
    val kind: String = "CONTACT",
    /** Version of the contact's profile photo on this computer (0 = none): the UI's cache key. */
    val photoTs: Long = 0,
    /** Safety code compared ("they match"): as the phone's SAFETY_CODE verification. */
    val verified: Boolean = false,
    val blocked: Boolean = false,
    val archived: Boolean = false,
    val pinned: Boolean = false,
    /** Notifications off until then (Long.MAX_VALUE = always); 0 = on. */
    val mutedUntil: Long = 0,
    /** Private notes about the contact: on this computer only, never sent. */
    val notes: String? = null,
    /** Hidden chat: out of the list, search and notification names; shown only with the Kumo PIN. */
    val hidden: Boolean = false,
    /** The message pinned at the top of the chat (by me or by them), if still there. */
    val pinnedMsg: String? = null,
    /** What I was writing and didn't send (kept in the encrypted database). */
    val draft: String? = null,
    /** Calls with this contact switched off: their calls get "busy", no call button. */
    val callsOff: Boolean = false,
) {
    /** The Vault: my private notes, never sent to anyone. */
    val isVault get() = kind == "VAULT"
    val muted get() = mutedUntil > System.currentTimeMillis()
    val isGroup get() = kind == "GROUP"
    val isGroupPeer get() = kind == "GROUP_PEER"
}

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
    val file: FileInfo? = null,
    /** Id of the quoted message (a reply), if any. */
    val replyTo: String? = null,
    val myReaction: String? = null,
    val peerReaction: String? = null,
    /** Groups: the author (my name for them) and the other members' reactions. */
    val senderName: String? = null,
    val groupReactions: List<String> = emptyList(),
    /** Starred ("important"): on this computer only. */
    val starred: Boolean = false,
    /** "View once" photo: 0 = no, 1 = not opened yet, 2 = opened by me, 3 = opened by them. */
    val viewOnce: Int = 0,
    /** Scheduled message (state SCHEDULED): when it goes out. */
    val scheduledAt: Long? = null,
    /** Timed message: how long it lasts once read. */
    val expireMs: Long? = null,
    /** Search results: the chat it belongs to. */
    val contactId: Long = 0,
)

/** A reaction of ours still to send (emoji null = removed). */
class PendingReaction(val messageId: Long, val uuid: String, val emoji: String?)

/** A file message: what was announced, and where our encrypted copy is (if any). */
data class FileInfo(
    val name: String,
    val mime: String,
    val size: Long,
    val sha: ByteArray,
    /** OFFERED, REQUESTED, DONE, FAILED (incoming) or READY (ours). */
    val state: String,
    val ref: String?,
    val key: ByteArray?,
    val caption: String?,
) {
    val available get() = ref != null && key != null && (state == "DONE" || state == "READY")
}

/** An incoming file being received: the announced size and hash it must match. */
class FileSlot(val messageId: Long, val size: Long, val sha: ByteArray)

data class ChatSummary(val contact: Contact, val last: ChatMessage?, val unread: Int)

/**
 * Contacts, invites and messages of the desktop account, on the encrypted [MessageDb].
 *
 * Everything coming from the network goes through [PeerWire] validation before reaching here,
 * and is bound to SQL only as parameters.
 */
class PeerStore(internal val db: MessageDb, val files: app.kumo.desktop.account.AttachmentStore) {
    private val random = SecureRandom()
    private val _changes = MutableStateFlow(0L)
    /** Bumped at every change, to refresh the screens. */
    val changes: StateFlow<Long> = _changes.asStateFlow()
    internal fun changed() { _changes.value++ }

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
        // Known contact, or a member of one of my groups (they connect for the group).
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
            // A group member I now add as a real contact becomes one.
            c.prepareStatement("UPDATE contacts SET name = ?, onion_key = ?, invite_token = ?, pq = MAX(pq, ?), kind = 'CONTACT' WHERE id = ?").use {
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
        c.prepareStatement("SELECT id, blocked FROM contacts WHERE noise_key = ? AND kind != 'GROUP'").use {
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
                "SELECT * FROM contacts WHERE blocked = 0 AND kind NOT IN ('GROUP', 'VAULT') AND (status = 'PENDING' OR pin_sync = 1 " +
                    "OR id IN (SELECT contact_id FROM messages WHERE state = 'QUEUED' OR file_state = 'REQUESTED' OR reaction_sync = 1 OR read_sent = 1 OR edit_sync = 1) " +
                    // Groups: members with something for them, or authors of files we asked for.
                    // My new profile photo, for real contacts who have not heard of it yet.
                    "OR (kind = 'CONTACT' AND status = 'ACTIVE' AND profile_push = 1) " +
                    "OR id IN (SELECT peer_id FROM group_outbox) " +
                    "OR id IN (SELECT peer_id FROM group_deliveries WHERE state = 'QUEUED') " +
                    "OR id IN (SELECT peer_id FROM group_relays WHERE state = 'QUEUED') " +
                    "OR id IN (SELECT sender_id FROM messages WHERE sender_id IS NOT NULL AND kind = 'FILE' AND file_state = 'REQUESTED'))"
            ).use { r -> buildList { while (r.next()) add(r.toContact()) } }
        }
    }

    /**
     * The chat list: pinned first, then the latest; [archived] = the archived chats instead;
     * [hidden] = only the hidden chats (archived or not), shown after the Kumo PIN.
     */
    fun chats(archived: Boolean = false, hidden: Boolean = false): List<ChatSummary> = db.tx { c ->
        val where = if (hidden) "hidden = 1" else "hidden = 0 AND archived = ${if (archived) 1 else 0}"
        val contacts = c.prepareStatement("SELECT * FROM contacts WHERE blocked = 0 AND kind NOT IN ('GROUP_PEER', 'VAULT') AND $where").use { s ->
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.toContact()) } }
        }
        contacts.map { k ->
            val last = c.prepareStatement("SELECT * FROM messages WHERE contact_id = ? AND state != 'SCHEDULED' ORDER BY timestamp DESC, id DESC LIMIT 1").use {
                it.setLong(1, k.id); it.executeQuery().use { r -> if (r.next()) r.toMessage() else null }
            }
            val unread = c.prepareStatement("SELECT COUNT(*) FROM messages WHERE contact_id = ? AND outgoing = 0 AND state = 'RECEIVED'").use {
                it.setLong(1, k.id); it.executeQuery().use { r -> r.next(); r.getInt(1) }
            }
            ChatSummary(k, last, unread)
        }.sortedWith(compareByDescending<ChatSummary> { it.contact.pinned }.thenByDescending { it.last?.timestamp ?: it.contact.lastSeen ?: 0L })
    }

    // ---------------------------------------------------------------- Chat organisation (local only)

    fun archivedCount(): Int = count("SELECT COUNT(*) FROM contacts WHERE blocked = 0 AND kind != 'GROUP_PEER' AND archived = 1 AND hidden = 0")

    /** Hidden (needs the Kumo PIN to be seen again): also unpinned, as on the phone. */
    fun setHidden(id: Long, on: Boolean) = update("UPDATE contacts SET hidden = ?, pinned = CASE WHEN ? = 1 THEN 0 ELSE pinned END WHERE id = ?") {
        it.setInt(1, if (on) 1 else 0); it.setInt(2, if (on) 1 else 0); it.setLong(3, id)
    }

    /** All hidden chats back in the list (the Kumo PIN was removed). */
    fun unhideAll() = update("UPDATE contacts SET hidden = 0 WHERE hidden = 1") { }

    /** Archiving also unpins (as on the phone). */
    fun setArchived(id: Long, on: Boolean) = update("UPDATE contacts SET archived = ?, pinned = CASE WHEN ? = 1 THEN 0 ELSE pinned END WHERE id = ?") {
        it.setInt(1, if (on) 1 else 0); it.setInt(2, if (on) 1 else 0); it.setLong(3, id)
    }

    /** A message arrived: an archived chat comes back to the list by itself. */
    fun onIncoming(id: Long) {
        val n = db.tx { c -> c.prepareStatement("UPDATE contacts SET archived = 0 WHERE id = ? AND archived = 1").use { it.setLong(1, id); it.executeUpdate() } }
        if (n > 0) changed()
    }

    /** At most [MAX_PINNED] chats pinned; false = there is no room. */
    fun setPinned(id: Long, on: Boolean): Boolean {
        if (on && count("SELECT COUNT(*) FROM contacts WHERE pinned = 1 AND blocked = 0 AND archived = 0 AND hidden = 0") >= MAX_PINNED) return false
        update("UPDATE contacts SET pinned = ?, archived = 0 WHERE id = ?") { it.setInt(1, if (on) 1 else 0); it.setLong(2, id) }
        return true
    }

    /** Calls with this contact off (their calls are answered "busy") or back on. */
    fun setCallsOff(id: Long, off: Boolean) = update("UPDATE contacts SET calls_off = ? WHERE id = ?") { it.setInt(1, if (off) 1 else 0); it.setLong(2, id) }

    /** Notifications off until [until] (Long.MAX_VALUE = always, 0 = back on). */
    fun setMuted(id: Long, until: Long) = update("UPDATE contacts SET muted_until = ? WHERE id = ?") { it.setLong(1, until); it.setLong(2, id) }

    /** The name I see for the contact (they keep theirs: the name is never sent). */
    fun rename(id: Long, name: String) {
        val clean = PeerWire.displayText(name, 40).trim()
        require(clean.isNotEmpty())
        update("UPDATE contacts SET name = ? WHERE id = ? AND kind = 'CONTACT'") { it.setString(1, clean); it.setLong(2, id) }
    }

    fun setNotes(id: Long, notes: String?) = update("UPDATE contacts SET notes = ? WHERE id = ?") {
        val clean = notes?.take(MAX_NOTES)?.takeIf { n -> n.isNotBlank() }
        if (clean != null) it.setString(1, clean) else it.setNull(1, java.sql.Types.VARCHAR)
        it.setLong(2, id)
    }

    /** "They match" after comparing the safety code (or back to not verified). */
    fun setVerified(id: Long, on: Boolean) = update("UPDATE contacts SET verified = ? WHERE id = ? AND kind = 'CONTACT'") {
        it.setString(1, if (on) "SAFETY_CODE" else "NONE"); it.setLong(2, id)
    }

    /**
     * Blocked: the contact can no longer connect (its handshakes are refused before anything is
     * answered), nothing is sent to it and it is not told. The chat stays, hidden, until unblocked.
     */
    fun setBlocked(id: Long, on: Boolean) = update("UPDATE contacts SET blocked = ?, pinned = 0 WHERE id = ? AND kind = 'CONTACT'") {
        it.setInt(1, if (on) 1 else 0); it.setLong(2, id)
    }

    fun blockedContacts(): List<Contact> = db.tx { c ->
        c.createStatement().use { s -> s.executeQuery("SELECT * FROM contacts WHERE blocked = 1 ORDER BY name").use { r -> buildList { while (r.next()) add(r.toContact()) } } }
    }

    /** Any contact or group, blocked or not (the contact details screen). */
    fun contactAny(id: Long): Contact? = db.tx { c ->
        c.prepareStatement("SELECT * FROM contacts WHERE id = ?").use { it.setLong(1, id); it.executeQuery().use { r -> if (r.next()) r.toContact() else null } }
    }

    fun setStarred(messageId: Long, on: Boolean) = update("UPDATE messages SET starred = ? WHERE id = ? AND kind != 'NOTICE'") {
        it.setInt(1, if (on) 1 else 0); it.setLong(2, messageId)
    }

    /** Starred messages of the chats in the list (blocked contacts' excluded), newest first. */
    fun starredMessages(includeHidden: Boolean = false): List<ChatMessage> = db.tx { c ->
        c.createStatement().use { s ->
            s.executeQuery(
                "SELECT m.* FROM messages m JOIN contacts k ON k.id = m.contact_id WHERE m.starred = 1 AND k.blocked = 0 " +
                    (if (includeHidden) "" else "AND k.hidden = 0 ") + "ORDER BY m.timestamp DESC LIMIT 500"
            ).use { r -> buildList { while (r.next()) add(r.toMessage()) } }
        }
    }

    /**
     * Messages whose text (or file name / caption) contains [query], in every chat or in [contactId]'s.
     * Done in the encrypted database, on this computer only; case-insensitive for ASCII as SQLite's LIKE.
     */
    fun search(query: String, contactId: Long? = null, limit: Int = 200, includeHidden: Boolean = false): List<ChatMessage> {
        val q = query.trim().take(100)
        if (q.length < 2) return emptyList()
        val pattern = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return db.tx { c ->
            c.prepareStatement(
                "SELECT m.* FROM messages m JOIN contacts k ON k.id = m.contact_id WHERE k.blocked = 0 AND m.kind != 'NOTICE' AND m.view_once = 0 " +
                    (if (includeHidden || contactId != null) "" else "AND k.hidden = 0 ") +
                    "AND (m.body LIKE ? ESCAPE '\\' OR m.file_name LIKE ? ESCAPE '\\' OR m.caption LIKE ? ESCAPE '\\') " +
                    (if (contactId != null) "AND m.contact_id = ? " else "") + "ORDER BY m.timestamp DESC LIMIT ?"
            ).use {
                it.setString(1, pattern); it.setString(2, pattern); it.setString(3, pattern)
                var i = 4
                if (contactId != null) it.setLong(i++, contactId)
                it.setInt(i, limit)
                it.executeQuery().use { r -> buildList { while (r.next()) add(r.toMessage()) } }
            }
        }
    }

    private fun count(sql: String): Int = db.tx { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    private fun update(sql: String, bind: (java.sql.PreparedStatement) -> Unit) {
        db.tx { c -> c.prepareStatement(sql).use { bind(it); it.executeUpdate() } }
        changed()
    }

    /**
     * Deletes the contact, its chat and files. Its key is forgotten: it can no longer connect
     * (only a new invite would let it in again).
     */
    fun deleteContact(id: Long) {
        val refs = db.tx { c ->
            val refs = fileRefs(c, "contact_id = ?") { it.setLong(1, id) }
            c.prepareStatement("DELETE FROM contacts WHERE id = ?").use { it.setLong(1, id); it.executeUpdate() }
            // Its wallpaper (and the image, if it had one of its own) is no longer needed.
            val wall = setting(c, "wall_chat_$id")
            c.prepareStatement("DELETE FROM settings WHERE key = ?").use { it.setString(1, "wall_chat_$id"); it.executeUpdate() }
            refs + listOfNotNull(wall?.takeIf { it.startsWith("i:") }?.split(':')?.getOrNull(1))
        }
        refs.forEach(files::delete)
        changed()
    }

    // ---------------------------------------------------------------- Plain settings (wallpapers)

    /** A local setting (never sent): null if not set. */
    fun localSetting(key: String): String? = setting(key)

    /** Sets (or with null removes) local settings in one transaction. */
    fun putLocalSettings(values: Map<String, String?>) {
        db.tx { c ->
            for ((k, v) in values) {
                if (v == null) c.prepareStatement("DELETE FROM settings WHERE key = ?").use { it.setString(1, k); it.executeUpdate() }
                else c.prepareStatement("INSERT OR REPLACE INTO settings(key, value) VALUES (?, ?)").use { it.setString(1, k); it.setString(2, v); it.executeUpdate() }
            }
        }
        changed()
    }

    /** All local settings whose key starts with [prefix]. */
    fun localSettings(prefix: String): Map<String, String> = db.tx { c ->
        c.prepareStatement("SELECT key, value FROM settings WHERE substr(key, 1, ?) = ?").use {
            it.setInt(1, prefix.length); it.setString(2, prefix)
            it.executeQuery().use { r -> buildMap { while (r.next()) put(r.getString(1), r.getString(2)) } }
        }
    }

    // ---------------------------------------------------------------- Messages

    fun messages(contactId: Long, limit: Int = 500): List<ChatMessage> = db.tx { c ->
        c.prepareStatement("SELECT * FROM (SELECT * FROM messages WHERE contact_id = ? ORDER BY timestamp DESC, id DESC LIMIT ?) ORDER BY timestamp, id").use {
            it.setLong(1, contactId); it.setInt(2, limit)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.toMessage()) } }
        }
    }

    /**
     * [replyTo]: id of a message of this chat being answered (ignored if it is not there).
     * [expireMs]: timed message (disappears that long after being read, on both sides).
     * [scheduledAt]: goes out then (state SCHEDULED until [releaseDueScheduled]).
     * In the Vault the note is simply kept (SAVED): nothing is ever sent.
     */
    fun sendText(contactId: Long, text: String, replyTo: String? = null, expireMs: Long? = null, scheduledAt: Long? = null): Boolean {
        val body = text.trim().take(PeerWire.MAX_TEXT_CHARS)
        if (body.isEmpty()) return false
        val vault = isVault(contactId)
        require(scheduledAt == null || scheduledAt <= System.currentTimeMillis() + MAX_SCHEDULE_AHEAD_MS)
        val quoted = replyTo?.takeIf { PeerWire.isValidId(it) && exists(contactId, it) }
        insert(
            contactId, UUID.randomUUID().toString(), outgoing = true, kind = "TEXT", body = body,
            state = when { vault -> "SAVED"; scheduledAt != null -> "SCHEDULED"; else -> "QUEUED" },
            expireMs = expireMs.takeUnless { vault }?.takeIf { it in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS },
            replyTo = quoted, scheduledAt = scheduledAt.takeUnless { vault },
        )
        if (!vault) saveDraft(contactId, "")
        changed()
        return true
    }

    /** A call notice in the chat, local only ("📞 Chiamata · 2:31"); [missed] = unread, as a message. */
    fun addCallNotice(contactId: Long, text: String, missed: Boolean) {
        if (contact(contactId)?.kind != "CONTACT") return
        insert(contactId, UUID.randomUUID().toString(), outgoing = !missed, kind = "NOTICE", body = text, state = if (missed) "RECEIVED" else "SAVED")
        if (missed) onIncoming(contactId)
        changed()
    }

    private fun isVault(contactId: Long): Boolean = db.tx { c ->
        c.prepareStatement("SELECT 1 FROM contacts WHERE id = ? AND kind = 'VAULT'").use { it.setLong(1, contactId); it.executeQuery().use { r -> r.next() } }
    }

    // ---------------------------------------------------------------- Vault, drafts, scheduled, edit, delete, pin, view once

    /** The Vault (created the first time): notes, photos and files that stay on this computer. */
    fun vaultId(): Long = db.tx { c ->
        c.createStatement().use { s -> s.executeQuery("SELECT id FROM contacts WHERE kind = 'VAULT' LIMIT 1").use { r -> if (r.next()) return@tx r.getLong(1) } }
        c.prepareStatement(
            // Random, unusable keys: nobody can connect "as the Vault".
            "INSERT INTO contacts(name, noise_key, onion_key, pq, created_at, status, kind) VALUES ('Cassaforte', ?, ?, 0, ?, 'ACTIVE', 'VAULT')",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use {
            it.setBytes(1, ByteArray(32).also(random::nextBytes)); it.setBytes(2, ByteArray(32)); it.setLong(3, System.currentTimeMillis())
            it.executeUpdate(); it.generatedKeys.use { k -> k.next(); k.getLong(1) }
        }
    }

    /** The Vault as a chat (for the conversation screen), if it was ever opened. */
    fun vaultChat(): ChatSummary? {
        val id = db.tx { c -> c.createStatement().use { s -> s.executeQuery("SELECT id FROM contacts WHERE kind = 'VAULT' LIMIT 1").use { r -> if (r.next()) r.getLong(1) else null } } }
            ?: return null
        return ChatSummary(contactAny(id)!!, messages(id, 1).lastOrNull(), 0)
    }

    /** Saves (blank = removes) what I was writing in this chat. */
    fun saveDraft(contactId: Long, text: String) {
        val value = text.take(PeerWire.MAX_TEXT_CHARS).takeIf { it.isNotBlank() }
        val n = db.tx { c ->
            c.prepareStatement("UPDATE contacts SET draft = ? WHERE id = ? AND COALESCE(draft, '') != COALESCE(?, '')").use {
                it.setString(1, value); it.setLong(2, contactId); it.setString(3, value); it.executeUpdate()
            }
        }
        if (n > 0) changed()
    }

    /** Scheduled messages whose time has come: queued now, dated now. Returns the chats to wake. */
    fun releaseDueScheduled(now: Long = System.currentTimeMillis()): Set<Long> {
        val due = db.tx { c ->
            val ids = c.prepareStatement("SELECT id, contact_id FROM messages WHERE state = 'SCHEDULED' AND scheduled_at <= ?").use {
                it.setLong(1, now); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1) to r.getLong(2)) } }
            }
            ids.forEach { (id, _) -> release(c, id, now) }
            ids.map { it.second }.toSet()
        }
        if (due.isNotEmpty()) changed()
        return due
    }

    /** "Send now" on a scheduled message. */
    fun sendScheduledNow(messageId: Long): Boolean {
        val ok = db.tx { c -> release(c, messageId, System.currentTimeMillis()) }
        if (ok) changed()
        return ok
    }

    private fun release(c: Connection, id: Long, now: Long): Boolean =
        c.prepareStatement("UPDATE messages SET state = 'QUEUED', timestamp = ?, scheduled_at = NULL WHERE id = ? AND state = 'SCHEDULED'").use {
            it.setLong(1, now); it.setLong(2, id); it.executeUpdate() > 0
        }

    /**
     * Edits one of my texts (or a file's caption). Not received by anyone yet (queued, scheduled,
     * in the Vault): simply replaced. Otherwise the new text is sent at the next connection.
     */
    fun editMyMessage(messageId: Long, newText: String): Boolean {
        val m = message(messageId)?.takeIf { it.outgoing && it.kind in setOf("TEXT", "FILE") && it.viewOnce == 0 } ?: return false
        if (Locations.parse(m.body) != null || Locations.parse(newText) != null) return false
        val caption = m.kind == "FILE"
        val text = (if (caption) PeerWire.caption(newText) else newText.trim().take(PeerWire.MAX_TEXT_CHARS))
            ?.takeIf { it.isNotEmpty() } ?: return false
        if (text == (if (caption) m.file?.caption else m.body)) return false
        val field = if (caption) "caption" else "body"
        val silent = m.state in setOf("QUEUED", "SCHEDULED", "SAVED")
        db.tx { c ->
            // The state is checked again: the send may have started meanwhile.
            val replaced = silent && c.prepareStatement("UPDATE messages SET $field = ? WHERE id = ? AND state = ?").use {
                it.setString(1, text); it.setLong(2, messageId); it.setString(3, m.state); it.executeUpdate() > 0
            }
            if (!replaced) c.prepareStatement("UPDATE messages SET $field = ?, edited = 1, edit_sync = 1 WHERE id = ?").use {
                it.setString(1, text); it.setLong(2, messageId); it.executeUpdate()
            }
        }
        changed()
        return true
    }

    class PendingEdit(val messageId: Long, val uuid: String, val text: String)

    fun pendingEdits(contactId: Long): List<PendingEdit> = db.tx { c ->
        c.prepareStatement(
            "SELECT id, uuid, CASE WHEN kind = 'FILE' THEN caption ELSE body END FROM messages " +
                "WHERE contact_id = ? AND outgoing = 1 AND edit_sync = 1 AND state NOT IN ('QUEUED', 'SCHEDULED') LIMIT 200"
        ).use {
            it.setLong(1, contactId)
            it.executeQuery().use { r -> buildList { while (r.next()) r.getString(3)?.let { t -> add(PendingEdit(r.getLong(1), r.getString(2), t)) } } }
        }
    }

    /** Sent. If the text changed again in the meantime, it stays to be sent. */
    fun markEditSent(e: PendingEdit) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET edit_sync = 0 WHERE id = ? AND CASE WHEN kind = 'FILE' THEN caption ELSE body END = ?").use {
            it.setLong(1, e.messageId); it.setString(2, e.text); it.executeUpdate()
        }
    }

    /** Deleted from this computer only (a received one can't come back: tombstone). */
    fun deleteForMe(messageId: Long) {
        db.tx { c ->
            val m = c.prepareStatement("SELECT contact_id, uuid, outgoing, file_ref FROM messages WHERE id = ?").use {
                it.setLong(1, messageId); it.executeQuery().use { r -> if (r.next()) arrayOf<Any?>(r.getLong(1), r.getString(2), r.getInt(3), r.getString(4)) else null }
            } ?: return@tx
            if (m[2] == 0) c.prepareStatement("INSERT OR IGNORE INTO tombstones(contact_id, uuid, created_at) VALUES (?, ?, ?)").use {
                it.setLong(1, m[0] as Long); it.setString(2, m[1] as String); it.setLong(3, System.currentTimeMillis()); it.executeUpdate()
            }
            c.prepareStatement("DELETE FROM messages WHERE id = ?").use { it.setLong(1, messageId); it.executeUpdate() }
            files.delete(m[3] as String?)
        }
        changed()
    }

    /**
     * One of my messages deleted for everyone (1:1). Still queued or scheduled: it never left, simply
     * deleted. Otherwise the contact is told at the next connection and a notice stays here.
     */
    fun deleteForEveryone(messageId: Long): Boolean {
        val m = message(messageId)?.takeIf { it.outgoing && it.kind != "NOTICE" } ?: return false
        if (m.state in setOf("QUEUED", "SCHEDULED", "SAVED")) { deleteForMe(messageId); return true }
        db.tx { c ->
            enqueueControl(c, m.contactId, PeerWire.DELETE, JSONObject().put("id", m.uuid))
            c.prepareStatement(
                "UPDATE messages SET kind = 'NOTICE', body = ?, edited = 0, edit_sync = 0, expire_ms = NULL, expires_at = NULL, reply_to = NULL, " +
                    "my_reaction = NULL, peer_reaction = NULL, reaction_sync = 0, starred = 0, view_once = 0, " +
                    "file_name = NULL, file_mime = NULL, file_size = NULL, file_sha = NULL, file_ref = NULL, file_key = NULL, file_state = NULL, caption = NULL WHERE id = ?"
            ).use { it.setString(1, NOTICE_I_DELETED); it.setLong(2, messageId); it.executeUpdate() }
        }
        files.delete(m.file?.ref)
        changed()
        return true
    }

    /** A frame for this contact at its next connection (the same outbox the groups use). */
    private fun enqueueControl(c: Connection, contactId: Long, type: Byte, payload: JSONObject) {
        c.prepareStatement("INSERT INTO group_outbox(peer_id, type, payload, created_at) VALUES (?, ?, ?, ?)").use {
            it.setLong(1, contactId); it.setInt(2, type.toInt()); it.setString(3, payload.toString()); it.setLong(4, System.currentTimeMillis()); it.executeUpdate()
        }
    }

    // ---------------------------------------------------------------- Storage

    enum class FileKind(val where: String) {
        ALL("1 = 1"),
        PHOTOS("file_mime LIKE 'image/%'"),
        VIDEOS("file_mime LIKE 'video/%'"),
        VOICE("file_mime LIKE 'audio/%'"),
        OTHER("file_mime NOT LIKE 'image/%' AND file_mime NOT LIKE 'video/%' AND file_mime NOT LIKE 'audio/%'"),
    }

    class ChatUsage(val contactId: Long, val name: String, val count: Int, val bytes: Long)

    class Usage(val database: Long, val byKind: Map<FileKind, Pair<Int, Long>>, val perChat: List<ChatUsage>)

    /** What the attachments kept here take, by kind and by chat (biggest first). */
    fun usage(): Usage = db.tx { c ->
        val base = "kind = 'FILE' AND file_ref IS NOT NULL"
        val byKind = FileKind.entries.filter { it != FileKind.ALL }.associateWith { k ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*), COALESCE(SUM(file_size), 0) FROM messages WHERE $base AND ${k.where}").use { r -> r.next(); r.getInt(1) to r.getLong(2) }
            }
        }
        val perChat = c.createStatement().use { s ->
            s.executeQuery(
                "SELECT m.contact_id, k.name, COUNT(*), SUM(m.file_size) FROM messages m JOIN contacts k ON k.id = m.contact_id " +
                    "WHERE m.kind = 'FILE' AND m.file_ref IS NOT NULL AND k.hidden = 0 GROUP BY m.contact_id ORDER BY SUM(m.file_size) DESC"
            ).use { r -> buildList { while (r.next()) add(ChatUsage(r.getLong(1), r.getString(2), r.getInt(3), r.getLong(4))) } }
        }
        val dbBytes = c.createStatement().use { s ->
            s.executeQuery("PRAGMA page_count").use { r -> r.next(); r.getLong(1) } *
                s.executeQuery("PRAGMA page_size").use { r -> r.next(); r.getLong(1) }
        }
        Usage(dbBytes, byKind, perChat)
    }

    /**
     * Frees space: the matching attachments are deleted (file and key); the messages stay, marked
     * as removed, so chats and group chains keep their shape. "View once" photos and files still
     * being sent or received are left alone. Returns how many and how many bytes.
     */
    fun deleteAttachments(kind: FileKind, olderThanMs: Long? = null, contactId: Long? = null, now: Long = System.currentTimeMillis()): Pair<Int, Long> {
        val where = "kind = 'FILE' AND file_ref IS NOT NULL AND view_once = 0 AND file_state IN ('DONE', 'READY') " +
            "AND state NOT IN ('QUEUED', 'SCHEDULED') AND ${kind.where}" +
            (if (olderThanMs != null) " AND timestamp < ${now - olderThanMs}" else "") +
            (if (contactId != null) " AND contact_id = $contactId" else "")
        val result = db.tx { c ->
            val rows = c.createStatement().use { s ->
                s.executeQuery("SELECT id, file_ref, file_size FROM messages WHERE $where").use { r -> buildList { while (r.next()) add(Triple(r.getLong(1), r.getString(2), r.getLong(3))) } }
            }
            c.prepareStatement("UPDATE messages SET file_state = 'DELETED', file_ref = NULL, file_key = NULL WHERE id = ?").use { st ->
                rows.forEach { st.setLong(1, it.first); st.addBatch() }
                st.executeBatch()
            }
            rows
        }
        result.forEach { files.delete(it.second) }
        if (result.isNotEmpty()) changed()
        return result.size to result.sumOf { it.third }
    }

    /** Frames waiting for [contactId] (type, JSON): for the tests. */
    internal fun outboxFor(contactId: Long): List<Pair<Byte, String>> = db.tx { c ->
        c.prepareStatement("SELECT type, payload FROM group_outbox WHERE peer_id = ? ORDER BY id").use {
            it.setLong(1, contactId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getInt(1).toByte() to r.getString(2)) } }
        }
    }

    /** Message pinned at the top of the chat ([uuid] null = removed): both sides see it. */
    fun setPinnedMessage(contactId: Long, uuid: String?) {
        if (uuid != null && !exists(contactId, uuid)) return
        val vault = isVault(contactId)
        update("UPDATE contacts SET pinned_msg = ?, pin_sync = ? WHERE id = ? AND kind IN ('CONTACT', 'VAULT')") {
            it.setString(1, uuid); it.setInt(2, if (vault) 0 else 1); it.setLong(3, contactId)
        }
    }

    /** My pin still to send: (uuid or "" = removed), or null. */
    fun pendingPin(contactId: Long): String? = db.tx { c ->
        c.prepareStatement("SELECT pinned_msg FROM contacts WHERE id = ? AND pin_sync = 1").use {
            it.setLong(1, contactId); it.executeQuery().use { r -> if (r.next()) r.getString(1).orEmpty() else null }
        }
    }

    fun markPinSent(contactId: Long, sent: String) = db.tx { c ->
        c.prepareStatement("UPDATE contacts SET pin_sync = 0 WHERE id = ? AND COALESCE(pinned_msg, '') = ?").use {
            it.setLong(1, contactId); it.setString(2, sent); it.executeUpdate()
        }
    }

    /** The contact pinned (or unpinned) a message in our chat: only one of this chat. */
    fun incomingPin(contactId: Long, uuid: String?) {
        if (uuid != null && !exists(contactId, uuid)) return
        update("UPDATE contacts SET pinned_msg = ?, pin_sync = 0 WHERE id = ? AND kind = 'CONTACT'") { it.setString(1, uuid); it.setLong(2, contactId) }
    }

    /**
     * I opened (and closed) a "view once" photo: the file is deleted, the bubble stays as
     * "opened". With read receipts on, the sender is told (their copy goes too).
     */
    fun markViewOnceOpened(messageId: Long) {
        val m = message(messageId)?.takeIf { !it.outgoing && it.viewOnce == 1 } ?: return
        val receipts = readReceipts()
        db.tx { c ->
            c.prepareStatement("UPDATE messages SET view_once = 2, file_ref = NULL, file_key = NULL, file_state = 'OPENED' WHERE id = ?").use {
                it.setLong(1, messageId); it.executeUpdate()
            }
            if (receipts) enqueueControl(c, m.contactId, PeerWire.VIEW_ONCE_OPENED, JSONObject().put("id", m.uuid))
        }
        files.delete(m.file?.ref)
        changed()
    }

    /** The contact opened my "view once": my encrypted copy is no longer needed. */
    fun incomingViewOnceOpened(contactId: Long, uuid: String) {
        val ref = db.tx { c ->
            val row = c.prepareStatement("SELECT id, file_ref FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND view_once = 1").use {
                it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getString(2) else null }
            } ?: return@tx null
            c.prepareStatement("UPDATE messages SET view_once = 3, file_ref = NULL, file_key = NULL WHERE id = ?").use { it.setLong(1, row.first); it.executeUpdate() }
            row.second ?: ""
        } ?: return
        files.delete(ref.ifEmpty { null })
        changed()
    }

    private fun exists(contactId: Long, uuid: String): Boolean = db.tx { c ->
        c.prepareStatement("SELECT 1 FROM messages WHERE contact_id = ? AND uuid = ? AND kind != 'NOTICE'").use {
            it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> r.next() }
        }
    }

    // ---------------------------------------------------------------- Reactions

    /** Our reaction to a message (null = removed), sent at the next connection. */
    fun setReaction(messageId: Long, emoji: String?) {
        // Any emoji, as on the phone (its picker); the same checks as a received one.
        val e = PeerWire.ownReaction(emoji)
        db.tx { c ->
            c.prepareStatement("UPDATE messages SET my_reaction = ?, reaction_sync = 1 WHERE id = ? AND kind != 'NOTICE'").use {
                it.setString(1, e); it.setLong(2, messageId); it.executeUpdate()
            }
        }
        changed()
    }

    fun pendingReactions(contactId: Long): List<PendingReaction> = db.tx { c ->
        c.prepareStatement("SELECT id, uuid, my_reaction FROM messages WHERE contact_id = ? AND reaction_sync = 1 LIMIT 200").use {
            it.setLong(1, contactId)
            it.executeQuery().use { r -> buildList { while (r.next()) add(PendingReaction(r.getLong(1), r.getString(2), r.getString(3))) } }
        }
    }

    /** Sent. If the user changed it in the meantime, it stays to be sent. */
    fun markReactionSent(r: PendingReaction) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET reaction_sync = 0 WHERE id = ? AND COALESCE(my_reaction, '') = ?").use {
            it.setLong(1, r.messageId); it.setString(2, r.emoji.orEmpty()); it.executeUpdate()
        }
    }

    /** The contact's reaction (one per message, the last one wins; null = removed). */
    fun incomingReaction(contactId: Long, uuid: String, emoji: String?) {
        val n = db.tx { c ->
            c.prepareStatement("UPDATE messages SET peer_reaction = ? WHERE contact_id = ? AND uuid = ? AND kind != 'NOTICE'").use {
                it.setString(1, emoji); it.setLong(2, contactId); it.setString(3, uuid); it.executeUpdate()
            }
        }
        if (n > 0) changed()
    }

    // ---------------------------------------------------------------- Read receipts

    /** Off by default: the contact learns that a message was read only if the user opts in. */
    fun readReceipts(): Boolean = setting("read_receipts") == "1"

    /** Turning them off also drops the receipts not sent yet; turning them on never sends old ones. */
    fun setReadReceipts(on: Boolean) {
        db.tx { c ->
            c.prepareStatement("INSERT OR REPLACE INTO settings(key, value) VALUES ('read_receipts', ?)").use { it.setString(1, if (on) "1" else "0"); it.executeUpdate() }
            if (!on) c.createStatement().use { it.executeUpdate("UPDATE messages SET read_sent = 0 WHERE read_sent = 1") }
        }
        changed()
    }

    fun pendingReceipts(contactId: Long): List<String> = db.tx { c ->
        c.prepareStatement("SELECT uuid FROM messages WHERE contact_id = ? AND outgoing = 0 AND read_sent = 1 LIMIT ${PeerWire.READ_BATCH}").use {
            it.setLong(1, contactId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    fun markReceiptsSent(contactId: Long, uuids: List<String>) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET read_sent = 2 WHERE contact_id = ? AND uuid = ? AND read_sent = 1").use { st ->
            for (u in uuids) { st.setLong(1, contactId); st.setString(2, u); st.addBatch() }
            st.executeBatch()
        }
    }

    // ---------------------------------------------------------------- Profile photos

    /** My photo as sent to contacts: version (0 = never set) and JPEG (null = removed). */
    fun myPhoto(): Pair<Long, ByteArray?> =
        (setting("my_photo_ts")?.toLongOrNull() ?: 0L) to setting("my_photo")?.takeIf { it.isNotEmpty() }?.let { PeerWire.unb64(it) }

    /** New photo ([jpeg] already compacted by ProfilePhoto) or null to remove it; every contact is told. */
    fun setMyPhoto(jpeg: ByteArray?) {
        require(jpeg == null || jpeg.size <= PeerWire.MAX_PHOTO_BYTES)
        db.tx { c ->
            val ts = maxOf(System.currentTimeMillis(), (setting(c, "my_photo_ts")?.toLongOrNull() ?: 0L) + 1)
            for ((k, v) in listOf("my_photo" to (jpeg?.let(PeerWire::b64) ?: ""), "my_photo_ts" to ts.toString())) {
                c.prepareStatement("INSERT OR REPLACE INTO settings(key, value) VALUES (?, ?)").use { it.setString(1, k); it.setString(2, v); it.executeUpdate() }
            }
            c.createStatement().use { it.executeUpdate("UPDATE contacts SET profile_push = 1 WHERE kind = 'CONTACT' AND status = 'ACTIVE' AND blocked = 0") }
        }
        changed()
    }

    fun profilePush(contactId: Long): Boolean = db.tx { c ->
        c.prepareStatement("SELECT profile_push FROM contacts WHERE id = ?").use { it.setLong(1, contactId); it.executeQuery().use { r -> r.next() && r.getInt(1) == 1 } }
    }

    fun profilePushDone(contactId: Long) = db.tx { c ->
        c.prepareStatement("UPDATE contacts SET profile_push = 0 WHERE id = ?").use { it.setLong(1, contactId); it.executeUpdate() }
    }

    /** Version of the contact's photo I have (what I tell them in {h}). */
    fun peerPhotoTs(contactId: Long): Long = db.tx { c ->
        c.prepareStatement("SELECT photo_ts FROM contacts WHERE id = ?").use { it.setLong(1, contactId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L } }
    }

    /**
     * The contact's photo ([image] already decoded and re-encoded by ProfilePhoto, null = removed).
     * Only from real, active, unblocked contacts, only if newer; versions are never in the future.
     */
    fun incomingPhoto(contactId: Long, ts: Long, image: ByteArray?): Boolean {
        val t = ts.coerceAtMost(System.currentTimeMillis())
        val ok = db.tx { c ->
            c.prepareStatement(
                "UPDATE contacts SET photo = ?, photo_ts = ? WHERE id = ? AND kind = 'CONTACT' AND status = 'ACTIVE' AND blocked = 0 AND photo_ts < ?"
            ).use { it.setBytes(1, image); it.setLong(2, t); it.setLong(3, contactId); it.setLong(4, t); it.executeUpdate() > 0 }
        }
        if (ok) changed()
        return ok
    }

    fun contactPhoto(contactId: Long): ByteArray? = db.tx { c ->
        // A contact's photo, or a group's (set by its admins); never a hidden group peer's.
        c.prepareStatement("SELECT photo FROM contacts WHERE id = ? AND kind IN ('CONTACT', 'GROUP')").use { it.setLong(1, contactId); it.executeQuery().use { r -> if (r.next()) r.getBytes(1) else null } }
    }

    private fun setting(c: Connection, key: String): String? =
        c.prepareStatement("SELECT value FROM settings WHERE key = ?").use {
            it.setString(1, key); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
        }

    private fun setting(key: String): String? = db.tx { c ->
        c.prepareStatement("SELECT value FROM settings WHERE key = ?").use {
            it.setString(1, key); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
        }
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
    fun onRead(contactId: Long, uuids: List<String>) {
        updateOutgoing(contactId, uuids, "READ", "('QUEUED', 'SENT', 'DELIVERED')")
        // My timed messages just read: my copy starts its countdown too (gone on both sides together).
        if (uuids.isEmpty()) return
        db.tx { c ->
            c.prepareStatement(
                "UPDATE messages SET expires_at = ? + expire_ms WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL"
            ).use { st ->
                val now = System.currentTimeMillis()
                for (u in uuids) { st.setLong(1, now); st.setLong(2, contactId); st.setString(3, u); st.addBatch() }
                st.executeBatch()
            }
        }
    }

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
    fun incomingText(contactId: Long, uuid: String, body: String, expireMs: Long?, viewOnce: Boolean, replyTo: String? = null): Boolean {
        val inserted = if (viewOnce) {
            insert(contactId, uuid, outgoing = false, kind = "NOTICE", body = NOTICE_VIEW_ONCE, state = "RECEIVED")
        } else {
            insert(contactId, uuid, outgoing = false, kind = "TEXT", body = body, state = "RECEIVED",
                expireMs = expireMs?.takeIf { it in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS }, replyTo = replyTo)
        }
        if (inserted) changed()
        return inserted
    }

    /** The contact edited one of their texts, or a file's caption (as the phone sends it). */
    fun incomingEdit(contactId: Long, uuid: String, body: String) = db.tx { c ->
        // A location can't be edited, nor a text turned into one (the point is what was shared).
        if (Locations.parse(body) == null) c.prepareStatement(
            "UPDATE messages SET body = ?, edited = 1 WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'TEXT' AND substr(body, 1, 2) != ?",
        ).use {
            it.setString(1, body); it.setLong(2, contactId); it.setString(3, uuid); it.setString(4, LOCATION_PREFIX); it.executeUpdate()
        }
        PeerWire.caption(body)?.let { cap ->
            c.prepareStatement("UPDATE messages SET caption = ?, edited = 1 WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'FILE' AND view_once = 0").use {
                it.setString(1, cap); it.setLong(2, contactId); it.setString(3, uuid); it.executeUpdate()
            }
        }
    }.also { changed() }

    /**
     * The author deleted one of THEIR messages for everyone: removed (secure_delete overwrites
     * it) and a notice left. If it has not arrived yet, a bounded tombstone keeps it out.
     */
    fun incomingDelete(contactId: Long, uuid: String) = db.tx { c ->
        val refs = fileRefs(c, "contact_id = ? AND uuid = ? AND outgoing = 0") { it.setLong(1, contactId); it.setString(2, uuid) }
        val n = c.prepareStatement(
            "UPDATE messages SET kind = 'NOTICE', body = ?, edited = 0, expire_ms = NULL, expires_at = NULL, reply_to = NULL, " +
                "my_reaction = NULL, peer_reaction = NULL, reaction_sync = 0, " +
                "file_name = NULL, file_mime = NULL, file_size = NULL, file_sha = NULL, file_ref = NULL, file_key = NULL, file_state = NULL, caption = NULL " +
                "WHERE contact_id = ? AND uuid = ? AND outgoing = 0"
        ).use {
            it.setString(1, NOTICE_DELETED); it.setLong(2, contactId); it.setString(3, uuid); it.executeUpdate()
        }
        refs.forEach(files::delete)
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
        val receipts = readReceipts()
        val n = db.tx { c ->
            val now = System.currentTimeMillis()
            // Read receipts only if opted in, never for local notices (view once, deleted).
            // (Group messages have their own receipts: GroupStore.markSeen.)
            if (receipts) c.prepareStatement("UPDATE messages SET read_sent = 1 WHERE contact_id = ? AND outgoing = 0 AND state = 'RECEIVED' AND kind != 'NOTICE' AND read_sent = 0 AND sender_id IS NULL").use {
                it.setLong(1, contactId); it.executeUpdate()
            }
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
            // My timed messages whose read receipt never came (receipts off on their side): gone anyway after a while.
            c.prepareStatement("UPDATE messages SET expires_at = ? WHERE outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL AND state != 'SCHEDULED' AND timestamp < ?").use {
                it.setLong(1, now); it.setLong(2, now - TIMED_SENDER_MAX_MS); it.executeUpdate()
            }
            // My "view once" never opened (or opened without telling me): my copy goes after a while.
            fileRefs(c, "outgoing = 1 AND view_once = 1 AND timestamp < ?") { it.setLong(1, now - VIEW_ONCE_KEEP_MS) }.forEach(files::delete)
            c.prepareStatement("UPDATE messages SET view_once = 2, file_ref = NULL, file_key = NULL WHERE outgoing = 1 AND view_once = 1 AND timestamp < ?").use {
                it.setLong(1, now - VIEW_ONCE_KEEP_MS); it.executeUpdate()
            }
            fileRefs(c, "expires_at IS NOT NULL AND expires_at <= ?") { it.setLong(1, now) }.forEach(files::delete)
            c.prepareStatement("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?").use { it.setLong(1, now); it.executeUpdate() }
        }
        if (n > 0) changed()
    }

    fun unreadTotal(): Int = db.tx { c ->
        c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM messages WHERE outgoing = 0 AND state = 'RECEIVED'").use { it.next(); it.getInt(1) } }
    }

    private fun insert(
        contactId: Long, uuid: String, outgoing: Boolean, kind: String, body: String, state: String, expireMs: Long? = null,
        replyTo: String? = null, scheduledAt: Long? = null,
    ): Boolean = db.tx { c ->
        if (!outgoing) {
            val tomb = c.prepareStatement("SELECT 1 FROM tombstones WHERE contact_id = ? AND uuid = ?").use {
                it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> r.next() }
            }
            if (tomb) return@tx false
        }
        // (files are inserted by incomingFileOffer / sendFile)
        c.prepareStatement(
            "INSERT OR IGNORE INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, expire_ms, reply_to, scheduled_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ).use {
            it.setString(1, uuid); it.setLong(2, contactId); it.setInt(3, if (outgoing) 1 else 0); it.setString(4, kind)
            // A scheduled message is dated when it goes out (it shows at its time meanwhile).
            it.setString(5, body); it.setLong(6, scheduledAt ?: System.currentTimeMillis()); it.setString(7, state)
            if (expireMs != null) it.setLong(8, expireMs) else it.setNull(8, java.sql.Types.INTEGER)
            it.setString(9, replyTo?.takeIf(PeerWire::isValidId))
            if (scheduledAt != null) it.setLong(10, scheduledAt) else it.setNull(10, java.sql.Types.INTEGER)
            it.executeUpdate() > 0
        }
    }

    private fun ResultSet.toContact() = Contact(
        id = getLong("id"), name = getString("name"), noiseKey = getBytes("noise_key"), onionKey = getBytes("onion_key"),
        active = getString("status") == "ACTIVE", inviteToken = getBytes("invite_token"), pq = getInt("pq") == 1,
        lastSeen = getLong("last_seen").takeIf { !wasNull() }, kind = getString("kind"),
        photoTs = if (getBytes("photo") != null) getLong("photo_ts") else 0L,
        verified = getString("verified") != "NONE", blocked = getInt("blocked") == 1,
        archived = getInt("archived") == 1, pinned = getInt("pinned") == 1,
        mutedUntil = getLong("muted_until"), notes = getString("notes"), hidden = getInt("hidden") == 1,
        pinnedMsg = getString("pinned_msg"), draft = getString("draft"), callsOff = getInt("calls_off") == 1,
    )

    /** One message by its row id. */
    internal fun message(id: Long): ChatMessage? = db.tx { c ->
        c.prepareStatement("SELECT * FROM messages WHERE id = ?").use { it.setLong(1, id); it.executeQuery().use { r -> if (r.next()) r.toMessage() else null } }
    }

    private fun ResultSet.toMessage() = ChatMessage(
        id = getLong("id"), uuid = getString("uuid"), outgoing = getInt("outgoing") == 1, kind = getString("kind"),
        body = getString("body"), timestamp = getLong("timestamp"), state = getString("state"), edited = getInt("edited") == 1,
        expiresAt = getLong("expires_at").takeIf { !wasNull() },
        replyTo = getString("reply_to"), myReaction = getString("my_reaction"), peerReaction = getString("peer_reaction"),
        senderName = getString("sender_name"),
        starred = getInt("starred") == 1, contactId = getLong("contact_id"),
        viewOnce = getInt("view_once"), scheduledAt = getLong("scheduled_at").takeIf { !wasNull() },
        expireMs = getLong("expire_ms").takeIf { !wasNull() },
        file = if (getString("kind") != "FILE") null else FileInfo(
            name = getString("file_name"), mime = getString("file_mime"), size = getLong("file_size"), sha = getBytes("file_sha"),
            state = getString("file_state"), ref = getString("file_ref"), key = getBytes("file_key"), caption = getString("caption"),
        ),
    )

    // ---------------------------------------------------------------- Files

    /**
     * A file announced by the contact. Name and MIME are already sanitized / inferred locally.
     * "View once" files are never downloaded or stored (a local notice instead). Returns null if
     * it was a duplicate, else whether it is downloaded automatically.
     */
    fun incomingFileOffer(
        contactId: Long, uuid: String, name: String, mime: String, size: Long, sha: ByteArray,
        caption: String?, expireMs: Long?, viewOnce: Boolean, auto: Boolean, replyTo: String? = null,
    ): Boolean? {
        // "View once": photos open here once (then deleted); videos can't be played on the computer.
        if (viewOnce && !viewOnceOpenable(mime)) return if (insert(contactId, uuid, false, "NOTICE", NOTICE_VIEW_ONCE, "RECEIVED")) { changed(); false } else null
        val ok = db.tx { c ->
            if (isTombstoned(c, contactId, uuid)) return@tx false
            c.prepareStatement(
                "INSERT OR IGNORE INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, expire_ms, file_name, file_mime, file_size, file_sha, file_state, caption, reply_to, view_once) " +
                    "VALUES (?, ?, 0, 'FILE', '', ?, 'RECEIVED', ?, ?, ?, ?, ?, ?, ?, ?, ${if (viewOnce) 1 else 0})"
            ).use {
                it.setString(1, uuid); it.setLong(2, contactId); it.setLong(3, System.currentTimeMillis())
                val x = expireMs?.takeIf { e -> e in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS }
                if (x != null) it.setLong(4, x) else it.setNull(4, java.sql.Types.INTEGER)
                it.setString(5, name); it.setString(6, mime); it.setLong(7, size); it.setBytes(8, sha)
                it.setString(9, if (auto) "REQUESTED" else "OFFERED"); it.setString(10, caption)
                it.setString(11, replyTo?.takeIf(PeerWire::isValidId))
                it.executeUpdate() > 0
            }
        }
        if (!ok) return null
        changed()
        return auto
    }

    fun contactOf(messageId: Long): Long? = db.tx { c ->
        c.prepareStatement("SELECT contact_id FROM messages WHERE id = ?").use {
            it.setLong(1, messageId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
        }
    }

    /** The user asked to download (or retry) an announced file. */
    fun requestDownload(messageId: Long) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET file_state = 'REQUESTED' WHERE id = ? AND outgoing = 0 AND kind = 'FILE' AND file_state IN ('OFFERED', 'FAILED')").use {
            it.setLong(1, messageId); it.executeUpdate()
        }
    }.also { changed() }

    fun downloadRequests(contactId: Long): List<String> = db.tx { c ->
        c.prepareStatement("SELECT uuid FROM messages WHERE contact_id = ? AND outgoing = 0 AND kind = 'FILE' AND file_state = 'REQUESTED'").use {
            it.setLong(1, contactId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    /** Data is accepted only for a file we requested, with the size and hash it was announced with. */
    fun beginIncomingFile(contactId: Long, uuid: String, size: Long, sha: ByteArray): FileSlot? = db.tx { c ->
        c.prepareStatement("SELECT id, file_size, file_sha FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'FILE' AND file_state = 'REQUESTED'").use {
            it.setLong(1, contactId); it.setString(2, uuid)
            it.executeQuery().use { r ->
                if (!r.next()) return@tx null
                val slot = FileSlot(r.getLong(1), r.getLong(2), r.getBytes(3))
                slot.takeIf { s -> s.size == size && java.security.MessageDigest.isEqual(s.sha, sha) }
            }
        }
    }

    fun completeIncomingFile(messageId: Long, ref: String, key: ByteArray) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET file_state = 'DONE', file_ref = ?, file_key = ? WHERE id = ? AND file_state = 'REQUESTED'").use {
            it.setString(1, ref); it.setBytes(2, key); it.setLong(3, messageId); it.executeUpdate() > 0
        }
    }.also { changed() }

    fun failIncomingFile(messageId: Long) = db.tx { c ->
        c.prepareStatement("UPDATE messages SET file_state = 'FAILED' WHERE id = ? AND file_state = 'REQUESTED'").use { it.setLong(1, messageId); it.executeUpdate() }
    }.also { changed() }

    /** One of our files, already encrypted in the AttachmentStore, queued for its announcement. */
    fun sendFile(
        contactId: Long, ref: String, key: ByteArray, name: String, mime: String, size: Long, sha: ByteArray,
        caption: String? = null, expireMs: Long? = null, viewOnce: Boolean = false,
    ) {
        val vault = isVault(contactId)
        // "View once" only for photos, as on the phone (and never in the Vault).
        val once = viewOnce && !vault && viewOnceOpenable(mime)
        db.tx { c ->
            c.prepareStatement(
                "INSERT INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, file_name, file_mime, file_size, file_sha, file_ref, file_key, file_state, caption, expire_ms, view_once) " +
                    "VALUES (?, ?, 1, 'FILE', '', ?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?, ?, ?)"
            ).use {
                it.setString(1, UUID.randomUUID().toString()); it.setLong(2, contactId); it.setLong(3, System.currentTimeMillis())
                it.setString(4, if (vault) "SAVED" else "QUEUED")
                it.setString(5, name); it.setString(6, mime); it.setLong(7, size); it.setBytes(8, sha); it.setString(9, ref); it.setBytes(10, key)
                it.setString(11, PeerWire.caption(caption))
                val x = expireMs.takeUnless { vault }?.takeIf { e -> e in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS }
                if (x != null) it.setLong(12, x) else it.setNull(12, java.sql.Types.INTEGER)
                it.setInt(13, if (once) 1 else 0)
                it.executeUpdate()
            }
        }
        changed()
    }

    /** Our file the contact asked for (only ours, only in this chat). */
    fun outgoingFile(contactId: Long, uuid: String): ChatMessage? = db.tx { c ->
        c.prepareStatement("SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND kind = 'FILE' AND file_state = 'READY'").use {
            it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.toMessage() else null }
        }
    }

    private fun fileRefs(c: Connection, where: String, bind: (java.sql.PreparedStatement) -> Unit): List<String> =
        c.prepareStatement("SELECT file_ref FROM messages WHERE file_ref IS NOT NULL AND $where").use {
            bind(it); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }

    private fun isTombstoned(c: Connection, contactId: Long, uuid: String) =
        c.prepareStatement("SELECT 1 FROM tombstones WHERE contact_id = ? AND uuid = ?").use {
            it.setLong(1, contactId); it.setString(2, uuid); it.executeQuery().use { r -> r.next() }
        }

    companion object {
        const val INVITE_VALIDITY_MS = 48L * 60 * 60 * 1000
        /** As the phone: up to 4 chats pinned at the top. */
        const val MAX_PINNED = 4
        const val MAX_NOTES = 2000
        private const val TOMBSTONE_KEEP_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_TOMBSTONES = 500
        const val NOTICE_VIEW_ONCE = "Contenuto \"visualizza una volta\": sul computer non si può aprire."
        /** "View once" files the computer can open: photos (pure-Java decoder) and videos (sandboxed player). */
        fun viewOnceOpenable(mime: String) = mime.startsWith("image/") || mime in setOf("video/mp4", "video/quicktime", "video/3gpp")
        const val NOTICE_DELETED = "Messaggio eliminato"
        const val NOTICE_I_DELETED = "Hai eliminato questo messaggio"
        /** Same values as the phone (TuIoRepository). */
        const val TIMED_SENDER_MAX_MS = 30L * 24 * 60 * 60 * 1000
        const val VIEW_ONCE_KEEP_MS = 14L * 24 * 60 * 60 * 1000
        const val MAX_SCHEDULE_AHEAD_MS = 366L * 24 * 60 * 60 * 1000
        /** The invisible start of a location message (see [Locations]). */
        private const val LOCATION_PREFIX = "⁣⁡"
    }
}
