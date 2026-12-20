package app.kumo.desktop.peer

import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.MessageDb
import com.example.tuio.data.Mentions
import com.google.crypto.tink.subtle.Ed25519Verify
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.util.UUID

class GroupInvite(
    val id: Long, val gid: ByteArray, val fromId: Long, val fromName: String,
    val groupName: String, val members: Int, val receivedAt: Long, val accepted: Boolean,
)

class GroupMember(
    val key: ByteArray, val onion: ByteArray, val name: String, val admin: Boolean,
    val joinedAt: Long, val signKey: ByteArray?, val isMe: Boolean,
)

class GroupInfo(val id: Long, val gid: ByteArray, val name: String, val epoch: Long, val state: String, val members: List<GroupMember>) {
    val isActive get() = state == ACTIVE
    val iAmAdmin get() = isActive && members.any { it.isMe && it.admin }

    companion object {
        const val ACTIVE = "ACTIVE"
        const val LEFT = "LEFT"
        const val REMOVED = "REMOVED"
    }
}

/** A group message just saved: its chat, its row and the chain links we are missing. */
class GroupIncoming(val groupId: Long, val messageId: Long, val missing: List<String>)

/** Reply to GROUP_HAVE: my relayable messages they lack, and the request for those I lack. */
class SyncReply(val send: List<Long>, val want: JSONObject?)

/**
 * Groups of the desktop account, wire-compatible with the phones' GroupManager (same frames,
 * same signed chain, same rules). The desktop takes part as a member, or creates and runs groups as admin.
 *
 * Trust rules (as on the phone):
 * - the member list is accepted only from an admin of the current list (newer epoch) or, the first
 *   time, from the contact whose invite I accepted;
 * - a group message must be delivered by a member and written by a member; if it was relayed by
 *   someone else, the author's Ed25519 signature is mandatory; a present but wrong signature drops
 *   it;
 * - reactions, edits, deletions, read receipts come only directly from the member concerned.
 * Everything from the network is bounded (members, ids, links, invites) and bound to SQL only as
 * parameters.
 */
class GroupStore(private val db: MessageDb, private val store: PeerStore, private val identity: DesktopIdentity) {
    private val random = SecureRandom()
    private val myKey: ByteArray get() = identity.noise.publicKey

    // ================================================================ Reading

    fun group(groupId: Long): GroupInfo? = db.tx { loadGroup(it, groupId) }

    /** The contact rows of the group's other members (empty if it is not an active group). */
    fun peers(groupId: Long): List<Long> = db.tx { c -> if (isActive(c, groupId)) peerIds(c, groupId) else emptyList() }

    fun invites(): List<GroupInvite> = db.tx { c ->
        c.prepareStatement(
            "SELECT i.id, i.gid, i.from_id, k.name, i.name, i.members, i.received_at, i.accepted FROM group_invites i " +
                "JOIN contacts k ON k.id = i.from_id WHERE k.blocked = 0 ORDER BY i.received_at DESC"
        ).use { st ->
            st.executeQuery().use { r ->
                buildList {
                    while (r.next()) add(GroupInvite(r.getLong(1), r.getBytes(2), r.getLong(3), r.getString(4), r.getString(5),
                        r.getInt(6), r.getLong(7), r.getInt(8) == 1))
                }
            }
        }
    }

    /** Mention references (see Mentions) → the names shown here. */
    fun mentionNames(groupId: Long): Map<String, String> = db.tx { c ->
        members(c, groupId).associate { Mentions.id(it.key) to (if (it.isMe) identity.name else displayName(c, it)) }
    }

    /** Everyone's reactions to the group's messages (message id → emoji), mine excluded. */
    fun reactions(groupId: Long): Map<Long, List<String>> = db.tx { c ->
        c.prepareStatement("SELECT r.message_id, r.emoji FROM group_reactions r JOIN messages m ON m.id = r.message_id WHERE m.contact_id = ?").use {
            it.setLong(1, groupId)
            it.executeQuery().use { r -> buildMap<Long, MutableList<String>> { while (r.next()) getOrPut(r.getLong(1)) { mutableListOf() }.add(r.getString(2)) } }
        }
    }

    private fun loadGroup(c: Connection, groupId: Long): GroupInfo? {
        val row = c.prepareStatement("SELECT g.gid, g.epoch, g.state, k.name FROM chat_groups g JOIN contacts k ON k.id = g.contact_id WHERE g.contact_id = ?").use {
            it.setLong(1, groupId)
            it.executeQuery().use { r -> if (r.next()) arrayOf<Any>(r.getBytes(1), r.getLong(2), r.getString(3), r.getString(4)) else null }
        } ?: return null
        return GroupInfo(groupId, row[0] as ByteArray, row[3] as String, row[1] as Long, row[2] as String, members(c, groupId))
    }

    private fun members(c: Connection, groupId: Long): List<GroupMember> {
        val me = myKey
        return c.prepareStatement("SELECT member_key, onion_key, name, admin, joined_at, sign_key FROM group_members WHERE group_id = ? ORDER BY joined_at").use {
            it.setLong(1, groupId)
            it.executeQuery().use { r ->
                buildList {
                    while (r.next()) {
                        val k = r.getBytes(1)
                        add(GroupMember(k, r.getBytes(2), r.getString(3), r.getInt(4) == 1, r.getLong(5), r.getBytes(6), k.contentEquals(me)))
                    }
                }
            }
        }
    }

    /** My name for a member: my contact's name if they are one, else the name in the list. */
    private fun displayName(c: Connection, m: GroupMember): String =
        c.prepareStatement("SELECT name FROM contacts WHERE noise_key = ? AND kind = 'CONTACT'").use {
            it.setBytes(1, m.key); it.executeQuery().use { r -> if (r.next()) r.getString(1) else m.name }
        }

    // ================================================================ Invites

    /** Invite from one of my contacts. Returns true if it is new (to tell the user). */
    fun onInvite(fromId: Long, j: JSONObject): Boolean {
        val added = db.tx { c ->
            if (!isRealContact(c, fromId)) return@tx false
            val gid = gid(j) ?: return@tx false
            // Already in it, or left it: no invite (old invites still queued at the sender).
            groupIdByGid(c, gid)?.let { id -> if (state(c, id) in setOf(GroupInfo.ACTIVE, GroupInfo.LEFT)) return@tx false }
            val count = c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM group_invites").use { it.next(); it.getInt(1) } }
            if (count >= MAX_INVITES) return@tx false
            c.prepareStatement("INSERT OR IGNORE INTO group_invites(gid, from_id, name, members, received_at) VALUES (?, ?, ?, ?, ?)").use {
                it.setBytes(1, gid); it.setLong(2, fromId)
                it.setString(3, PeerWire.displayText(j.optString("n"), MAX_NAME).ifBlank { "?" })
                it.setInt(4, j.optInt("c", 1).coerceIn(1, MAX_MEMBERS)); it.setLong(5, System.currentTimeMillis())
                it.executeUpdate() > 0
            }
        }
        if (added) store.changed()
        return added
    }

    /** I accept: my group identity (the only one the desktop has) goes to whoever invited me. */
    fun acceptInvite(inviteId: Long): Long? = db.tx { c ->
        val (gid, fromId) = inviteRow(c, inviteId) ?: return@tx null
        c.prepareStatement("UPDATE group_invites SET accepted = 1 WHERE id = ?").use { it.setLong(1, inviteId); it.executeUpdate() }
        enqueue(c, fromId, PeerWire.GROUP_JOIN, JSONObject().put("g", PeerWire.b64(gid)).put("k", PeerWire.b64(myKey))
            .put("o", PeerWire.b64(identity.onionPublicKey)).put("n", identity.name).put("sk", PeerWire.b64(identity.groupSigningPublicKey())))
        fromId
    }.also { store.changed() }

    fun declineInvite(inviteId: Long): Long? = db.tx { c ->
        val (gid, fromId) = inviteRow(c, inviteId) ?: return@tx null
        c.prepareStatement("DELETE FROM group_invites WHERE id = ?").use { it.setLong(1, inviteId); it.executeUpdate() }
        enqueue(c, fromId, PeerWire.GROUP_DECLINE, JSONObject().put("g", PeerWire.b64(gid)))
        fromId
    }.also { store.changed() }

    private fun inviteRow(c: Connection, id: Long): Pair<ByteArray, Long>? =
        c.prepareStatement("SELECT gid, from_id FROM group_invites WHERE id = ?").use {
            it.setLong(1, id); it.executeQuery().use { r -> if (r.next()) r.getBytes(1) to r.getLong(2) else null }
        }

    // ================================================================ Member list

    /**
     * New member list. Accepted only if it comes from an admin of the current list and is newer,
     * or it is the first one, from whoever invited me, after I accepted their invite.
     */
    fun onRoster(fromId: Long, fromKey: ByteArray, j: JSONObject) {
        db.tx { c ->
            val gid = gid(j) ?: return@tx
            val epoch = j.getLong("e")
            val arr = j.getJSONArray("m")
            if (arr.length() !in 1..MAX_MEMBERS) return@tx
            val roster = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val k = key32(o, "k") ?: return@mapNotNull null
                val on = key32(o, "o") ?: return@mapNotNull null
                GroupMember(k, on, PeerWire.displayText(o.optString("n"), MAX_NAME).ifBlank { "?" }, o.optBoolean("a"), o.optLong("t"), key32(o, "sk"), k.contentEquals(myKey))
            }.distinctBy { it.key.toList() }
            if (roster.none { it.admin }) return@tx
            val existingId = groupIdByGid(c, gid)
            val g = existingId?.let { loadGroup(c, it) }
            val invite = c.prepareStatement("SELECT id, name FROM group_invites WHERE gid = ? AND from_id = ? AND accepted = 1").use {
                it.setBytes(1, gid); it.setLong(2, fromId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getString(2) else null }
            }
            if (g != null && g.isActive) {
                val fromAdmin = g.members.any { it.admin && it.key.contentEquals(fromKey) }
                if (epoch <= g.epoch || (!fromAdmin && invite == null)) {
                    invite?.let { deleteInvite(c, it.first) }
                    return@tx
                }
            } else if (invite == null) return@tx
            val includesMe = roster.any { it.isMe }
            if (existingId == null && !includesMe) return@tx
            val name = PeerWire.displayText(j.optString("n"), MAX_NAME).ifBlank { g?.name ?: invite?.second ?: "?" }
            val groupId = existingId ?: createGroupRow(c, name, gid)
            c.prepareStatement("UPDATE chat_groups SET epoch = ?, state = ? WHERE contact_id = ?").use {
                it.setLong(1, epoch); it.setString(2, if (includesMe) GroupInfo.ACTIVE else GroupInfo.REMOVED); it.setLong(3, groupId); it.executeUpdate()
            }
            if (includesMe) {
                // The name in the list counts only until a dated one arrives (GROUP_INFO).
                if (nameTs(c, groupId) == 0L) rename(c, groupId, name)
                if (g != null && g.isActive) {
                    roster.filter { r -> !r.isMe && g.members.none { it.key.contentEquals(r.key) } }
                        .forEach { notice(c, groupId, "${displayName(c, it)} è entrato nel gruppo") }
                    val removed = key32(j, "rm")
                    g.members.filter { m -> !m.isMe && roster.none { it.key.contentEquals(m.key) } }.forEach { m ->
                        notice(c, groupId, if (removed?.contentEquals(m.key) == true) "${displayName(c, m)} è stato rimosso dal gruppo" else "${displayName(c, m)} non fa più parte del gruppo")
                    }
                    roster.filter { r -> r.admin && g.members.any { m -> !m.admin && m.key.contentEquals(r.key) } }.forEach { r ->
                        notice(c, groupId, if (r.isMe) "Ora sei amministratore del gruppo" else "${displayName(c, r)} ora è amministratore")
                    }
                } else if (g == null) {
                    notice(c, groupId, "Sei entrato nel gruppo")
                }
                c.prepareStatement("DELETE FROM group_members WHERE group_id = ?").use { it.setLong(1, groupId); it.executeUpdate() }
                roster.forEach { insertMember(c, groupId, it) }
                ensurePeers(c, groupId)
                dropQueuedForNonMembers(c, groupId)
                // Lists from before the chain: my signing key is missing, the admins add it.
                val sk = identity.groupSigningPublicKey()
                if (roster.none { it.isMe && it.signKey?.contentEquals(sk) == true }) {
                    val payload = JSONObject().put("g", PeerWire.b64(gid)).put("sk", PeerWire.b64(sk))
                    roster.filter { it.admin && !it.isMe }.mapNotNull { contactIdByKey(c, it.key) }.forEach { enqueue(c, it, PeerWire.GROUP_KEY, payload) }
                }
            } else {
                if (g != null && g.isActive) notice(c, groupId, "Sei stato rimosso dal gruppo")
                dropAllQueued(c, groupId)
            }
            invite?.let { deleteInvite(c, it.first) }
            cleanupPeers(c)
        }
        store.changed()
    }

    /** A member leaves. As admin I publish the new list; otherwise I just remove them. */
    fun onLeave(peerKey: ByteArray, j: JSONObject) {
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) } ?: return@tx
            val g = loadGroup(c, groupId)?.takeIf { it.isActive } ?: return@tx
            val m = g.members.firstOrNull { !it.isMe && it.key.contentEquals(peerKey) } ?: return@tx
            deleteMember(c, groupId, m.key)
            notice(c, groupId, "${displayName(c, m)} ha lasciato il gruppo")
            if (g.iAmAdmin) { bumpEpoch(c, groupId); broadcastRoster(c, groupId) }
            dropQueuedForNonMembers(c, groupId)
            cleanupPeers(c)
        }
        store.changed()
    }

    /** A member sends me (admin) their signing key: added, new list to everyone. */
    fun onGroupKey(peerKey: ByteArray, j: JSONObject) {
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) } ?: return@tx
            val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return@tx
            val sk = key32(j, "sk") ?: return@tx
            val m = g.members.firstOrNull { !it.isMe && it.key.contentEquals(peerKey) } ?: return@tx
            if (m.signKey?.contentEquals(sk) == true) return@tx
            c.prepareStatement("UPDATE group_members SET sign_key = ? WHERE group_id = ? AND member_key = ?").use {
                it.setBytes(1, sk); it.setLong(2, groupId); it.setBytes(3, m.key); it.executeUpdate()
            }
            bumpEpoch(c, groupId)
            broadcastRoster(c, groupId)
        }
        store.changed()
    }

    /**
     * Group name and/or photo from an admin, each applied only if newer than mine. The photo is
     * decoded by the pure-Java decoder and re-encoded (never kept as sent), like profile photos.
     */
    fun onInfo(peerKey: ByteArray, j: JSONObject) {
        // Decoded before the transaction (and only from a plausible sender: checked again inside).
        val photo: ByteArray? = j.optString("p").takeIf { j.has("p") && it.isNotEmpty() && it.length <= PeerWire.MAX_PHOTO_BYTES * 4 / 3 + 4 }
            ?.let { runCatching { PeerWire.unb64(it) }.getOrNull() }?.let(app.kumo.desktop.account.ProfilePhoto::fromReceived)
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) } ?: return@tx
            val g = loadGroup(c, groupId)?.takeIf { it.isActive } ?: return@tx
            val admin = g.members.firstOrNull { it.admin && !it.isMe && it.key.contentEquals(peerKey) } ?: return@tx
            val now = System.currentTimeMillis()
            val first = System.currentTimeMillis() - joinedAt(c, groupId, myKey) < JOIN_TOLERANCE_MS
            if (j.has("n")) {
                val nt = j.optLong("nt", 0).coerceAtMost(now)
                val name = PeerWire.displayText(j.optString("n"), MAX_NAME)
                if (nt > nameTs(c, groupId) && name.isNotEmpty()) {
                    if (name != g.name && (nameTs(c, groupId) > 0 || !first)) notice(c, groupId, "${displayName(c, admin)} ha cambiato il nome del gruppo in \"$name\"")
                    rename(c, groupId, name)
                    c.prepareStatement("UPDATE chat_groups SET name_ts = ? WHERE contact_id = ?").use { it.setLong(1, nt); it.setLong(2, groupId); it.executeUpdate() }
                }
            }
            if (j.has("p")) {
                val pt = j.optLong("pt", 0).coerceAtMost(now)
                val removed = j.optString("p").isEmpty()
                if (pt > photoTs(c, groupId) && (removed || photo != null)) {
                    if (photoTs(c, groupId) > 0 || !first) {
                        notice(c, groupId, "${displayName(c, admin)} ha " + if (removed) "rimosso la foto del gruppo" else "cambiato la foto del gruppo")
                    }
                    c.prepareStatement("UPDATE contacts SET photo = ?, photo_ts = ? WHERE id = ? AND kind = 'GROUP'").use {
                        it.setBytes(1, if (removed) null else photo); it.setLong(2, pt); it.setLong(3, groupId); it.executeUpdate()
                    }
                }
            }
        }
        store.changed()
    }

    /**
     * I leave. If I am the only admin, the longest-standing member becomes admin first (as on the
     * phone), so the group always has someone to manage it. The chat stays, read-only.
     */
    fun leave(groupId: Long) {
        db.tx { c -> leaveNow(c, groupId) }
        store.changed()
    }

    private fun leaveNow(c: Connection, groupId: Long) {
        val g = loadGroup(c, groupId)?.takeIf { it.isActive } ?: return
        val others = g.members.filter { !it.isMe }
        if (g.iAmAdmin && others.isNotEmpty()) {
            if (others.none { it.admin }) others.minByOrNull { it.joinedAt }?.let { heir ->
                c.prepareStatement("UPDATE group_members SET admin = 1 WHERE group_id = ? AND member_key = ?").use {
                    it.setLong(1, groupId); it.setBytes(2, heir.key); it.executeUpdate()
                }
            }
            deleteMember(c, groupId, myKey)
            bumpEpoch(c, groupId)
            broadcastRoster(c, groupId)
        } else {
            ensurePeers(c, groupId)
            val payload = JSONObject().put("g", PeerWire.b64(g.gid))
            others.mapNotNull { contactIdByKey(c, it.key) }.forEach { enqueue(c, it, PeerWire.GROUP_LEAVE, payload) }
        }
        setState(c, groupId, GroupInfo.LEFT)
        notice(c, groupId, "Hai lasciato il gruppo")
        dropAllQueued(c, groupId)
        c.prepareStatement("DELETE FROM group_invites WHERE gid = ?").use { it.setBytes(1, g.gid); it.executeUpdate() }
    }

    /** Leaves (if still in it) and deletes the group chat and its files from this computer. */
    fun deleteGroup(groupId: Long) {
        val refs = db.tx { c ->
            leaveNow(c, groupId)
            val refs = c.prepareStatement("SELECT file_ref FROM messages WHERE contact_id = ? AND file_ref IS NOT NULL").use {
                it.setLong(1, groupId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            c.prepareStatement("DELETE FROM contacts WHERE id = ? AND kind = 'GROUP'").use { it.setLong(1, groupId); it.executeUpdate() }
            cleanupPeers(c)
            refs
        }
        refs.forEach(store.files::delete)
        store.changed()
    }

    // ================================================================ Admin (groups created here)

    /** A contact I may invite or have invited: id and my name for them. */
    class Candidate(val id: Long, val name: String)

    /**
     * Creates a group with me as the only admin and invites [contactIds] (real contacts only).
     * They join when they accept (GROUP_JOIN). Returns the group chat id.
     */
    fun createGroup(name: String, contactIds: List<Long>): Long {
        val clean = PeerWire.displayText(name, MAX_NAME).trim()
        require(clean.isNotBlank()) { "missing name" }
        val id = db.tx { c ->
            val gid = ByteArray(GID_LEN).also(random::nextBytes)
            val id = createGroupRow(c, clean, gid)
            c.prepareStatement("UPDATE chat_groups SET epoch = 1, name_ts = ? WHERE contact_id = ?").use {
                it.setLong(1, System.currentTimeMillis()); it.setLong(2, id); it.executeUpdate()
            }
            insertMember(c, id, GroupMember(myKey, identity.onionPublicKey, identity.name, true, System.currentTimeMillis(), identity.groupSigningPublicKey(), true))
            notice(c, id, "Hai creato il gruppo \"$clean\"")
            inviteNow(c, id, contactIds)
            id
        }
        store.changed()
        return id
    }

    /** An admin invites more contacts. Returns how many invites were queued. */
    fun invite(groupId: Long, contactIds: List<Long>): Int = db.tx { c -> inviteNow(c, groupId, contactIds) }.also { store.changed() }

    private fun inviteNow(c: Connection, groupId: Long, contactIds: List<Long>): Int {
        val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return 0
        var room = MAX_MEMBERS - g.members.size - pendingIds(c, groupId).size
        var sent = 0
        for (cid in contactIds.distinct()) {
            if (room <= 0) break
            if (!isRealContact(c, cid) || cid in pendingIds(c, groupId)) continue
            val key = c.prepareStatement("SELECT noise_key, name FROM contacts WHERE id = ?").use {
                it.setLong(1, cid); it.executeQuery().use { r -> if (r.next()) r.getBytes(1) to r.getString(2) else null }
            } ?: continue
            if (g.members.any { it.key.contentEquals(key.first) }) continue
            c.prepareStatement("INSERT OR IGNORE INTO group_pending(group_id, contact_id, created_at) VALUES (?, ?, ?)").use {
                it.setLong(1, groupId); it.setLong(2, cid); it.setLong(3, System.currentTimeMillis()); it.executeUpdate()
            }
            enqueue(c, cid, PeerWire.GROUP_INVITE, JSONObject().put("g", PeerWire.b64(g.gid)).put("n", g.name).put("c", g.members.size))
            notice(c, groupId, "Hai invitato ${key.second}")
            room--; sent++
        }
        return sent
    }

    /** Invited, not answered yet. */
    fun pending(groupId: Long): List<Candidate> = db.tx { c ->
        c.prepareStatement("SELECT k.id, k.name FROM group_pending p JOIN contacts k ON k.id = p.contact_id WHERE p.group_id = ? ORDER BY p.created_at").use {
            it.setLong(1, groupId); it.executeQuery().use { r -> buildList { while (r.next()) add(Candidate(r.getLong(1), r.getString(2))) } }
        }
    }

    /** My real contacts not in the group and not invited yet. */
    fun invitable(groupId: Long): List<Candidate> = db.tx { c ->
        val pending = pendingIds(c, groupId)
        val members = members(c, groupId)
        c.createStatement().use { s ->
            s.executeQuery("SELECT id, name, noise_key FROM contacts WHERE kind = 'CONTACT' AND status = 'ACTIVE' AND blocked = 0 ORDER BY name COLLATE NOCASE").use { r ->
                buildList {
                    while (r.next()) {
                        val id = r.getLong(1); val key = r.getBytes(3)
                        if (id !in pending && members.none { it.key.contentEquals(key) }) add(Candidate(id, r.getString(2)))
                    }
                }
            }
        }
    }

    /** Withdraws an invite not answered yet (and the invite itself, if still queued). */
    fun cancelInvite(groupId: Long, contactId: Long) {
        db.tx { c ->
            val gid = gidOf(c, groupId) ?: return@tx
            c.prepareStatement("DELETE FROM group_pending WHERE group_id = ? AND contact_id = ?").use { it.setLong(1, groupId); it.setLong(2, contactId); it.executeUpdate() }
            c.prepareStatement("DELETE FROM group_outbox WHERE peer_id = ? AND type = ? AND instr(payload, ?) > 0").use {
                it.setLong(1, contactId); it.setInt(2, PeerWire.GROUP_INVITE.toInt()); it.setString(3, "\"g\":" + JSONObject.quote(PeerWire.b64(gid))); it.executeUpdate()
            }
        }
        store.changed()
    }

    /**
     * An invitee accepted. Only a contact I invited (still pending), only with the group identity
     * of that same 1:1 contact (the desktop knows only HIDDEN keys, the phones use the same for
     * groups), only while there is room. Then everyone gets the new list, and the newcomer the
     * current name and photo.
     */
    fun onJoin(fromId: Long, fromKey: ByteArray, j: JSONObject) {
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) } ?: return@tx
            val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return@tx
            if (fromId !in pendingIds(c, groupId) || !isRealContact(c, fromId)) return@tx
            val key = key32(j, "k") ?: return@tx
            val onion = key32(j, "o") ?: return@tx
            if (!key.contentEquals(fromKey) || key.contentEquals(myKey)) return@tx
            c.prepareStatement("DELETE FROM group_pending WHERE group_id = ? AND contact_id = ?").use { it.setLong(1, groupId); it.setLong(2, fromId); it.executeUpdate() }
            if (g.members.none { it.key.contentEquals(key) }) {
                if (g.members.size >= MAX_MEMBERS) return@tx
                val name = PeerWire.displayText(j.optString("n"), MAX_NAME).ifBlank { "?" }
                insertMember(c, groupId, GroupMember(key, onion, name, false, System.currentTimeMillis(), key32(j, "sk"), false))
                notice(c, groupId, "${displayNameOf(c, key, name)} è entrato nel gruppo")
                bumpEpoch(c, groupId)
            }
            broadcastRoster(c, groupId)
            broadcastInfo(c, groupId, name = true, photo = true, only = listOf(fromId))
        }
        store.changed()
    }

    fun onDecline(fromId: Long, j: JSONObject) {
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) } ?: return@tx
            val n = c.prepareStatement("DELETE FROM group_pending WHERE group_id = ? AND contact_id = ?").use { it.setLong(1, groupId); it.setLong(2, fromId); it.executeUpdate() }
            if (n > 0) c.prepareStatement("SELECT name FROM contacts WHERE id = ?").use {
                it.setLong(1, fromId); it.executeQuery().use { r -> if (r.next()) notice(c, groupId, "${r.getString(1)} ha rifiutato l'invito") }
            }
        }
        store.changed()
    }

    fun renameGroup(groupId: Long, name: String): Boolean {
        val clean = PeerWire.displayText(name, MAX_NAME).trim().takeIf { it.isNotBlank() } ?: return false
        val ok = db.tx { c ->
            val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return@tx false
            if (clean == g.name) return@tx false
            rename(c, groupId, clean)
            c.prepareStatement("UPDATE chat_groups SET name_ts = ? WHERE contact_id = ?").use { it.setLong(1, System.currentTimeMillis()); it.setLong(2, groupId); it.executeUpdate() }
            notice(c, groupId, "Hai cambiato il nome del gruppo in \"$clean\"")
            bumpEpoch(c, groupId)
            broadcastRoster(c, groupId)
            broadcastInfo(c, groupId, name = true, photo = false)
            true
        }
        if (ok) store.changed()
        return ok
    }

    fun makeAdmin(groupId: Long, memberKey: ByteArray) {
        db.tx { c ->
            val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return@tx
            val m = g.members.firstOrNull { it.key.contentEquals(memberKey) && !it.admin } ?: return@tx
            c.prepareStatement("UPDATE group_members SET admin = 1 WHERE group_id = ? AND member_key = ?").use { it.setLong(1, groupId); it.setBytes(2, m.key); it.executeUpdate() }
            notice(c, groupId, "${displayName(c, m)} ora è amministratore")
            bumpEpoch(c, groupId)
            broadcastRoster(c, groupId)
        }
        store.changed()
    }

    /** Removes a member: they get the new list too (with "rm"), so they know they are out. */
    fun removeMember(groupId: Long, memberKey: ByteArray) {
        db.tx { c ->
            val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return@tx
            val m = g.members.firstOrNull { it.key.contentEquals(memberKey) && !it.isMe } ?: return@tx
            val removedPeer = contactIdByKey(c, m.key)
            deleteMember(c, groupId, m.key)
            notice(c, groupId, "Hai rimosso ${displayName(c, m)}")
            bumpEpoch(c, groupId)
            broadcastRoster(c, groupId, extra = listOfNotNull(removedPeer), removedKey = m.key)
            dropQueuedForNonMembers(c, groupId)
            cleanupPeers(c)
        }
        store.changed()
    }

    /** New group photo ([jpeg] already compacted by ProfilePhoto) or null to remove it. */
    fun setGroupPhoto(groupId: Long, jpeg: ByteArray?): Boolean {
        require(jpeg == null || jpeg.size <= PeerWire.MAX_PHOTO_BYTES)
        val ok = db.tx { c ->
            if (loadGroup(c, groupId)?.iAmAdmin != true) return@tx false
            val ts = maxOf(System.currentTimeMillis(), photoTs(c, groupId) + 1)
            c.prepareStatement("UPDATE contacts SET photo = ?, photo_ts = ? WHERE id = ? AND kind = 'GROUP'").use {
                it.setBytes(1, jpeg); it.setLong(2, ts); it.setLong(3, groupId); it.executeUpdate()
            }
            notice(c, groupId, if (jpeg == null) "Hai rimosso la foto del gruppo" else "Hai cambiato la foto del gruppo")
            broadcastInfo(c, groupId, name = false, photo = true)
            true
        }
        if (ok) store.changed()
        return ok
    }

    /** Name and/or photo with their versions, to all members (or only to [only]). */
    private fun broadcastInfo(c: Connection, groupId: Long, name: Boolean, photo: Boolean, only: Collection<Long>? = null) {
        val g = loadGroup(c, groupId)?.takeIf { it.iAmAdmin } ?: return
        val payload = JSONObject().put("g", PeerWire.b64(g.gid))
        if (name) payload.put("n", g.name).put("nt", nameTs(c, groupId))
        if (photo) {
            val pt = photoTs(c, groupId)
            // Never set by an admin: nothing to say.
            if (pt > 0) payload.put("p", groupPhoto(c, groupId)?.let(PeerWire::b64).orEmpty()).put("pt", pt)
        }
        if (!payload.has("n") && !payload.has("p")) return
        ensurePeers(c, groupId)
        (only ?: peerIds(c, groupId)).forEach { enqueue(c, it, PeerWire.GROUP_INFO, payload) }
    }

    private fun pendingIds(c: Connection, groupId: Long): Set<Long> =
        c.prepareStatement("SELECT contact_id FROM group_pending WHERE group_id = ?").use {
            it.setLong(1, groupId); it.executeQuery().use { r -> buildSet { while (r.next()) add(r.getLong(1)) } }
        }

    private fun photoTs(c: Connection, groupId: Long): Long =
        c.prepareStatement("SELECT photo_ts FROM contacts WHERE id = ?").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L } }

    private fun groupPhoto(c: Connection, groupId: Long): ByteArray? =
        c.prepareStatement("SELECT photo FROM contacts WHERE id = ? AND kind = 'GROUP'").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getBytes(1) else null } }

    private fun displayNameOf(c: Connection, key: ByteArray, fallback: String): String =
        c.prepareStatement("SELECT name FROM contacts WHERE noise_key = ? AND kind = 'CONTACT'").use {
            it.setBytes(1, key); it.executeQuery().use { r -> if (r.next()) r.getString(1) else fallback }
        }

    // ================================================================ My messages

    /** A text of mine to the group: signed (chain) and queued for every member. */
    fun sendText(groupId: Long, text: String, replyTo: String? = null): Boolean = send(groupId, text, replyTo, tokenize = true)

    /** A poll of mine (a signed text with the poll marker: see [Polls]). */
    fun sendPoll(groupId: Long, question: String, options: List<String>, multi: Boolean): Boolean =
        Polls.encode(question, options, multi)?.let { send(groupId, it, null, tokenize = false) } ?: false

    /** A shared location (a signed text with the location marker: see [Locations]). */
    fun sendLocation(groupId: Long, lat: Double, lon: Double, label: String, replyTo: String? = null): Boolean =
        Locations.encode(lat, lon, label)?.let { send(groupId, it, replyTo, tokenize = false) } ?: false

    private fun send(groupId: Long, text: String, replyTo: String?, tokenize: Boolean): Boolean {
        // A pasted text can't pass itself off as a poll: polls are made only by sendPoll.
        val raw = if (tokenize) text.trim().trimStart('⁣', '⁤').take(PeerWire.MAX_TEXT_CHARS) else text.take(PeerWire.MAX_TEXT_CHARS)
        if (raw.isBlank()) return false
        val ok = db.tx { c ->
            if (!isActive(c, groupId)) return@tx false
            // "@Name" of a member → their reference: everyone sees the name they chose for them.
            val names = members(c, groupId).filter { !it.isMe }.map { displayName(c, it) to Mentions.id(it.key) }
            val body = if (tokenize) Mentions.tokenize(raw, names).take(PeerWire.MAX_TEXT_CHARS) else raw
            val quoted = replyTo?.takeIf { PeerWire.isValidId(it) && exists(c, groupId, it) }
            val id = c.prepareStatement(
                "INSERT INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, reply_to) VALUES (?, ?, 1, 'TEXT', ?, ?, 'QUEUED', ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use {
                it.setString(1, UUID.randomUUID().toString()); it.setLong(2, groupId); it.setString(3, body)
                it.setLong(4, System.currentTimeMillis()); it.setString(5, quoted); it.executeUpdate()
                it.generatedKeys.use { k -> k.next(); k.getLong(1) }
            }
            chain(c, groupId, id)
            fanOut(c, groupId, id)
            true
        }
        if (ok) store.changed()
        return ok
    }

    /** One of my files (already encrypted in the AttachmentStore) to the group. */
    fun sendFile(groupId: Long, ref: String, key: ByteArray, name: String, mime: String, size: Long, sha: ByteArray): Boolean {
        val ok = db.tx { c ->
            if (!isActive(c, groupId)) return@tx false
            val id = c.prepareStatement(
                "INSERT INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, file_name, file_mime, file_size, file_sha, file_ref, file_key, file_state) " +
                    "VALUES (?, ?, 1, 'FILE', '', ?, 'QUEUED', ?, ?, ?, ?, ?, ?, 'READY')",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use {
                it.setString(1, UUID.randomUUID().toString()); it.setLong(2, groupId); it.setLong(3, System.currentTimeMillis())
                it.setString(4, name); it.setString(5, mime); it.setLong(6, size); it.setBytes(7, sha); it.setString(8, ref); it.setBytes(9, key)
                it.executeUpdate()
                it.generatedKeys.use { k -> k.next(); k.getLong(1) }
            }
            chain(c, groupId, id)
            fanOut(c, groupId, id)
            true
        }
        if (ok) store.changed()
        return ok
    }

    /** Signs a message I just wrote: counter, previous links, signature (as GroupManager.chain). */
    private fun chain(c: Connection, groupId: Long, messageId: Long) {
        val gid = gidOf(c, groupId) ?: return
        val m = c.prepareStatement("SELECT uuid, kind, body, file_name, file_mime, file_size, file_sha, reply_to, timestamp FROM messages WHERE id = ?").use {
            it.setLong(1, messageId)
            it.executeQuery().use { r -> if (r.next()) arrayOf<Any?>(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6), r.getBytes(7), r.getString(8), r.getLong(9)) else null }
        } ?: return
        val uuid = m[0] as String
        val isFile = m[1] == "FILE"
        val body = if (isFile) m[3] as String else m[2] as String
        val mime = if (isFile) m[4] as String else ""
        val size = if (isFile) m[5] as Long else 0L
        val sha = if (isFile) m[6] as ByteArray? else null
        val lamport = maxLamport(c, groupId) + 1
        val prev = lastUuids(c, groupId, PREV_COUNT, excluding = uuid)
        val ts = m[8] as Long
        val sig = identity.signGroupMessage(signedBytes(gid, uuid, myKey, lamport, ts, prev, m[1] as String, body, mime, size, sha, m[7] as String?, ""))
        val meta = JSONObject().put("a", PeerWire.b64(myKey)).put("lc", lamport).put("ts", ts).put("p", JSONArray(prev)).put("s", PeerWire.b64(sig))
            .apply { if (isFile) put("rn", body).put("rm", mime) }
        c.prepareStatement("UPDATE messages SET lamport = ?, g_meta = ? WHERE id = ?").use {
            it.setLong(1, lamport); it.setString(2, meta.toString()); it.setLong(3, messageId); it.executeUpdate()
        }
    }

    /**
     * One delivery per member, all direct: the desktop never asks others to spread its messages
     * (no hub or tree role for its own messages), so nobody else decides whether they arrive.
     */
    private fun fanOut(c: Connection, groupId: Long, messageId: Long) {
        ensurePeers(c, groupId)
        val peers = peerIds(c, groupId)
        if (peers.isEmpty()) { setMessageState(c, messageId, "SENT"); return }
        c.prepareStatement("INSERT OR IGNORE INTO group_deliveries(message_id, peer_id, state) VALUES (?, ?, 'QUEUED')").use { st ->
            for (p in peers) { st.setLong(1, messageId); st.setLong(2, p); st.addBatch() }
            st.executeBatch()
        }
    }

    /** My group messages still to deliver to this member (ids). */
    fun queuedDeliveries(peerId: Long): List<Long> = db.tx { c ->
        c.prepareStatement(
            "SELECT d.message_id FROM group_deliveries d JOIN messages m ON m.id = d.message_id JOIN chat_groups g ON g.contact_id = m.contact_id " +
                "WHERE d.peer_id = ? AND d.state = 'QUEUED' AND g.state = 'ACTIVE' ORDER BY m.timestamp, m.id LIMIT 200"
        ).use { it.setLong(1, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1)) } } }
    }

    fun markDeliverySent(messageId: Long, peerId: Long) {
        db.tx { c ->
            c.prepareStatement("UPDATE group_deliveries SET state = 'SENT' WHERE message_id = ? AND peer_id = ? AND state = 'QUEUED'").use {
                it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate()
            }
            recomputeState(c, messageId)
        }
        store.changed()
    }

    /** Session closed: what was written but never confirmed goes back to the queue. */
    fun requeueUnconfirmed(peerId: Long) = db.tx { c ->
        for (t in listOf("group_deliveries", "group_relays")) {
            c.prepareStatement("UPDATE $t SET state = 'QUEUED' WHERE peer_id = ? AND state = 'SENT'").use { it.setLong(1, peerId); it.executeUpdate() }
        }
        c.prepareStatement("SELECT DISTINCT message_id FROM group_deliveries WHERE peer_id = ?").use {
            it.setLong(1, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1)) } }
        }.forEach { recomputeState(c, it) }
    }

    /** The member confirms one of my group messages. */
    fun markDeliveryDelivered(peerId: Long, gid: ByteArray, uuid: String) {
        db.tx { c ->
            val messageId = myMessage(c, gid, uuid) ?: return@tx
            c.prepareStatement("UPDATE group_deliveries SET state = 'DELIVERED' WHERE message_id = ? AND peer_id = ? AND state != 'READ'").use {
                it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate()
            }
            recomputeState(c, messageId)
        }
        store.changed()
    }

    /** The member read these group messages of mine. */
    fun onRead(peerId: Long, j: JSONObject) {
        db.tx { c ->
            val groupId = gid(j)?.let { groupIdByGid(c, it) }?.takeIf { isActive(c, it) } ?: return@tx
            for (uuid in ids(j)) {
                val messageId = c.prepareStatement("SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1").use {
                    it.setLong(1, groupId); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
                } ?: continue
                c.prepareStatement("UPDATE group_deliveries SET state = 'READ' WHERE message_id = ? AND peer_id = ?").use {
                    it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate()
                }
                recomputeState(c, messageId)
            }
        }
        store.changed()
    }

    /** ✓ as soon as it reached someone, ✓✓ when everyone has it, blue when everyone read it. */
    private fun recomputeState(c: Connection, messageId: Long) {
        val states = c.prepareStatement("SELECT state FROM group_deliveries WHERE message_id = ?").use {
            it.setLong(1, messageId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
        if (states.isEmpty()) return
        setMessageState(c, messageId, when {
            states.all { it == "READ" } -> "READ"
            states.all { it == "DELIVERED" || it == "READ" } -> "DELIVERED"
            states.any { it != "QUEUED" } -> "SENT"
            else -> "QUEUED"
        })
    }

    /**
     * The message as signed by its author, to deliver or pass on. null = not relayable. With
     * [toKey]: only if that member was already in the group when it was written.
     */
    fun frameFor(messageId: Long, toKey: ByteArray? = null): Pair<Byte, JSONObject>? = db.tx { c ->
        if (toKey != null && !visibleTo(c, messageId, toKey)) return@tx null
        c.prepareStatement(
            "SELECT m.uuid, m.kind, m.body, m.file_name, m.file_mime, m.file_size, m.file_sha, m.reply_to, m.g_meta, m.outgoing, g.gid " +
                "FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE m.id = ?"
        ).use { st ->
            st.setLong(1, messageId)
            st.executeQuery().use { r ->
                if (!r.next()) return@tx null
                val meta = r.getString(9)?.let(::JSONObject) ?: return@tx null
                val j = JSONObject().put("id", r.getString(1)).put("g", PeerWire.b64(r.getBytes(11)))
                r.getString(8)?.let { j.put("r", it) }
                j.put("a", meta.getString("a")).put("lc", meta.getLong("lc")).put("ts", meta.getLong("ts")).put("p", meta.getJSONArray("p")).put("s", meta.getString("s"))
                if (meta.has("x")) j.put("x", meta.getLong("x"))
                if (meta.optInt("v", 0) == 1) j.put("v", 1)
                meta.optString("cap").takeIf { it.isNotEmpty() }?.let { j.put("cap", it) }
                meta.optString("tg").takeIf { it.isNotEmpty() }?.let { j.put("tg", it) }
                when (r.getString(2)) {
                    "TEXT" -> PeerWire.TEXT to j.put("body", meta.optString("ob").takeIf { it.isNotEmpty() } ?: r.getString(3))
                    "FILE" -> {
                        val sha = r.getBytes(7) ?: return@tx null
                        PeerWire.FILE_OFFER to j.put("name", meta.optString("rn").ifEmpty { r.getString(4) })
                            .put("mime", meta.optString("rm").ifEmpty { r.getString(5) }).put("size", r.getLong(6)).put("sha", PeerWire.b64(sha))
                    }
                    else -> null
                }
            }
        }
    }

    private fun visibleTo(c: Connection, messageId: Long, key: ByteArray): Boolean =
        c.prepareStatement("SELECT m.timestamp, gm.joined_at FROM messages m JOIN group_members gm ON gm.group_id = m.contact_id WHERE m.id = ? AND gm.member_key = ?").use {
            it.setLong(1, messageId); it.setBytes(2, key)
            it.executeQuery().use { r -> r.next() && r.getLong(1) >= r.getLong(2) - JOIN_TOLERANCE_MS }
        }

    // ================================================================ Others' messages

    private class Authored(
        val groupId: Long, val authorId: Long, val authorName: String, val authorKey: ByteArray, val lamport: Long?, val ts: Long,
        val meta: String?, val prev: List<String>, val expireMs: Long?, val viewOnce: Boolean, val caption: String?,
    )

    /** A group text (from the author or relayed by another member). null = duplicate or not trusted. */
    fun incomingText(linkId: Long, linkKey: ByteArray, gid: ByteArray, uuid: String, body: String, replyTo: String?, j: JSONObject): GroupIncoming? {
        val inc = db.tx { c ->
            val a = authorize(c, linkKey, gid, uuid, j, "TEXT", body, "", 0, null, replyTo) ?: return@tx null
            storeMessage(c, a, uuid, replyTo, "TEXT", body, null)?.also { planRelays(c, a, it.messageId, uuid, linkId, j) }
        }
        if (inc != null) store.changed()
        return inc
    }

    /**
     * A group file announcement. The name and MIME used for display are sanitized/inferred
     * locally; the raw ones only go into the signature check. "View once": a notice, never
     * downloaded. Returns the saved message and whether it downloads by itself.
     */
    fun incomingFileOffer(
        linkId: Long, linkKey: ByteArray, gid: ByteArray, uuid: String, rawName: String, rawMime: String,
        name: String, mime: String, size: Long, sha: ByteArray, auto: Boolean, replyTo: String?, j: JSONObject,
    ): Pair<GroupIncoming, Boolean>? {
        val res = db.tx { c ->
            val a = authorize(c, linkKey, gid, uuid, j, "FILE", rawName, rawMime, size, sha, replyTo) ?: return@tx null
            if (a.viewOnce) return@tx storeMessage(c, a, uuid, replyTo, "NOTICE", PeerStore.NOTICE_VIEW_ONCE, null)?.let { it to false }
            val file = FileInfo(name, mime, size, sha, if (auto) "REQUESTED" else "OFFERED", null, null, PeerWire.caption(a.caption))
            storeMessage(c, a, uuid, replyTo, "FILE", "", file)?.also { planRelays(c, a, it.messageId, uuid, linkId, j) }?.let { it to auto }
        }
        if (res != null) store.changed()
        return res
    }

    /**
     * Who wrote it and whether to trust it: delivered by a member, written by a member (not me),
     * signature mandatory if relayed, a wrong signature drops it. Same checks as the phone.
     */
    private fun authorize(
        c: Connection, linkKey: ByteArray, gid: ByteArray, uuid: String, j: JSONObject, kind: String,
        body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?,
    ): Authored? {
        val groupId = groupIdByGid(c, gid)?.takeIf { isActive(c, it) } ?: return null
        if (memberRow(c, groupId, linkKey) == null) return null
        if (exists(c, groupId, uuid, anyKind = true)) return null
        val author = key32(j, "a") ?: linkKey
        if (author.contentEquals(myKey)) return null
        val (rosterName, signKey) = memberRow(c, groupId, author) ?: return null
        val authorId = contactIdByKey(c, author) ?: return null
        if (isBlocked(c, authorId)) return null
        // Deleted for everyone by its author before reaching me: it does not appear.
        if (tombstoned(c, groupId, "$uuid|$authorId")) return null
        val lamport = if (j.has("lc")) j.optLong("lc").takeIf { it > 0 } else null
        val ts = j.optLong("ts", 0)
        val prev = j.optJSONArray("p")?.let { arr -> (0 until minOf(arr.length(), MAX_PREV)).mapNotNull { arr.optString(it).takeIf(PeerWire::isValidId) } }.orEmpty()
        val sig = j.optString("s").takeIf { it.isNotEmpty() }?.let { runCatching { PeerWire.unb64(it) }.getOrNull() }
        val direct = author.contentEquals(linkKey)
        val expireMs = if (j.has("x")) j.optLong("x", 0).takeIf { it > 0 } else null
        val viewOnce = kind == "FILE" && j.optInt("v", 0) == 1
        val caption = j.optString("cap").takeIf { kind == "FILE" && it.isNotEmpty() }
        if (caption != null && caption.length > PeerWire.MAX_CAPTION_CHARS * 2) return null
        val timedGroup = j.optString("tg").takeIf { kind == "FILE" && expireMs != null && it.isNotEmpty() }
        if (timedGroup != null && !PeerWire.isValidId(timedGroup)) return null
        val verified = sig != null && signKey != null && lamport != null && runCatching {
            Ed25519Verify(signKey).verify(sig, signedBytes(gid, uuid, author, lamport, ts, prev, kind, body, mime, size, sha, replyTo, extras(expireMs, viewOnce, caption, timedGroup)))
        }.isSuccess
        if (sig != null && signKey != null && !verified) return null // forged
        if (!direct && !verified) return null // relayed without a verifiable signature
        // Only verified messages can be passed on (exactly as the author wrote them).
        val meta = if (verified) JSONObject().put("a", PeerWire.b64(author)).put("lc", lamport).put("ts", ts).put("p", JSONArray(prev)).put("s", PeerWire.b64(sig!!))
            .apply { if (kind == "FILE") put("rn", body).put("rm", mime) }
            .apply { expireMs?.let { put("x", it) }; if (viewOnce) put("v", 1); caption?.let { put("cap", it) }; timedGroup?.let { put("tg", it) } }
            .toString() else null
        val name = c.prepareStatement("SELECT name FROM contacts WHERE id = ? AND kind = 'CONTACT'").use {
            it.setLong(1, authorId); it.executeQuery().use { r -> if (r.next()) r.getString(1) else rosterName }
        }
        return Authored(groupId, authorId, name, author, lamport, ts, meta, prev, expireMs, viewOnce, caption)
    }

    private fun storeMessage(c: Connection, a: Authored, uuid: String, replyTo: String?, kind: String, body: String, file: FileInfo?): GroupIncoming? {
        val now = System.currentTimeMillis()
        // The author's time (never in the future), but never before the messages they had seen:
        // with a clock behind, an answer would end up above its question.
        val seen = (a.prev + listOfNotNull(replyTo)).filter(PeerWire::isValidId).take(MAX_PREV + 1)
        val floor = if (seen.isEmpty()) 0L else c.prepareStatement(
            "SELECT MAX(timestamp) FROM messages WHERE contact_id = ? AND uuid IN (${seen.joinToString(",") { "?" }})"
        ).use { st ->
            st.setLong(1, a.groupId); seen.forEachIndexed { i, u -> st.setString(i + 2, u) }
            st.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L }
        }
        val ts = maxOf(a.ts.takeIf { it in 1..now } ?: now, minOf(floor + 1, now))
        val expire = a.expireMs?.takeIf { kind != "NOTICE" && it in PeerWire.MIN_DISAPPEAR_MS..PeerWire.MAX_DISAPPEAR_MS }
        val id = c.prepareStatement(
            "INSERT OR IGNORE INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state, expire_ms, reply_to, sender_id, sender_name, lamport, g_meta, " +
                "file_name, file_mime, file_size, file_sha, file_state, caption) VALUES (?, ?, 0, ?, ?, ?, 'RECEIVED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use {
            it.setString(1, uuid); it.setLong(2, a.groupId); it.setString(3, kind); it.setString(4, body); it.setLong(5, ts)
            if (expire != null) it.setLong(6, expire) else it.setNull(6, java.sql.Types.INTEGER)
            it.setString(7, replyTo?.takeIf(PeerWire::isValidId)); it.setLong(8, a.authorId); it.setString(9, a.authorName)
            it.setLong(10, a.lamport ?: (maxLamport(c, a.groupId) + 1))
            // A "view once" placeholder holds nothing of the original: never passed on.
            it.setString(11, a.meta.takeIf { kind != "NOTICE" })
            it.setString(12, file?.name); it.setString(13, file?.mime)
            if (file != null) it.setLong(14, file.size) else it.setNull(14, java.sql.Types.INTEGER)
            it.setBytes(15, file?.sha); it.setString(16, file?.state); it.setString(17, file?.caption)
            if (it.executeUpdate() == 0) return null
            it.generatedKeys.use { k -> k.next(); k.getLong(1) }
        }
        val missing = a.prev.filterNot { exists(c, a.groupId, it, anyKind = true) }
        return GroupIncoming(a.groupId, id, missing)
    }

    // ---------------------------------------------------------------- Passing messages on

    /**
     * Received from its author as a tree branch ("tr"): I pass it to my part of the tree, as the
     * phones do, so the members behind me don't wait for the author's 3-minute safety net.
     */
    private fun planRelays(c: Connection, a: Authored, messageId: Long, uuid: String, linkId: Long, j: JSONObject) {
        if (a.meta == null || !j.has("tr") || linkId != a.authorId) return
        val k = j.optInt("tr", TREE_K).coerceIn(1, MAX_TREE_K)
        val order = treeOrder(c, a.groupId, uuid, a.authorKey)
        val mine = order.indexOfFirst { it.contentEquals(myKey) }
        if (mine !in 0 until k) return
        val peers = peerIds(c, a.groupId).filter { it != a.authorId && it != linkId }
        val targets = order.drop(k + mine * k).take(k).mapNotNull { contactIdByKey(c, it) }.filter { it in peers }
        addRelays(c, messageId, targets)
    }

    /** Members (author excluded) in a per-message order identical on every device. */
    private fun treeOrder(c: Connection, groupId: Long, uuid: String, author: ByteArray): List<ByteArray> {
        val sha = MessageDigest.getInstance("SHA-256")
        return members(c, groupId).map { it.key }.filterNot { it.contentEquals(author) }
            .map { key -> key to sha.digest(uuid.toByteArray() + key) }
            .sortedWith { x, y -> compareUnsigned(x.second, y.second) }
            .map { it.first }
    }

    private fun addRelays(c: Connection, messageId: Long, peers: Collection<Long>): Int {
        if (peers.isEmpty()) return 0
        var n = 0
        c.prepareStatement("INSERT OR IGNORE INTO group_relays(message_id, peer_id, state) VALUES (?, ?, 'QUEUED')").use { st ->
            for (p in peers) { st.setLong(1, messageId); st.setLong(2, p); n += st.executeUpdate() }
        }
        return n
    }

    fun queuedRelays(peerId: Long): List<Long> = db.tx { c ->
        c.prepareStatement(
            "SELECT r.message_id FROM group_relays r JOIN messages m ON m.id = r.message_id JOIN chat_groups g ON g.contact_id = m.contact_id " +
                "WHERE r.peer_id = ? AND r.state = 'QUEUED' AND g.state = 'ACTIVE' LIMIT 200"
        ).use { it.setLong(1, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1)) } } }
    }

    fun markRelaySent(messageId: Long, peerId: Long) = db.tx { c ->
        c.prepareStatement("UPDATE group_relays SET state = 'SENT' WHERE message_id = ? AND peer_id = ?").use {
            it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate()
        }
    }

    fun dropRelay(messageId: Long, peerId: Long) = db.tx { c ->
        c.prepareStatement("DELETE FROM group_relays WHERE message_id = ? AND peer_id = ?").use { it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate() }
    }

    /** The member confirms a message I passed them: I tell its author (GROUP_SEEN), unless partial. */
    fun onRelayAck(peerId: Long, peerKey: ByteArray, gid: ByteArray, uuid: String, notifyAuthor: Boolean) = db.tx { c ->
        val row = c.prepareStatement(
            "SELECT r.message_id, m.sender_id FROM group_relays r JOIN messages m ON m.id = r.message_id JOIN chat_groups g ON g.contact_id = m.contact_id " +
                "WHERE g.gid = ? AND m.uuid = ? AND r.peer_id = ?"
        ).use {
            it.setBytes(1, gid); it.setString(2, uuid); it.setLong(3, peerId)
            it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getLong(2).takeIf { !r.wasNull() } else null }
        } ?: return@tx
        c.prepareStatement("DELETE FROM group_relays WHERE message_id = ? AND peer_id = ?").use { it.setLong(1, row.first); it.setLong(2, peerId); it.executeUpdate() }
        val author = row.second ?: return@tx
        if (notifyAuthor) enqueue(c, author, PeerWire.GROUP_SEEN,
            JSONObject().put("g", PeerWire.b64(gid)).put("id", uuid).put("k", JSONArray(listOf(PeerWire.b64(peerKey)))))
    }

    /** The author asks me to deliver THEIR signed messages to members they cannot reach. */
    fun onDelegate(linkId: Long, linkKey: ByteArray, j: JSONObject): Int = db.tx { c ->
        val groupId = gid(j)?.let { groupIdByGid(c, it) }?.takeIf { isActive(c, it) } ?: return@tx 0
        if (memberRow(c, groupId, linkKey) == null) return@tx 0
        val items = j.optJSONArray("d") ?: return@tx 0
        var added = 0
        for (i in 0 until minOf(items.length(), MAX_DELEGATE_ITEMS)) {
            val item = items.optJSONObject(i) ?: continue
            val uuid = item.optString("id").takeIf(PeerWire::isValidId) ?: continue
            val messageId = c.prepareStatement("SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND sender_id = ? AND outgoing = 0 AND g_meta IS NOT NULL").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.setLong(3, linkId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
            } ?: continue
            val keys = item.optJSONArray("k") ?: continue
            val peers = (0 until minOf(keys.length(), MAX_MEMBERS)).mapNotNull { n ->
                val key = runCatching { PeerWire.unb64(keys.getString(n)) }.getOrNull()?.takeIf { it.size == 32 } ?: return@mapNotNull null
                if (key.contentEquals(myKey) || key.contentEquals(linkKey) || memberRow(c, groupId, key) == null) return@mapNotNull null
                contactIdByKey(c, key)?.takeIf { !isBlocked(c, it) }
            }
            added += addRelays(c, messageId, peers)
        }
        added
    }

    // ---------------------------------------------------------------- Sync (missed messages)

    /** When a connection with a member opens: the latest messages I have, per shared group. */
    fun haveFrames(peerKey: ByteArray): List<JSONObject> = db.tx { c ->
        sharedGroups(c, peerKey).map { (groupId, gid) ->
            // Never a hub: the desktop does not offer to spread other people's messages.
            JSONObject().put("g", PeerWire.b64(gid)).put("ids", JSONArray(lastUuids(c, groupId, SYNC_WINDOW, relayableOnly = true)))
                .put("hub", false).put("nt", nameTs(c, groupId))
        }
    }

    fun onHave(peerKey: ByteArray, j: JSONObject): SyncReply? = db.tx { c ->
        val groupId = gid(j)?.let { groupIdByGid(c, it) }?.takeIf { isActive(c, it) } ?: return@tx null
        if (memberRow(c, groupId, peerKey) == null) return@tx null
        val theirs = ids(j)
        val send = relayable(c, groupId, SYNC_WINDOW, since = joinedAt(c, groupId, peerKey)).filter { it.second !in theirs }.map { it.first }
        val missing = theirs.filterNot { exists(c, groupId, it, anyKind = true) }.take(SYNC_WINDOW)
        SyncReply(send, missing.takeIf { it.isNotEmpty() }?.let { JSONObject().put("g", j.getString("g")).put("ids", JSONArray(it)) })
    }

    fun onWant(peerKey: ByteArray, j: JSONObject): List<Long> = db.tx { c ->
        val groupId = gid(j)?.let { groupIdByGid(c, it) }?.takeIf { isActive(c, it) } ?: return@tx emptyList()
        if (memberRow(c, groupId, peerKey) == null) return@tx emptyList()
        val wanted = ids(j).toSet()
        relayable(c, groupId, 1_000, since = joinedAt(c, groupId, peerKey)).filter { it.second in wanted }.map { it.first }.take(SYNC_WINDOW)
    }

    /** Request for the chain links we lack, to whoever just delivered a message. */
    fun wantFrame(groupId: Long, missing: List<String>): JSONObject? = db.tx { c ->
        val gid = gidOf(c, groupId) ?: return@tx null
        missing.takeIf { it.isNotEmpty() }?.let { JSONObject().put("g", PeerWire.b64(gid)).put("ids", JSONArray(it.take(SYNC_WINDOW))) }
    }

    // ---------------------------------------------------------------- Files

    /** Group files to ask this member (their author) for. */
    fun downloadRequests(peerId: Long): List<Pair<String, ByteArray>> = db.tx { c ->
        c.prepareStatement(
            "SELECT m.uuid, g.gid FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id " +
                "WHERE m.sender_id = ? AND m.outgoing = 0 AND m.kind = 'FILE' AND m.file_state = 'REQUESTED' AND g.state = 'ACTIVE'"
        ).use { it.setLong(1, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1) to r.getBytes(2)) } } }
    }

    /** Data is accepted only from the file's author, for a file we asked for, as announced. */
    fun beginIncomingFile(peerId: Long, gid: ByteArray, uuid: String, size: Long, sha: ByteArray): FileSlot? = db.tx { c ->
        c.prepareStatement(
            "SELECT m.id, m.file_size, m.file_sha FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id " +
                "WHERE g.gid = ? AND g.state = 'ACTIVE' AND m.uuid = ? AND m.outgoing = 0 AND m.sender_id = ? AND m.kind = 'FILE' AND m.file_state = 'REQUESTED'"
        ).use {
            it.setBytes(1, gid); it.setString(2, uuid); it.setLong(3, peerId)
            it.executeQuery().use { r ->
                if (!r.next()) return@tx null
                FileSlot(r.getLong(1), r.getLong(2), r.getBytes(3)).takeIf { s -> s.size == size && MessageDigest.isEqual(s.sha, sha) }
            }
        }
    }

    /** One of my group files, asked for by a member it was meant for. */
    fun outgoingFile(peerId: Long, gid: ByteArray, uuid: String): ChatMessage? {
        val id = db.tx { c ->
            c.prepareStatement(
                "SELECT m.id FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE g.gid = ? AND m.uuid = ? AND m.outgoing = 1 " +
                    "AND m.kind = 'FILE' AND m.file_state = 'READY' AND EXISTS (SELECT 1 FROM group_deliveries d WHERE d.message_id = m.id AND d.peer_id = ?)"
            ).use {
                it.setBytes(1, gid); it.setString(2, uuid); it.setLong(3, peerId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
            }
        } ?: return null
        return store.message(id)
    }

    // ---------------------------------------------------------------- Reactions, edits, deletions

    /** My reaction to a group message: to every member. */
    fun setReaction(messageId: Long, emoji: String?) {
        val e = emoji?.takeIf { it in PeerWire.QUICK_REACTIONS }
        db.tx { c ->
            val (groupId, uuid) = c.prepareStatement("SELECT contact_id, uuid FROM messages WHERE id = ? AND kind != 'NOTICE'").use {
                it.setLong(1, messageId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getString(2) else null }
            } ?: return@tx
            val gid = gidOf(c, groupId) ?: return@tx
            c.prepareStatement("UPDATE messages SET my_reaction = ?, reaction_sync = 0 WHERE id = ?").use { it.setString(1, e); it.setLong(2, messageId); it.executeUpdate() }
            val payload = JSONObject().put("id", uuid).put("e", e.orEmpty()).put("g", PeerWire.b64(gid))
            ensurePeers(c, groupId)
            peerIds(c, groupId).forEach { enqueue(c, it, PeerWire.REACTION, payload) }
        }
        store.changed()
    }

    fun incomingReaction(peerId: Long, peerKey: ByteArray, gid: ByteArray, uuid: String, emoji: String?) {
        db.tx { c ->
            val groupId = memberGroup(c, peerKey, gid) ?: return@tx
            val messageId = c.prepareStatement("SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND kind != 'NOTICE'").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
            } ?: return@tx
            if (emoji == null) c.prepareStatement("DELETE FROM group_reactions WHERE message_id = ? AND peer_id = ?").use {
                it.setLong(1, messageId); it.setLong(2, peerId); it.executeUpdate()
            } else c.prepareStatement("INSERT OR REPLACE INTO group_reactions(message_id, peer_id, emoji) VALUES (?, ?, ?)").use {
                it.setLong(1, messageId); it.setLong(2, peerId); it.setString(3, emoji); it.executeUpdate()
            }
        }
        store.changed()
    }

    /**
     * A member edited one of THEIR messages. Before the first edit the signed original body is kept
     * in g_meta ("ob"), so copies passed on later still verify.
     */
    fun incomingEdit(peerId: Long, peerKey: ByteArray, gid: ByteArray, uuid: String, text: String) {
        db.tx { c ->
            val groupId = memberGroup(c, peerKey, gid) ?: return@tx
            val row = c.prepareStatement("SELECT id, kind, body, g_meta FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND sender_id = ? AND kind IN ('TEXT', 'FILE')").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.setLong(3, peerId)
                it.executeQuery().use { r -> if (r.next()) arrayOf<Any?>(r.getLong(1), r.getString(2), r.getString(3), r.getString(4)) else null }
            } ?: return@tx
            val id = row[0] as Long
            if (row[1] == "TEXT") {
                // A poll can't be edited (nor a text turned into one): the votes refer to its options.
                if (Polls.parse(row[2] as String) != null || Polls.parse(text) != null) return@tx
                // Nor a location (the point is what was shared).
                if (Locations.parse(row[2] as String) != null || Locations.parse(text) != null) return@tx
                val meta = (row[3] as String?)?.let(::JSONObject)?.let { if (!it.has("ob")) it.put("ob", row[2] as String) else it }
                c.prepareStatement("UPDATE messages SET body = ?, edited = 1, g_meta = ? WHERE id = ?").use {
                    it.setString(1, text); it.setString(2, meta?.toString()); it.setLong(3, id); it.executeUpdate()
                }
            } else c.prepareStatement("UPDATE messages SET caption = ?, edited = 1 WHERE id = ?").use {
                it.setString(1, PeerWire.caption(text)); it.setLong(2, id); it.executeUpdate()
            }
        }
        store.changed()
    }

    /** A member deleted one of THEIR messages for everyone (only the author can). */
    fun incomingDelete(peerId: Long, peerKey: ByteArray, gid: ByteArray, uuid: String) {
        val refs = db.tx { c ->
            val groupId = memberGroup(c, peerKey, gid) ?: return@tx emptyList()
            val refs = c.prepareStatement("SELECT file_ref FROM messages WHERE contact_id = ? AND uuid = ? AND sender_id = ? AND file_ref IS NOT NULL").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.setLong(3, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            val n = c.prepareStatement(
                "UPDATE messages SET kind = 'NOTICE', body = ?, edited = 0, expire_ms = NULL, expires_at = NULL, reply_to = NULL, g_meta = NULL, " +
                    "my_reaction = NULL, peer_reaction = NULL, file_name = NULL, file_mime = NULL, file_size = NULL, file_sha = NULL, file_ref = NULL, " +
                    "file_key = NULL, file_state = NULL, caption = NULL WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND sender_id = ?"
            ).use { it.setString(1, PeerStore.NOTICE_DELETED); it.setLong(2, groupId); it.setString(3, uuid); it.setLong(4, peerId); it.executeUpdate() }
            if (n > 0) for (table in listOf("group_reactions", "poll_votes")) c.prepareStatement("DELETE FROM $table WHERE message_id IN (SELECT id FROM messages WHERE contact_id = ? AND uuid = ?)").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.executeUpdate()
            } else {
                // Not here yet: kept out when it arrives (bounded, bound to this author).
                val now = System.currentTimeMillis()
                val recent = c.prepareStatement("SELECT COUNT(*) FROM tombstones WHERE contact_id = ? AND created_at > ?").use {
                    it.setLong(1, groupId); it.setLong(2, now - TOMBSTONE_KEEP_MS); it.executeQuery().use { r -> r.next(); r.getInt(1) }
                }
                if (recent < MAX_TOMBSTONES) c.prepareStatement("INSERT OR IGNORE INTO tombstones(contact_id, uuid, created_at) VALUES (?, ?, ?)").use {
                    it.setLong(1, groupId); it.setString(2, "$uuid|$peerId"); it.setLong(3, now); it.executeUpdate()
                }
            }
            refs
        }
        refs.forEach(store.files::delete)
        store.changed()
    }

    // ---------------------------------------------------------------- Polls

    /** My vote in a poll ([choices] empty = vote removed): saved, then to every member. */
    fun vote(messageId: Long, choices: Collection<Int>): Boolean {
        val ok = db.tx { c ->
            val (groupId, uuid, body) = c.prepareStatement("SELECT contact_id, uuid, body FROM messages WHERE id = ? AND kind = 'TEXT'").use {
                it.setLong(1, messageId); it.executeQuery().use { r -> if (r.next()) Triple(r.getLong(1), r.getString(2), r.getString(3)) else null }
            } ?: return@tx false
            val gid = gidOf(c, groupId) ?: return@tx false
            val poll = Polls.parse(body) ?: return@tx false
            val valid = Polls.validChoices(poll, choices)
            saveVote(c, messageId, myKey, valid)
            // Only my latest vote matters: an older one still waiting is dropped.
            c.prepareStatement("DELETE FROM group_outbox WHERE type = ? AND instr(payload, ?) > 0").use {
                it.setInt(1, PeerWire.POLL_VOTE.toInt()); it.setString(2, JSONObject().put("id", uuid).toString().removeSurrounding("{", "}")); it.executeUpdate()
            }
            val payload = JSONObject().put("g", PeerWire.b64(gid)).put("id", uuid).put("o", JSONArray(valid))
            ensurePeers(c, groupId)
            peerIds(c, groupId).forEach { enqueue(c, it, PeerWire.POLL_VOTE, payload) }
            true
        }
        if (ok) store.changed()
        return ok
    }

    /** A member's vote: only directly from them (never relayed), only for a poll in a group we share. */
    fun onPollVote(peerKey: ByteArray, j: JSONObject) {
        val gid = gid(j) ?: return
        val uuid = j.optString("id").takeIf(PeerWire::isValidId) ?: return
        val arr = j.optJSONArray("o") ?: JSONArray()
        val choices = (0 until minOf(arr.length(), Polls.MAX_OPTIONS)).map { arr.optInt(it, -1) }
        val saved = db.tx { c ->
            val groupId = memberGroup(c, peerKey, gid) ?: return@tx false
            val (messageId, body) = c.prepareStatement("SELECT id, body FROM messages WHERE contact_id = ? AND uuid = ? AND kind = 'TEXT'").use {
                it.setLong(1, groupId); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getString(2) else null }
            } ?: return@tx false
            val poll = Polls.parse(body) ?: return@tx false
            saveVote(c, messageId, peerKey, Polls.validChoices(poll, choices))
            true
        }
        if (saved) store.changed()
    }

    /** The group's polls with the votes of its current members (names as I see them; mine apart). */
    fun polls(groupId: Long): Map<Long, PollView> = db.tx { c ->
        val parsed = c.prepareStatement("SELECT id, body FROM messages WHERE contact_id = ? AND kind = 'TEXT' AND substr(body, 1, 1) = ?").use {
            it.setLong(1, groupId); it.setString(2, "⁣")
            it.executeQuery().use { r -> buildMap { while (r.next()) Polls.parse(r.getString(2))?.let { p -> put(r.getLong(1), p) } } }
        }
        if (parsed.isEmpty()) return@tx emptyMap()
        val me = myKey
        val names = members(c, groupId).filter { !it.isMe }.associate { PeerWire.b64(it.key) to displayName(c, it) }
        val votes = mutableMapOf<Long, MutableList<Pair<ByteArray, List<Int>>>>()
        c.prepareStatement("SELECT v.message_id, v.voter_key, v.options FROM poll_votes v JOIN messages m ON m.id = v.message_id WHERE m.contact_id = ?").use {
            it.setLong(1, groupId)
            it.executeQuery().use { r ->
                while (r.next()) votes.getOrPut(r.getLong(1)) { mutableListOf() }.add(r.getBytes(2) to r.getString(3).split(',').mapNotNull(String::toIntOrNull))
            }
        }
        parsed.mapValues { (id, poll) ->
            // Only members still in the group (or me) count.
            val list = votes[id].orEmpty().filter { (k, ch) -> ch.isNotEmpty() && (k.contentEquals(me) || PeerWire.b64(k) in names) }
            val mine = list.firstOrNull { it.first.contentEquals(me) }?.second?.filter { it in poll.options.indices }?.toSet().orEmpty()
            val voters = poll.options.indices.map { i ->
                list.filter { (k, ch) -> i in ch && !k.contentEquals(me) }.mapNotNull { names[PeerWire.b64(it.first)] }
            }
            PollView(poll, voters, mine, list.size)
        }
    }

    private fun saveVote(c: Connection, messageId: Long, voter: ByteArray, choices: List<Int>) =
        c.prepareStatement("INSERT OR REPLACE INTO poll_votes(message_id, voter_key, options, updated_at) VALUES (?, ?, ?, ?)").use {
            it.setLong(1, messageId); it.setBytes(2, voter); it.setString(3, choices.joinToString(",")); it.setLong(4, System.currentTimeMillis())
            it.executeUpdate()
        }

    // ---------------------------------------------------------------- "Let's add each other"
    //
    // Two members who are not contacts already have each other's keys (from a member list signed
    // by an admin): they become contacts only if BOTH ask. They stay unverified until they compare
    // the safety code.

    class PeerRequest(val contactId: Long, val name: String, val groupName: String?, val receivedAt: Long)

    enum class Relation { CONTACT, NONE, REQUESTED, ASKED, BLOCKED }

    enum class RequestResult { IGNORED, NEW, CONTACT }

    /** Requests from members who want to add me (not blocked, still hidden group peers). */
    fun peerRequests(): List<PeerRequest> = db.tx { c ->
        c.prepareStatement(
            "SELECT r.contact_id, k.name, r.group_name, r.created_at FROM peer_requests r JOIN contacts k ON k.id = r.contact_id " +
                "WHERE r.outgoing = 0 AND k.blocked = 0 AND k.kind = 'GROUP_PEER' ORDER BY r.created_at DESC"
        ).use { st -> st.executeQuery().use { r -> buildList { while (r.next()) add(PeerRequest(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4))) } } }
    }

    /** For the member list: each other member (key b64) and where I stand with them. */
    fun relations(groupId: Long): Map<String, Relation> = db.tx { c ->
        members(c, groupId).filter { !it.isMe }.associate { m ->
            val row = c.prepareStatement(
                "SELECT k.kind, k.blocked, r.outgoing FROM contacts k LEFT JOIN peer_requests r ON r.contact_id = k.id WHERE k.noise_key = ? AND k.kind != 'GROUP'"
            ).use {
                it.setBytes(1, m.key)
                it.executeQuery().use { r -> if (r.next()) Triple(r.getString(1), r.getInt(2) == 1, r.getObject(3)?.let { _ -> r.getInt(3) }) else null }
            }
            PeerWire.b64(m.key) to when {
                row == null -> Relation.NONE
                row.second -> Relation.BLOCKED
                row.first == "CONTACT" -> Relation.CONTACT
                row.third == 1 -> Relation.REQUESTED
                row.third == 0 -> Relation.ASKED
                else -> Relation.NONE
            }
        }
    }

    /**
     * I ask a member of [groupId] (not my contact) to add each other; if they had already asked, we
     * become contacts now. Returns the peer's contact row (to wake), or null.
     */
    fun requestContact(groupId: Long, memberKey: ByteArray): Long? {
        val id = db.tx { c ->
            val gid = gidOf(c, groupId) ?: return@tx null
            if (memberGroup(c, memberKey, gid) == null || memberKey.contentEquals(myKey)) return@tx null
            ensurePeers(c, groupId)
            val peerId = groupPeerId(c, memberKey) ?: return@tx null
            when (requestState(c, peerId)) {
                0 -> acceptNow(c, peerId)
                1 -> Unit
                else -> {
                    val groupName = displayNameOfGroup(c, groupId)
                    putRequest(c, peerId, outgoing = 1, groupName)
                    enqueue(c, peerId, PeerWire.PEER_REQUEST, JSONObject().put("n", identity.name).put("gn", groupName))
                }
            }
            peerId
        }
        if (id != null) store.changed()
        return id
    }

    /**
     * A member asks to add each other. Only from a hidden group peer that shares an active group with
     * me; the group shown is one of OURS (their "gn" only picks among the shared ones). A request I
     * declined is not shown again for a week.
     */
    fun onPeerRequest(peerId: Long, peerKey: ByteArray, j: JSONObject): RequestResult {
        val result = db.tx { c ->
            if (groupPeerId(c, peerKey) != peerId) return@tx RequestResult.IGNORED
            val shared = sharedGroups(c, peerKey).map { displayNameOfGroup(c, it.first) }
            if (shared.isEmpty()) return@tx RequestResult.IGNORED
            val now = System.currentTimeMillis()
            when (requestState(c, peerId)) {
                1 -> { acceptNow(c, peerId); return@tx RequestResult.CONTACT }
                0 -> return@tx RequestResult.IGNORED
                2 -> if (requestTime(c, peerId) > now - DECLINE_KEEP_MS) return@tx RequestResult.IGNORED
            }
            val asked = PeerWire.displayText(j.optString("gn"), MAX_NAME)
            putRequest(c, peerId, outgoing = 0, shared.firstOrNull { it == asked } ?: shared.first())
            RequestResult.NEW
        }
        if (result != RequestResult.IGNORED) store.changed()
        return result
    }

    fun acceptPeerRequest(contactId: Long): Boolean {
        val ok = db.tx { c ->
            if (requestState(c, contactId) != 0 || groupPeerIdOf(c, contactId) == null) return@tx false
            acceptNow(c, contactId)
            true
        }
        if (ok) store.changed()
        return ok
    }

    fun declinePeerRequest(contactId: Long) {
        db.tx { c ->
            c.prepareStatement("UPDATE peer_requests SET outgoing = 2, created_at = ? WHERE contact_id = ? AND outgoing = 0").use {
                it.setLong(1, System.currentTimeMillis()); it.setLong(2, contactId); it.executeUpdate()
            }
        }
        store.changed()
    }

    /**
     * They accepted my request (PEER_ACCEPT, or a private message right after accepting: their "yes"
     * may arrive after it). True = we are now contacts.
     */
    fun onPeerAccept(peerId: Long): Boolean {
        val ok = db.tx { c ->
            if (groupPeerIdOf(c, peerId) == null || requestState(c, peerId) != 1) return@tx false
            upgradeToContact(c, peerId)
            true
        }
        if (ok) store.changed()
        return ok
    }

    private fun acceptNow(c: Connection, peerId: Long) {
        upgradeToContact(c, peerId)
        enqueue(c, peerId, PeerWire.PEER_ACCEPT, JSONObject())
    }

    /** From hidden group peer to real contact: Invisible as every desktop contact, not verified. */
    private fun upgradeToContact(c: Connection, peerId: Long) {
        val groupName = c.prepareStatement("SELECT group_name FROM peer_requests WHERE contact_id = ?").use {
            it.setLong(1, peerId); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
        }
        val n = c.prepareStatement("UPDATE contacts SET kind = 'CONTACT', status = 'ACTIVE', verified = 'NONE' WHERE id = ? AND kind = 'GROUP_PEER'").use {
            it.setLong(1, peerId); it.executeUpdate()
        }
        c.prepareStatement("DELETE FROM peer_requests WHERE contact_id = ?").use { it.setLong(1, peerId); it.executeUpdate() }
        if (n > 0) notice(c, peerId, "Ora siete contatti" + (groupName?.let { " (dal gruppo «$it»)" } ?: "") +
            ". Non è verificato: confrontate il codice di sicurezza.")
    }

    /** 0 = they asked, 1 = I asked, 2 = theirs, declined; null = nothing. */
    private fun requestState(c: Connection, peerId: Long): Int? =
        c.prepareStatement("SELECT outgoing FROM peer_requests WHERE contact_id = ?").use {
            it.setLong(1, peerId); it.executeQuery().use { r -> if (r.next()) r.getInt(1) else null }
        }

    private fun requestTime(c: Connection, peerId: Long): Long =
        c.prepareStatement("SELECT created_at FROM peer_requests WHERE contact_id = ?").use {
            it.setLong(1, peerId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L }
        }

    private fun putRequest(c: Connection, peerId: Long, outgoing: Int, groupName: String?) =
        c.prepareStatement("INSERT OR REPLACE INTO peer_requests(contact_id, outgoing, group_name, created_at) VALUES (?, ?, ?, ?)").use {
            it.setLong(1, peerId); it.setInt(2, outgoing); it.setString(3, groupName); it.setLong(4, System.currentTimeMillis()); it.executeUpdate()
        }

    /** The hidden (not blocked) group-peer row with this key. */
    private fun groupPeerId(c: Connection, key: ByteArray): Long? =
        c.prepareStatement("SELECT id FROM contacts WHERE noise_key = ? AND kind = 'GROUP_PEER' AND blocked = 0").use {
            it.setBytes(1, key); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
        }

    private fun groupPeerIdOf(c: Connection, id: Long): Long? =
        c.prepareStatement("SELECT id FROM contacts WHERE id = ? AND kind = 'GROUP_PEER' AND blocked = 0").use {
            it.setLong(1, id); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
        }

    private fun displayNameOfGroup(c: Connection, groupId: Long): String =
        c.prepareStatement("SELECT name FROM contacts WHERE id = ? AND kind = 'GROUP'").use {
            it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getString(1) else "" }
        }

    // ---------------------------------------------------------------- Seen

    /** Group chat opened: read receipts to the authors (only if opted in), then seen. */
    fun markSeen(groupId: Long) {
        if (store.readReceipts()) db.tx { c ->
            val gid = gidOf(c, groupId) ?: return@tx
            val byAuthor = mutableMapOf<Long, MutableList<String>>()
            c.prepareStatement(
                "SELECT m.sender_id, m.uuid FROM messages m JOIN contacts k ON k.id = m.sender_id WHERE m.contact_id = ? AND m.outgoing = 0 " +
                    "AND m.state = 'RECEIVED' AND m.kind != 'NOTICE' AND k.blocked = 0 " +
                    "AND EXISTS (SELECT 1 FROM group_members gm WHERE gm.group_id = m.contact_id AND gm.member_key = k.noise_key)"
            ).use {
                it.setLong(1, groupId)
                it.executeQuery().use { r -> while (r.next()) byAuthor.getOrPut(r.getLong(1)) { mutableListOf() }.add(r.getString(2)) }
            }
            byAuthor.forEach { (author, uuids) ->
                uuids.chunked(PeerWire.READ_BATCH).forEach { enqueue(c, author, PeerWire.GROUP_READ, JSONObject().put("g", PeerWire.b64(gid)).put("ids", JSONArray(it))) }
            }
        }
        store.markSeen(groupId)
    }

    // ---------------------------------------------------------------- Outbox

    class OutboxItem(val id: Long, val type: Byte, val payload: String)

    fun outbox(peerId: Long): List<OutboxItem> = db.tx { c ->
        c.prepareStatement("SELECT id, type, payload FROM group_outbox WHERE peer_id = ? ORDER BY id LIMIT 200").use {
            it.setLong(1, peerId); it.executeQuery().use { r -> buildList { while (r.next()) add(OutboxItem(r.getLong(1), r.getInt(2).toByte(), r.getString(3))) } }
        }
    }

    fun outboxSent(id: Long) = db.tx { c -> c.prepareStatement("DELETE FROM group_outbox WHERE id = ?").use { it.setLong(1, id); it.executeUpdate() } }

    /** Hidden member contacts no longer needed (no shared active group, nothing to send). */
    fun cleanup() = db.tx { c -> cleanupPeers(c) }

    // ================================================================ Internals

    private fun enqueue(c: Connection, peerId: Long, type: Byte, payload: JSONObject) {
        c.prepareStatement("INSERT INTO group_outbox(peer_id, type, payload, created_at) VALUES (?, ?, ?, ?)").use {
            it.setLong(1, peerId); it.setInt(2, type.toInt()); it.setString(3, payload.toString()); it.setLong(4, System.currentTimeMillis()); it.executeUpdate()
        }
    }

    /** The list to every member, plus [extra] (a removed member, so they know). [removedKey]: "rm". */
    private fun broadcastRoster(c: Connection, groupId: Long, extra: Collection<Long> = emptyList(), removedKey: ByteArray? = null) {
        val g = loadGroup(c, groupId) ?: return
        ensurePeers(c, groupId)
        val payload = JSONObject().put("g", PeerWire.b64(g.gid)).put("e", g.epoch).put("n", g.name).put("s", PeerWire.b64(myKey))
            .apply { removedKey?.let { put("rm", PeerWire.b64(it)) } }
            .put("m", JSONArray().apply {
                g.members.forEach { m ->
                    put(JSONObject().put("k", PeerWire.b64(m.key)).put("o", PeerWire.b64(m.onion)).put("n", m.name).put("a", m.admin).put("t", m.joinedAt)
                        .apply { m.signKey?.let { put("sk", PeerWire.b64(it)) } })
                }
            })
        (peerIds(c, groupId) + extra).distinct().forEach { enqueue(c, it, PeerWire.GROUP_ROSTER, payload) }
    }

    private fun createGroupRow(c: Connection, name: String, gid: ByteArray): Long {
        val id = c.prepareStatement(
            // Random, unusable keys: nobody can connect "as the group".
            "INSERT INTO contacts(name, noise_key, onion_key, pq, created_at, status, kind) VALUES (?, ?, ?, 0, ?, 'ACTIVE', 'GROUP')",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use {
            it.setString(1, name); it.setBytes(2, ByteArray(32).also(random::nextBytes)); it.setBytes(3, ByteArray(32)); it.setLong(4, System.currentTimeMillis())
            it.executeUpdate(); it.generatedKeys.use { k -> k.next(); k.getLong(1) }
        }
        c.prepareStatement("INSERT INTO chat_groups(contact_id, gid, epoch, state) VALUES (?, ?, 0, 'ACTIVE')").use {
            it.setLong(1, id); it.setBytes(2, gid); it.executeUpdate()
        }
        return id
    }

    private fun insertMember(c: Connection, groupId: Long, m: GroupMember) {
        c.prepareStatement("INSERT OR REPLACE INTO group_members(group_id, member_key, onion_key, name, admin, joined_at, sign_key) VALUES (?, ?, ?, ?, ?, ?, ?)").use {
            it.setLong(1, groupId); it.setBytes(2, m.key); it.setBytes(3, m.onion); it.setString(4, m.name); it.setInt(5, if (m.admin) 1 else 0)
            it.setLong(6, m.joinedAt.takeIf { t -> t > 0 } ?: System.currentTimeMillis()); it.setBytes(7, m.signKey); it.executeUpdate()
        }
    }

    private fun deleteMember(c: Connection, groupId: Long, key: ByteArray) =
        c.prepareStatement("DELETE FROM group_members WHERE group_id = ? AND member_key = ?").use { it.setLong(1, groupId); it.setBytes(2, key); it.executeUpdate() }

    /**
     * Every member (except me) needs a contact row to connect to: my contact with the same key, or
     * a hidden one (GROUP_PEER, Tor only) that can't write to me privately.
     */
    private fun ensurePeers(c: Connection, groupId: Long) {
        for (m in members(c, groupId)) {
            if (m.isMe) continue
            val existing = c.prepareStatement("SELECT id, kind FROM contacts WHERE noise_key = ?").use {
                it.setBytes(1, m.key); it.executeQuery().use { r -> if (r.next()) r.getLong(1) to r.getString(2) else null }
            }
            when {
                existing == null -> c.prepareStatement(
                    "INSERT INTO contacts(name, noise_key, onion_key, pq, created_at, status, kind) VALUES (?, ?, ?, 0, ?, 'ACTIVE', 'GROUP_PEER')"
                ).use { it.setString(1, m.name); it.setBytes(2, m.key); it.setBytes(3, m.onion); it.setLong(4, System.currentTimeMillis()); it.executeUpdate() }
                existing.second == "GROUP_PEER" -> c.prepareStatement("UPDATE contacts SET onion_key = ?, name = ? WHERE id = ?").use {
                    it.setBytes(1, m.onion); it.setString(2, m.name); it.setLong(3, existing.first); it.executeUpdate()
                }
            }
        }
    }

    /** Contact rows of the members, me excluded. */
    private fun peerIds(c: Connection, groupId: Long): List<Long> =
        members(c, groupId).filter { !it.isMe }.mapNotNull { contactIdByKey(c, it.key) }

    private fun cleanupPeers(c: Connection) = c.createStatement().use {
        it.executeUpdate(
            "DELETE FROM contacts WHERE kind = 'GROUP_PEER' " +
                "AND NOT EXISTS (SELECT 1 FROM group_members gm JOIN chat_groups g ON g.contact_id = gm.group_id WHERE g.state = 'ACTIVE' AND gm.member_key = contacts.noise_key) " +
                "AND NOT EXISTS (SELECT 1 FROM group_outbox o WHERE o.peer_id = contacts.id)"
        )
    }

    private fun dropQueuedForNonMembers(c: Connection, groupId: Long) {
        val peers = peerIds(c, groupId)
        val keep = if (peers.isEmpty()) "" else "AND peer_id NOT IN (${peers.joinToString(",")})"
        c.prepareStatement("DELETE FROM group_deliveries WHERE state = 'QUEUED' $keep AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)").use { it.setLong(1, groupId); it.executeUpdate() }
        c.prepareStatement("DELETE FROM group_relays WHERE 1 = 1 $keep AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)").use { it.setLong(1, groupId); it.executeUpdate() }
    }

    private fun dropAllQueued(c: Connection, groupId: Long) {
        c.prepareStatement("DELETE FROM group_deliveries WHERE state = 'QUEUED' AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)").use { it.setLong(1, groupId); it.executeUpdate() }
        c.prepareStatement("DELETE FROM group_relays WHERE message_id IN (SELECT id FROM messages WHERE contact_id = ?)").use { it.setLong(1, groupId); it.executeUpdate() }
        c.prepareStatement("UPDATE messages SET state = 'SENT' WHERE contact_id = ? AND outgoing = 1 AND state = 'QUEUED'").use { it.setLong(1, groupId); it.executeUpdate() }
    }

    private fun notice(c: Connection, groupId: Long, text: String) {
        c.prepareStatement("INSERT INTO messages(uuid, contact_id, outgoing, kind, body, timestamp, state) VALUES (?, ?, 0, 'NOTICE', ?, ?, 'SEEN')").use {
            it.setString(1, UUID.randomUUID().toString()); it.setLong(2, groupId); it.setString(3, text); it.setLong(4, System.currentTimeMillis()); it.executeUpdate()
        }
    }

    private fun rename(c: Connection, groupId: Long, name: String) =
        c.prepareStatement("UPDATE contacts SET name = ? WHERE id = ? AND kind = 'GROUP'").use { it.setString(1, name); it.setLong(2, groupId); it.executeUpdate() }

    private fun deleteInvite(c: Connection, id: Long) = c.prepareStatement("DELETE FROM group_invites WHERE id = ?").use { it.setLong(1, id); it.executeUpdate() }

    private fun bumpEpoch(c: Connection, groupId: Long) =
        c.prepareStatement("UPDATE chat_groups SET epoch = epoch + 1 WHERE contact_id = ?").use { it.setLong(1, groupId); it.executeUpdate() }

    private fun setState(c: Connection, groupId: Long, state: String) =
        c.prepareStatement("UPDATE chat_groups SET state = ? WHERE contact_id = ?").use { it.setString(1, state); it.setLong(2, groupId); it.executeUpdate() }

    private fun setMessageState(c: Connection, messageId: Long, state: String) =
        c.prepareStatement("UPDATE messages SET state = ? WHERE id = ?").use { it.setString(1, state); it.setLong(2, messageId); it.executeUpdate() }

    private fun groupIdByGid(c: Connection, gid: ByteArray): Long? =
        c.prepareStatement("SELECT contact_id FROM chat_groups WHERE gid = ?").use { it.setBytes(1, gid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null } }

    private fun gidOf(c: Connection, groupId: Long): ByteArray? =
        c.prepareStatement("SELECT gid FROM chat_groups WHERE contact_id = ? AND state = 'ACTIVE'").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getBytes(1) else null } }

    private fun state(c: Connection, groupId: Long): String? =
        c.prepareStatement("SELECT state FROM chat_groups WHERE contact_id = ?").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null } }

    private fun isActive(c: Connection, groupId: Long) = state(c, groupId) == GroupInfo.ACTIVE

    private fun nameTs(c: Connection, groupId: Long): Long =
        c.prepareStatement("SELECT name_ts FROM chat_groups WHERE contact_id = ?").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L } }

    /** Roster name and signing key of a member (null = not in the group). */
    private fun memberRow(c: Connection, groupId: Long, key: ByteArray): Pair<String, ByteArray?>? =
        c.prepareStatement("SELECT name, sign_key FROM group_members WHERE group_id = ? AND member_key = ?").use {
            it.setLong(1, groupId); it.setBytes(2, key); it.executeQuery().use { r -> if (r.next()) r.getString(1) to r.getBytes(2) else null }
        }

    /** The active group with this id, if [key] is one of its members. */
    private fun memberGroup(c: Connection, key: ByteArray, gid: ByteArray): Long? =
        groupIdByGid(c, gid)?.takeIf { isActive(c, it) && memberRow(c, it, key) != null }

    private fun joinedAt(c: Connection, groupId: Long, key: ByteArray): Long =
        c.prepareStatement("SELECT joined_at FROM group_members WHERE group_id = ? AND member_key = ?").use {
            it.setLong(1, groupId); it.setBytes(2, key); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else Long.MAX_VALUE }
        }

    private fun contactIdByKey(c: Connection, key: ByteArray): Long? =
        c.prepareStatement("SELECT id FROM contacts WHERE noise_key = ? AND kind != 'GROUP'").use { it.setBytes(1, key); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null } }

    private fun isBlocked(c: Connection, id: Long): Boolean =
        c.prepareStatement("SELECT blocked FROM contacts WHERE id = ?").use { it.setLong(1, id); it.executeQuery().use { r -> !r.next() || r.getInt(1) == 1 } }

    private fun isRealContact(c: Connection, id: Long): Boolean =
        c.prepareStatement("SELECT 1 FROM contacts WHERE id = ? AND kind = 'CONTACT' AND status = 'ACTIVE' AND blocked = 0").use {
            it.setLong(1, id); it.executeQuery().use { r -> r.next() }
        }

    private fun exists(c: Connection, groupId: Long, uuid: String, anyKind: Boolean = false): Boolean =
        c.prepareStatement("SELECT 1 FROM messages WHERE contact_id = ? AND uuid = ?${if (anyKind) "" else " AND kind != 'NOTICE'"}").use {
            it.setLong(1, groupId); it.setString(2, uuid); it.executeQuery().use { r -> r.next() }
        }

    private fun tombstoned(c: Connection, groupId: Long, key: String): Boolean =
        c.prepareStatement("SELECT 1 FROM tombstones WHERE contact_id = ? AND uuid = ?").use {
            it.setLong(1, groupId); it.setString(2, key); it.executeQuery().use { r -> r.next() }
        }

    private fun myMessage(c: Connection, gid: ByteArray, uuid: String): Long? =
        c.prepareStatement("SELECT m.id FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE g.gid = ? AND m.uuid = ? AND m.outgoing = 1").use {
            it.setBytes(1, gid); it.setString(2, uuid); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
        }

    private fun sharedGroups(c: Connection, key: ByteArray): List<Pair<Long, ByteArray>> =
        c.prepareStatement("SELECT g.contact_id, g.gid FROM chat_groups g JOIN group_members m ON m.group_id = g.contact_id WHERE g.state = 'ACTIVE' AND m.member_key = ?").use {
            it.setBytes(1, key); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1) to r.getBytes(2)) } }
        }

    private fun maxLamport(c: Connection, groupId: Long): Long =
        c.prepareStatement("SELECT MAX(lamport) FROM messages WHERE contact_id = ?").use { it.setLong(1, groupId); it.executeQuery().use { r -> if (r.next()) r.getLong(1) else 0L } }

    /** Latest group messages in chain order (newest first); local notices never count. */
    private fun lastUuids(c: Connection, groupId: Long, limit: Int, excluding: String? = null, relayableOnly: Boolean = false): List<String> =
        c.prepareStatement(
            "SELECT uuid FROM messages WHERE contact_id = ? AND uuid != ? AND kind != 'NOTICE' ${if (relayableOnly) "AND g_meta IS NOT NULL" else ""} " +
                "ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit"
        ).use {
            it.setLong(1, groupId); it.setString(2, excluding.orEmpty()); it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }

    private fun relayable(c: Connection, groupId: Long, limit: Int, since: Long): List<Pair<Long, String>> =
        c.prepareStatement(
            "SELECT id, uuid FROM messages WHERE contact_id = ? AND g_meta IS NOT NULL AND timestamp >= ? ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit"
        ).use {
            it.setLong(1, groupId); it.setLong(2, since - JOIN_TOLERANCE_MS)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1) to r.getString(2)) } }
        }

    private fun gid(j: JSONObject): ByteArray? =
        j.optString("g").takeIf { it.isNotEmpty() }?.let { runCatching { PeerWire.unb64(it) }.getOrNull() }?.takeIf { it.size == GID_LEN }

    private fun key32(j: JSONObject, name: String): ByteArray? =
        j.optString(name).takeIf { it.isNotEmpty() }?.let { runCatching { PeerWire.unb64(it) }.getOrNull() }?.takeIf { it.size == 32 }

    private fun ids(j: JSONObject): List<String> = j.optJSONArray("ids")?.let { arr ->
        (0 until minOf(arr.length(), MAX_IDS)).mapNotNull { arr.optString(it).takeIf(PeerWire::isValidId) }
    }.orEmpty()

    companion object {
        const val GID_LEN = 32
        /** Same limits as the phone (GroupManager / Models.kt). */
        const val MAX_MEMBERS = 20
        const val MAX_NAME = 40
        private const val MAX_INVITES = 50
        private const val PREV_COUNT = 2
        private const val MAX_PREV = 8
        private const val SYNC_WINDOW = 100
        private const val MAX_IDS = 200
        private const val TREE_K = 4
        private const val MAX_TREE_K = 8
        private const val MAX_DELEGATE_ITEMS = 60
        private const val JOIN_TOLERANCE_MS = 10 * 60_000L
        private const val TOMBSTONE_KEEP_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_TOMBSTONES = 500
        /** A declined "let's add each other" is not shown again for a week. */
        private const val DECLINE_KEEP_MS = 7L * 24 * 60 * 60 * 1000

        /** What the author signs (byte-identical to GroupManager.signedBytes). */
        fun signedBytes(
            gid: ByteArray, uuid: String, author: ByteArray, lamport: Long, ts: Long, prev: List<String>,
            kind: String, body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?, extra: String,
        ): ByteArray = (listOf(
            "kumo-group-v1", PeerWire.b64(gid), uuid, PeerWire.b64(author), lamport.toString(), ts.toString(), prev.joinToString(","),
            kind, body, mime, size.toString(), sha?.let(PeerWire::b64).orEmpty(), replyTo.orEmpty(),
        ) + listOfNotNull(extra.takeIf { it.isNotEmpty() })).joinToString("\u0000").toByteArray(Charsets.UTF_8)

        /** Signed extra fields, only if present (same order as the phone). */
        fun extras(expireMs: Long?, viewOnce: Boolean, caption: String?, timedGroup: String?): String =
            listOfNotNull(expireMs?.let { "x=$it" }, "v=1".takeIf { viewOnce }, timedGroup?.let { "g=$it" }, caption?.let { "c=$it" }).joinToString(";")

        private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (d != 0) return d
            }
            return a.size - b.size
        }
    }
}
