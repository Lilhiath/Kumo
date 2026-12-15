package com.example.tuio.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import com.example.tuio.crypto.IdentityManager
import com.example.tuio.net.PeerProtocol
import com.google.crypto.tink.subtle.Ed25519Verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Serverless groups.
 *
 * - Every group message is sent by its writer directly to each member, over the same encrypted
 *   Noise channel as 1:1 chats (fan-out). No shared group key: nothing to steal and nothing to
 *   revoke when someone leaves.
 * - The member list (\"roster\") is decided only by admins and has a version number (epoch).
 *   It is accepted only if it arrives, over the Noise-authenticated channel, from a member who is
 *   an admin in the current list; for a newcomer, from the contact who invited them.
 * - All group traffic uses the Invisible identity (Tor only): members never see each other's
 *   IP address and cannot link anyone's Fast identity.
 * - Members who are not my contacts become hidden contacts (status GROUP_PEER), used only for
 *   the group: no private chat, they disappear when we no longer share any group.
 *
 * Battery: receiving happens on the already-running onion service (no polling); transmitting only
 * when someone writes. No \"typing\" indicator and no read receipts in groups.
 */
class GroupManager internal constructor(
    private val repo: TuIoRepository,
    private val identity: IdentityManager,
) {
    private val db get() = repo.db
    private val random = SecureRandom()

    private fun myKey(): ByteArray = identity.identity(ConnectionMode.HIDDEN).publicKey
    private fun myOnion(): ByteArray = identity.onionPublicKey(ConnectionMode.HIDDEN)
    private fun myName(): String = identity.displayName.take(40).ifBlank { "Kumo" }

    // ================================================================ Observation (UI)

    fun observeGroup(groupId: Long): Flow<GroupInfo?> =
        repo.changes.map { loadGroup(groupId) }.flowOn(Dispatchers.IO)

    fun observeInvites(): Flow<List<GroupInvite>> =
        repo.changes.map { purgeStaleInvites(); loadInvites() }.flowOn(Dispatchers.IO)

    /**
     * Invites that no longer make sense and would stay stuck at the top of the list:
     * - for groups I am already in or that I left;
     * - accepted but unanswered for [STALE_INVITE_MS] (the inviter cancelled it or is gone).
     * No BLOBs in the parameters (SQLCipher would turn them into text): subqueries only.
     */
    private fun purgeStaleInvites() {
        db.execSQL(
            "DELETE FROM group_invites WHERE gid IN (SELECT gid FROM chat_groups WHERE state IN (?, ?))",
            arrayOf<Any>(GroupState.ACTIVE.name, GroupState.LEFT.name),
        )
        db.execSQL(
            "DELETE FROM group_invites WHERE accepted = 1 AND received_at < ?",
            arrayOf<Any>(System.currentTimeMillis() - STALE_INVITE_MS),
        )
    }

    suspend fun group(groupId: Long): GroupInfo? = repo.io { loadGroup(groupId) }

    /** Contacts I can invite to a group (real contacts, already connected, not blocked). */
    suspend fun candidates(): List<Contact> = repo.io {
        db.query(
            "SELECT * FROM contacts WHERE status = ? AND blocked = 0 ORDER BY name COLLATE NOCASE",
            arrayOf(ContactStatus.ACTIVE.name)
        ).use { c -> buildList { while (c.moveToNext()) add(with(repo) { c.toContact() }) } }
    }

    internal fun loadGroup(groupId: Long): GroupInfo? {
        val row = db.query("SELECT gid, epoch, state FROM chat_groups WHERE contact_id = ?", arrayOf(groupId))
            .use { if (it.moveToFirst()) Triple(it.getBlob(0), it.getLong(1), it.getString(2)) else null } ?: return null
        val name = repo.loadContact(groupId)?.name ?: return null
        val me = myKey()
        val members = db.query(
            "SELECT member_key, onion_key, name, admin, joined_at, sign_key FROM group_members WHERE group_id = ? ORDER BY joined_at, rowid",
            arrayOf(groupId)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = c.getBlob(0)
                    val isMe = key.contentEquals(me)
                    val contact = if (isMe) null else repo.findContactIdByKey(key)?.let(repo::loadContact)
                    val known = if (isMe) null else knownContact(key, contact)
                    val rosterName = c.getString(2)
                    add(
                        GroupMember(
                            key = key,
                            onionKey = c.getBlob(1),
                            rosterName = rosterName,
                            name = known?.name ?: rosterName,
                            admin = c.getLong(3) == 1L,
                            joinedAt = c.getLong(4),
                            contactId = contact?.id,
                            isMe = isMe,
                            isContact = known != null,
                            blocked = contact?.blocked == true,
                            signKey = if (c.isNull(5)) null else c.getBlob(5),
                            contactRequested = contact != null && known == null && hasRequest(contact.id, outgoing = true),
                        )
                    )
                }
            }
        }
        val pending = db.query("SELECT contact_id FROM group_pending WHERE group_id = ? ORDER BY created_at", arrayOf(groupId))
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            .mapNotNull(repo::loadContact)
        return GroupInfo(groupId, row.first, name, row.second, GroupState.valueOf(row.third), members, pending)
    }

    /**
     * My real contact behind a member: the same contact (same key, if it is an Invisible
     * contact) or the one linked in group_links. null = not among my contacts.
     */
    private fun knownContact(key: ByteArray, peer: Contact?): Contact? {
        if (peer != null && !peer.isGroupPeer) return peer
        val linked = db.query("SELECT contact_id FROM group_links WHERE member_key = ?", arrayOf(key))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        return repo.loadContact(linked)?.takeIf { !it.isGroupPeer && !it.isGroup && !it.isVault }
    }

    private fun linkContact(key: ByteArray, contactId: Long) {
        db.insert("group_links", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("member_key", key)
            put("contact_id", contactId)
        })
    }

    private fun loadInvites(): List<GroupInvite> =
        db.query(
            """
            SELECT i.id, i.gid, i.from_id, c.name, i.name, i.members, i.received_at, i.accepted
            FROM group_invites i JOIN contacts c ON c.id = i.from_id
            WHERE c.blocked = 0 ORDER BY i.received_at DESC
            """.trimIndent(),
            emptyArray()
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    GroupInvite(
                        id = c.getLong(0), gid = c.getBlob(1), fromId = c.getLong(2), fromName = c.getString(3),
                        groupName = c.getString(4), memberCount = c.getInt(5), receivedAt = c.getLong(6),
                        accepted = c.getLong(7) == 1L,
                    )
                )
            }
        }

    // ================================================================ User actions

    /**
     * Creates a group with me as admin and invites the chosen contacts. Invitees join when they
     * accept. Returns the group chat id.
     */
    suspend fun createGroup(name: String, contactIds: List<Long>): Long = repo.io {
        val clean = Sanitize.displayText(name, MAX_NAME).trim()
        require(clean.isNotBlank()) { "Nome mancante" }
        val now = System.currentTimeMillis()
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", clean)
            // Placeholder keys: the group chat connects to nobody (the members do).
            put("public_key", ByteArray(32).also(random::nextBytes))
            put("onion_key", ByteArray(32))
            put("mode", ConnectionMode.HIDDEN.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 1)
            put("status", ContactStatus.GROUP.name)
            put("created_at", now)
        })
        db.insert("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("contact_id", id)
            put("gid", ByteArray(GID_LEN).also(random::nextBytes))
            put("epoch", 1L)
            put("state", GroupState.ACTIVE.name)
        })
        insertMember(id, myKey(), myOnion(), myName(), admin = true, joinedAt = now, signKey = identity.groupSigningPublicKey())
        inviteNow(id, contactIds)
        repo.notifyChanged()
        repo.requestWork()
        id
    }

    /** An admin invites more contacts. Returns how many invites were sent. */
    suspend fun invite(groupId: Long, contactIds: List<Long>): Int = repo.io {
        val n = inviteNow(groupId, contactIds)
        repo.notifyChanged()
        repo.requestWork()
        n
    }

    private fun inviteNow(groupId: Long, contactIds: List<Long>): Int {
        val g = loadGroup(groupId) ?: return 0
        if (!g.iAmAdmin) return 0
        var room = g.freeSlots
        var sent = 0
        for (cid in contactIds.distinct()) {
            if (room <= 0) break
            val c = repo.loadContact(cid) ?: continue
            if (!c.canJoinGroups) continue
            if (g.pending.any { it.id == cid } || g.members.any { it.contactId == cid }) continue
            db.insert("group_pending", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                put("group_id", groupId)
                put("contact_id", cid)
                put("created_at", System.currentTimeMillis())
            })
            enqueue(cid, PeerProtocol.GROUP_INVITE, JSONObject().put("g", b64(g.gid)).put("n", g.name).put("c", g.members.size))
            // Notice just for me: "You invited Bob" (the others will see when he joins).
            repo.insertGroupEvent(groupId, GroupEvent.INVITED, null, c.name)
            room--
            sent++
        }
        return sent
    }

    /** Cancels an invite not yet accepted. */
    suspend fun cancelInvite(groupId: Long, contactId: Long) = repo.io {
        db.delete("group_pending", "group_id = ? AND contact_id = ?", arrayOf(groupId, contactId))
        dropQueuedInvites(groupId, contactId)
        repo.notifyChanged()
    }

    /** Invites not yet sent (to one contact, or to all if [contactId] is null): they will not be sent. */
    private fun dropQueuedInvites(groupId: Long, contactId: Long?) {
        val gid = db.query("SELECT gid FROM chat_groups WHERE contact_id = ?", arrayOf(groupId))
            .use { if (it.moveToFirst()) it.getBlob(0) else null } ?: return
        // The payload is the JSON saved by enqueue: look for the group id as it appears there.
        val needle = "\"g\":" + JSONObject.quote(b64(gid))
        if (contactId == null) {
            db.execSQL("DELETE FROM group_outbox WHERE type = ? AND instr(payload, ?) > 0", arrayOf<Any>(PeerProtocol.GROUP_INVITE.toInt(), needle))
        } else {
            db.execSQL(
                "DELETE FROM group_outbox WHERE type = ? AND peer_id = ? AND instr(payload, ?) > 0",
                arrayOf<Any>(PeerProtocol.GROUP_INVITE.toInt(), contactId, needle),
            )
        }
    }

    /** I accept an invite: send my Invisible identity for the group to whoever invited me. */
    suspend fun acceptInvite(inviteId: Long) = repo.io {
        val inv = loadInvites().firstOrNull { it.id == inviteId } ?: return@io
        db.update("group_invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("accepted", 1) },
            "id = ?", arrayOf(inviteId))
        enqueue(
            inv.fromId, PeerProtocol.GROUP_JOIN,
            JSONObject().put("g", b64(inv.gid)).put("k", b64(myKey())).put("o", b64(myOnion())).put("n", myName())
                .put("sk", b64(identity.groupSigningPublicKey())),
        )
        repo.notifyChanged()
        repo.requestWork()
    }

    suspend fun declineInvite(inviteId: Long) = repo.io {
        val inv = loadInvites().firstOrNull { it.id == inviteId } ?: return@io
        db.delete("group_invites", "id = ?", arrayOf(inviteId))
        enqueue(inv.fromId, PeerProtocol.GROUP_DECLINE, JSONObject().put("g", b64(inv.gid)))
        repo.notifyChanged()
        repo.requestWork()
    }

    /** An admin renames the group: the new name reaches everyone. */
    suspend fun rename(groupId: Long, name: String) = repo.io {
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        val clean = Sanitize.displayText(name, MAX_NAME).trim().takeIf { it.isNotBlank() } ?: return@io
        if (clean == g.name) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("name", clean) }, "id = ?", arrayOf(groupId))
        setInfoTs(groupId, "name_ts", System.currentTimeMillis())
        repo.insertGroupEvent(groupId, GroupEvent.NAME, null, clean)
        bumpEpoch(groupId)
        broadcastRoster(groupId)
        broadcastInfo(groupId, name = true, photo = false)
        repo.notifyChanged()
        repo.requestWork()
    }

    /** Makes a member admin (only an admin can do this). */
    suspend fun makeAdmin(groupId: Long, memberKey: ByteArray) = repo.io {
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        val m = g.members.firstOrNull { it.key.contentEquals(memberKey) && !it.admin } ?: return@io
        repo.insertGroupEvent(groupId, GroupEvent.ADMIN, null, m.name)
        memberRowId(groupId, m.key)?.let { row ->
            db.update("group_members", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("admin", 1) }, "rowid = ?", arrayOf(row))
        }
        bumpEpoch(groupId)
        broadcastRoster(groupId)
        repo.notifyChanged()
        repo.requestWork()
    }

    /** Removes a member from the group: they get the new list too, so they know they are out. */
    suspend fun removeMember(groupId: Long, memberKey: ByteArray) = repo.io {
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        val m = g.members.firstOrNull { it.key.contentEquals(memberKey) && !it.isMe } ?: return@io
        val removedPeer = repo.findContactIdByKey(m.key)
        deleteMember(groupId, m.key)
        repo.insertGroupEvent(groupId, GroupEvent.REMOVED, null, m.name)
        bumpEpoch(groupId)
        broadcastRoster(groupId, extra = listOfNotNull(removedPeer), removedKey = m.key)
        dropQueuedForNonMembers(groupId)
        repo.notifyChanged()
        repo.requestWork()
    }

    /**
     * I leave the group. If I am the only admin, I first promote the longest-standing member, so
     * the group is not left without anyone to manage it. The chat stays read-only.
     */
    suspend fun leave(groupId: Long) = repo.io {
        leaveNow(groupId)
        repo.notifyChanged()
        repo.requestWork()
    }

    internal fun leaveNow(groupId: Long) {
        val g = loadGroup(groupId)?.takeIf { it.isActive } ?: return
        val others = g.members.filter { !it.isMe }
        if (g.iAmAdmin && others.isNotEmpty()) {
            // As admin I publish the list without me: the others accept it (it comes from an admin).
            if (others.none { it.admin }) {
                others.minByOrNull { it.joinedAt }?.let { heir ->
                    memberRowId(groupId, heir.key)?.let { row ->
                        db.update("group_members", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("admin", 1) },
                            "rowid = ?", arrayOf(row))
                    }
                }
            }
            deleteMember(groupId, myKey())
            bumpEpoch(groupId)
            broadcastRoster(groupId)
        } else {
            ensurePeers(groupId)
            val payload = JSONObject().put("g", b64(g.gid))
            others.mapNotNull { repo.findContactIdByKey(it.key) }.forEach { enqueue(it, PeerProtocol.GROUP_LEAVE, payload) }
        }
        setState(groupId, GroupState.LEFT)
        repo.insertGroupEvent(groupId, GroupEvent.LEFT, null)
        dropAllQueued(groupId)
        dropQueuedInvites(groupId, null)
        db.delete("group_pending", "group_id = ?", arrayOf(groupId))
        // Any invites received for this group: I left, they must not stay.
        db.execSQL("DELETE FROM group_invites WHERE gid IN (SELECT gid FROM chat_groups WHERE contact_id = ?)", arrayOf<Any>(groupId))
    }

    // ================================================================ Outgoing messages

    /**
     * New message of mine in the group: one queued delivery per member. Without other members
     * (all left or invites not yet accepted) the message stays only here.
     */
    internal fun fanOut(groupId: Long, messageId: Long) {
        chain(groupId, messageId)
        ensurePeers(groupId)
        val peers = peerIds(groupId)
        if (peers.isEmpty()) {
            setMessageState(messageId, MessageState.SENT)
            return
        }
        // Who receives right away: the hubs (charging and on Wi-Fi) that spread it to everyone; if
        // there are none, the first branches of the tree; in any case whoever is already connected
        // (cheap). Hubs and branches reach the others: the author contacts them only as a safety
        // net, after [FALLBACK_MS], if nobody confirmed they have it.
        val roles = mutableMapOf<Long, Int>()
        if (iAmHub() || peers.size <= SMALL_GROUP) {
            peers.forEach { roles[it] = ROLE_DIRECT } // small group, or I am the hub: everyone right away
        } else {
            val hubs = peers.filter(::isHubPeer)
            hubs.forEach { roles[it] = ROLE_HUB }
            connectedPeers().filter { it in peers }.forEach { roles.putIfAbsent(it, ROLE_DIRECT) }
            if (hubs.isEmpty()) {
                val uuid = repo.loadMessage(messageId)?.uuid ?: return
                treeOrder(groupId, uuid, myKey()).take(TREE_K)
                    .mapNotNull { repo.findContactIdByKey(it) }
                    .forEach { roles[it] = ROLE_TREE }
            }
        }
        val later = System.currentTimeMillis() + FALLBACK_MS
        peers.forEach { peer ->
            val role = roles[peer]
            db.insert("group_deliveries", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                put("message_id", messageId)
                put("peer_id", peer)
                put("state", MessageState.QUEUED.name)
                put("role", role ?: ROLE_FALLBACK)
                put("not_before", if (role != null) 0L else later)
            })
        }
    }

    // ---------------------------------------------------------------- Hubs and tree

    /** Is my phone acting as a hub right now? (set by the connection manager). */
    @Volatile var iAmHub: () -> Boolean = { false }

    /** Members with an already open connection (set by the connection manager). */
    @Volatile var connectedPeers: () -> Set<Long> = { emptySet() }

    /** Members who said they act as a hub, and until when (memory only). */
    private val hubsUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun markHub(peer: Contact, hub: Boolean) {
        val k = b64(peer.publicKey)
        if (hub) hubsUntil[k] = System.currentTimeMillis() + HUB_TTL_MS else hubsUntil.remove(k)
    }

    private fun isHubPeer(contactId: Long): Boolean {
        val c = repo.loadContact(contactId) ?: return false
        return (hubsUntil[b64(c.publicKey)] ?: 0L) > System.currentTimeMillis()
    }

    /**
     * Tree order for a message: the members (author excluded) shuffled differently for each
     * message but identically on all phones (hash of message id + key). The author reaches the
     * first [TREE_K]; branch i passes the message to the members at positions
     * TREE_K + i*TREE_K ... (with 20 people 2 hops are enough).
     */
    private fun treeOrder(groupId: Long, uuid: String, author: ByteArray): List<ByteArray> {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        return db.query("SELECT member_key FROM group_members WHERE group_id = ?", arrayOf(groupId))
            .use { c -> buildList { while (c.moveToNext()) add(c.getBlob(0)) } }
            .filterNot { it.contentEquals(author) }
            .map { key -> key to sha.digest(uuid.toByteArray() + key) }
            .sortedWith { a, b -> compareUnsigned(a.second, b.second) }
            .map { it.first }
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /**
     * Message just received: whom I pass it to. As a hub, to everyone; as a tree branch (received
     * from the author with "tr"), to my members in the tree. No duplicates: whoever already has it
     * drops it, and for those who confirm I tell the author.
     */
    private fun planRelays(groupId: Long, messageId: Long, uuid: String, author: ByteArray, authorId: Long, link: Contact, j: JSONObject) {
        val peers = peerIds(groupId).filter { it != authorId && it != link.id }
        val targets = when {
            iAmHub() -> peers
            j.has("tr") && link.publicKey.contentEquals(author) -> {
                val k = j.optInt("tr", TREE_K).coerceIn(1, MAX_TREE_K)
                val order = treeOrder(groupId, uuid, author)
                val mine = order.indexOfFirst { it.contentEquals(myKey()) }
                if (mine !in 0 until k) emptyList()
                else order.drop(k + mine * k).take(k).mapNotNull { repo.findContactIdByKey(it) }.filter { it in peers }
            }
            else -> emptyList()
        }
        targets.forEach { peer ->
            db.insert("group_relays", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                put("message_id", messageId)
                put("peer_id", peer)
                put("state", MessageState.QUEUED.name)
            })
        }
    }

    /** Other members' messages I must pass to this member. */
    suspend fun queuedRelays(peerId: Long): List<Long> = repo.io {
        db.query(
            """
            SELECT r.message_id FROM group_relays r JOIN messages m ON m.id = r.message_id
            JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE r.peer_id = ? AND r.state = ? AND g.state = ? LIMIT 200
            """.trimIndent(),
            arrayOf<Any>(peerId, MessageState.QUEUED.name, GroupState.ACTIVE.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
    }

    suspend fun markRelaySent(messageId: Long, peerId: Long) = repo.io {
        db.update("group_relays", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.SENT.name) },
            "message_id = ? AND peer_id = ?", arrayOf(messageId, peerId))
    }

    /**
     * Member [peer] confirms a message I passed to them: I tell the author (so they don't have to
     * send it again). Only for messages I really passed to them.
     */
    suspend fun onRelayAck(peer: Contact, gid: ByteArray, uuid: String, notifyAuthor: Boolean = true) = repo.io {
        val row = db.query(
            """
            SELECT r.message_id, m.sender_id FROM group_relays r JOIN messages m ON m.id = r.message_id
            JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE g.gid = ? AND m.uuid = ? AND r.peer_id = ?
            """.trimIndent(),
            arrayOf(gid, uuid, peer.id)
        ).use { if (it.moveToFirst()) it.getLong(0) to (if (it.isNull(1)) null else it.getLong(1)) else null } ?: return@io
        db.delete("group_relays", "message_id = ? AND peer_id = ?", arrayOf(row.first, peer.id))
        // They only received the announcement of a file still downloading: for the author it is not
        // "delivered" (they confirm to the author themselves when the file is complete).
        if (!notifyAuthor) return@io
        val authorId = row.second ?: return@io
        enqueue(authorId, PeerProtocol.GROUP_SEEN, JSONObject().put("g", b64(gid)).put("id", uuid).put("k", JSONArray(listOf(b64(peer.publicKey)))))
        repo.requestWork()
    }

    /** A member tells me who received one of my messages (passed on by them): no safety net for those. */
    suspend fun onSeen(link: Contact, j: JSONObject) = repo.io {
        val gid = gid(j) ?: return@io
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return@io
        if (memberRow(groupId, link.publicKey) == null) return@io
        val uuid = j.optString("id").takeIf(Sanitize::isValidId) ?: return@io
        val messageId = db.query("SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1", arrayOf<Any>(groupId, uuid))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        // Trust only whom I chose for THIS message: a tree branch or a hub (for the members
        // entrusted to them, the pending safety net) or a member I delegated delivery to someone
        // (only for that someone). Otherwise any member could tell me "everyone got it" and make
        // me stop sending it to the others.
        val reporterRole = db.query("SELECT role FROM group_deliveries WHERE message_id = ? AND peer_id = ?", arrayOf<Any>(messageId, link.id))
            .use { if (it.moveToFirst()) it.getInt(0) else null }
        val leader = reporterRole == ROLE_TREE || reporterRole == ROLE_HUB
        val keys = j.optJSONArray("k") ?: return@io
        val now = System.currentTimeMillis()
        for (i in 0 until minOf(keys.length(), MAX_GROUP_MEMBERS)) {
            val key = runCatching { Base64.decode(keys.getString(i), Base64.NO_WRAP) }.getOrNull() ?: continue
            val peer = repo.findContactIdByKey(key) ?: continue
            if (leader) {
                db.execSQL(
                    "UPDATE group_deliveries SET state = ?, delivered_at = COALESCE(delivered_at, ?) " +
                        "WHERE message_id = ? AND peer_id = ? AND role = $ROLE_FALLBACK AND state NOT IN (?, ?)",
                    arrayOf<Any>(MessageState.DELIVERED.name, now, messageId, peer, MessageState.DELIVERED.name, MessageState.READ.name),
                )
            }
            // Delivery delegated to whoever is telling me (see delegateStalled).
            db.execSQL(
                "UPDATE group_deliveries SET state = ?, delivered_at = COALESCE(delivered_at, ?) " +
                    "WHERE message_id = ? AND peer_id = ? AND state NOT IN (?, ?) AND helpers IS NOT NULL " +
                    "AND (',' || helpers || ',') LIKE ?",
                arrayOf<Any>(MessageState.DELIVERED.name, now, messageId, peer, MessageState.DELIVERED.name, MessageState.READ.name, "%,${link.id},%"),
            )
        }
        recomputeState(messageId)
        repo.notifyChanged()
    }

    /**
     * Read receipts in the group (as in other apps: blue ✓✓ when everyone has read it).
     * I opened the group chat: I tell each author of the new messages which ones I read, over the
     * direct connection with them (encrypted, via Tor). Only authors still members and not blocked.
     * Must be called BEFORE marking the messages as seen (it uses seen = 0).
     */
    internal fun queueReadReceipts(groupId: Long) {
        val gid = gidOf(groupId) ?: return
        val byAuthor = mutableMapOf<Long, MutableList<String>>()
        db.query(
            """
            SELECT m.sender_id, m.uuid FROM messages m JOIN contacts c ON c.id = m.sender_id
            WHERE m.contact_id = ? AND m.outgoing = 0 AND m.seen = 0 AND m.hidden = 0 AND m.state IN (?, ?, ?, ?, ?) AND c.blocked = 0
              AND EXISTS (SELECT 1 FROM group_members gm WHERE gm.group_id = m.contact_id AND gm.member_key = c.public_key)
            """.trimIndent(),
            arrayOf<Any>(
                groupId, MessageState.RECEIVED.name, MessageState.OFFERED.name, MessageState.REQUESTED.name,
                MessageState.RECEIVING.name, MessageState.NO_SPACE.name,
            )
        ).use { c -> while (c.moveToNext()) byAuthor.getOrPut(c.getLong(0)) { mutableListOf() }.add(c.getString(1)) }
        byAuthor.forEach { (author, ids) ->
            ids.chunked(MAX_READ_IDS).forEach { chunk ->
                enqueue(author, PeerProtocol.GROUP_READ, JSONObject().put("g", b64(gid)).put("ids", JSONArray(chunk)))
            }
        }
    }

    /** A member read these group messages of mine. */
    suspend fun onRead(peer: Contact, j: JSONObject) = repo.io {
        val gid = gid(j) ?: return@io
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return@io
        if (memberRow(groupId, peer.publicKey) == null) return@io
        val arr = j.optJSONArray("ids") ?: return@io
        val ids = (0 until minOf(arr.length(), MAX_READ_IDS)).map { arr.optString(it) }.filter(Sanitize::isValidId)
        if (ids.isEmpty()) return@io
        val messageIds = db.query(
            "SELECT id FROM messages WHERE contact_id = ? AND outgoing = 1 AND uuid IN (${ids.joinToString(",") { "?" }})",
            arrayOf<Any>(groupId, *ids.toTypedArray())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        val now = System.currentTimeMillis()
        for (messageId in messageIds) {
            // Read implies received: no more sends (nor safety net) to them.
            db.execSQL(
                "UPDATE group_deliveries SET state = ?, read_at = COALESCE(read_at, ?), delivered_at = COALESCE(delivered_at, ?) " +
                    "WHERE message_id = ? AND peer_id = ?",
                arrayOf<Any>(MessageState.READ.name, now, now, messageId, peer.id),
            )
            recomputeState(messageId)
            // My timed message: my copy starts disappearing from the first read.
            repo.startSenderTimers("id = ?", arrayOf(messageId), now)
        }
        if (messageIds.isNotEmpty()) repo.notifyChanged()
    }

    internal fun isActiveGroup(contactId: Long): Boolean =
        db.query("SELECT 1 FROM chat_groups WHERE contact_id = ? AND state = ?", arrayOf<Any>(contactId, GroupState.ACTIVE.name))
            .use { it.moveToFirst() }

    internal fun isGroup(contactId: Long): Boolean =
        db.query("SELECT 1 FROM chat_groups WHERE contact_id = ?", arrayOf(contactId)).use { it.moveToFirst() }

    /** My reaction to a group message: goes to all members. */
    internal fun broadcastReaction(m: Message, emoji: String?) {
        val gid = gidOf(m.contactId) ?: return
        val payload = JSONObject().put("id", m.uuid).put("e", emoji.orEmpty()).put("g", b64(gid))
        ensurePeers(m.contactId)
        peerIds(m.contactId).forEach { enqueue(it, PeerProtocol.REACTION, payload) }
    }

    /**
     * Before the first edit of a group text: the signature covers the ORIGINAL body, so it is kept
     * in g_meta ("ob") and messages forwarded later (relays, late members) stay verifiable.
     * Captions don't need it: the signed one is already in g_meta ("cap").
     */
    internal fun keepSignedBody(m: Message) {
        if (m.kind != MessageKind.TEXT) return
        val meta = db.query("SELECT g_meta FROM messages WHERE id = ?", arrayOf(m.id))
            .use { if (it.moveToFirst() && !it.isNull(0)) JSONObject(it.getString(0)) else null } ?: return
        if (meta.has("ob")) return
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("g_meta", meta.put("ob", m.body).toString())
        }, "id = ?", arrayOf(m.id))
    }

    /**
     * I edited one of my group messages: the edit goes to whoever had already received it (the
     * others get it right after the message, see [followUpEdit]). [everyone] = the message was
     * re-signed already edited ([resignEdited]): the edit also goes to all members, in case a copy
     * was leaving just then (whoever doesn't have the message simply ignores it).
     */
    internal fun broadcastEdit(m: Message, text: String, everyone: Boolean = false) {
        val gid = gidOf(m.contactId) ?: return
        val payload = JSONObject().put("id", m.uuid).put("body", text).put("g", b64(gid))
        if (everyone) {
            ensurePeers(m.contactId)
            peerIds(m.contactId).forEach { enqueue(it, PeerProtocol.EDIT, payload) }
            return
        }
        db.query(
            "SELECT peer_id FROM group_deliveries WHERE message_id = ? AND state != ?",
            arrayOf<Any>(m.id, MessageState.QUEUED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            .forEach { enqueue(it, PeerProtocol.EDIT, payload) }
    }

    /** My edited message just went out to this member: the edit follows (see markDeliverySent). */
    private fun followUpEdit(messageId: Long, peerId: Long) {
        val (uuid, groupId, text) = db.query(
            "SELECT uuid, contact_id, CASE WHEN kind = 'FILE' THEN caption ELSE body END FROM messages WHERE id = ? AND outgoing = 1 AND edited_at IS NOT NULL",
            arrayOf(messageId)
        ).use { if (it.moveToFirst() && !it.isNull(2)) Triple(it.getString(0), it.getLong(1), it.getString(2)) else null } ?: return
        val gid = gidOf(groupId) ?: return
        enqueue(peerId, PeerProtocol.EDIT, JSONObject().put("id", uuid).put("body", text).put("g", b64(gid)))
    }

    /**
     * True if my group message has not gone out to anyone yet (sent_at is set on the first copy
     * sent and never cleared, even if that copy is later re-queued).
     */
    internal fun neverSent(messageId: Long): Boolean =
        db.query("SELECT 1 FROM messages WHERE id = ? AND sent_at IS NULL AND g_meta IS NOT NULL", arrayOf(messageId))
            .use { it.moveToFirst() }

    /**
     * My edited message that nobody has received yet: signed again over the new text/caption with
     * the same counter, time and links, so it goes out already edited (no history: nobody saw the
     * old version). Call inside the same transaction as the edit, so a frame is never built with
     * the new text and the old signature.
     */
    internal fun resignEdited(messageId: Long) {
        val m = repo.loadMessage(messageId) ?: return
        val gid = gidOf(m.contactId) ?: return
        val meta = db.query("SELECT g_meta FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) JSONObject(it.getString(0)) else null } ?: return
        val isFile = m.kind == MessageKind.FILE
        val p = meta.getJSONArray("p")
        val prev = (0 until p.length()).map(p::getString)
        val body = if (isFile) meta.optString("rn").ifEmpty { m.body } else m.body
        val mime = if (isFile) meta.optString("rm").ifEmpty { m.fileMime ?: "application/octet-stream" } else ""
        val once = isFile && m.isViewOnce
        val cap = m.caption?.takeIf { isFile }
        val tg = m.timedGroup?.takeIf { isFile && m.expireMs != null }
        val sig = identity.signGroupMessage(
            signedBytes(gid, m.uuid, myKey(), meta.getLong("lc"), meta.getLong("ts"), prev, m.kind, body, mime, m.fileSize, fileSha(messageId), m.replyTo, extras(m.expireMs, once, cap, tg))
        )
        meta.put("s", b64(sig)).remove("ob")
        if (cap != null) meta.put("cap", cap) else meta.remove("cap")
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("g_meta", meta.toString()) }, "id = ?", arrayOf(messageId))
    }

    /**
     * I deleted one of my group messages "for everyone": I tell all members (even those who have
     * not received it yet, so it will not show up later from another member).
     */
    internal fun broadcastDelete(groupId: Long, uuid: String) {
        val gid = gidOf(groupId) ?: return
        val payload = JSONObject().put("id", uuid).put("g", b64(gid))
        ensurePeers(groupId)
        peerIds(groupId).forEach { enqueue(it, PeerProtocol.DELETE, payload) }
    }

    /** A member deleted one of THEIR messages "for everyone": only the author can do this. */
    suspend fun incomingDelete(peer: Contact, gid: ByteArray, uuid: String) = repo.io {
        val (groupId, name) = memberContext(peer, gid) ?: return@io
        if (!Sanitize.isValidId(uuid)) return@io
        repo.removeDeletedByAuthor(groupId, uuid, "outgoing = 0 AND sender_id = ?", arrayOf(peer.id), actor = name, pendingSender = peer.id)
    }

    /** Control message for a contact (1:1 too): sent at the next connection with them. */
    internal fun enqueueControl(peerId: Long, type: Byte, payload: JSONObject) = enqueue(peerId, type, payload)

    /** I pinned (or unpinned) a message at the top of the group: everyone sees it. */
    internal fun broadcastPin(groupId: Long, uuid: String?) {
        val gid = gidOf(groupId) ?: return
        val payload = JSONObject().put("g", b64(gid)).put("id", uuid.orEmpty())
        ensurePeers(groupId)
        peerIds(groupId).forEach { enqueue(it, PeerProtocol.PIN, payload) }
    }

    /** A member pinned (or unpinned) a message at the top of the group. */
    suspend fun onPin(peer: Contact, j: JSONObject) = repo.io {
        val (groupId, _) = gid(j)?.let { memberContext(peer, it) } ?: return@io
        val uuid = j.optString("id").takeIf { it.isNotEmpty() }
        if (uuid != null && (!Sanitize.isValidId(uuid) || !repo.messageExists(groupId, uuid))) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("pinned_msg", uuid) }, "id = ?", arrayOf(groupId))
        repo.notifyChanged()
    }

    // ---------------------------------------------------------------- Group name and photo

    /** An admin changed (or removed) the group photo on their phone: it reaches everyone. */
    suspend fun photoChanged(groupId: Long) = repo.io {
        if (loadGroup(groupId)?.iAmAdmin != true) return@io
        setInfoTs(groupId, "photo_ts", System.currentTimeMillis())
        val removed = repo.loadContact(groupId)?.avatarKey == null
        repo.insertGroupEvent(groupId, if (removed) GroupEvent.PHOTO_REMOVED else GroupEvent.PHOTO, null)
        repo.notifyChanged()
        broadcastInfo(groupId, name = false, photo = true)
        repo.requestWork()
    }

    /** Current name and/or photo, with their modification time, to all members (or only to [only]). */
    private fun broadcastInfo(groupId: Long, name: Boolean, photo: Boolean, only: Collection<Long>? = null) {
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return
        val payload = JSONObject().put("g", b64(g.gid))
        if (name) payload.put("n", g.name).put("nt", infoTs(groupId, "name_ts"))
        if (photo) {
            val pt = infoTs(groupId, "photo_ts")
            // Never set by an admin (ts = 0): the local photo stays mine and is not sent.
            if (pt > 0) payload.put("p", repo.groupPhotoJpeg(groupId)?.let(::b64).orEmpty()).put("pt", pt)
        }
        if (!payload.has("n") && !payload.has("p")) return
        ensurePeers(groupId)
        (only ?: peerIds(groupId)).forEach { enqueue(it, PeerProtocol.GROUP_INFO, payload) }
    }

    /** Name/photo from an admin: applied only if newer than the ones I have. */
    suspend fun onInfo(peer: Contact, j: JSONObject) = repo.io {
        val (groupId, peerName) = gid(j)?.let { memberContext(peer, it) } ?: return@io
        val g = loadGroup(groupId) ?: return@io
        if (g.members.none { it.admin && it.key.contentEquals(peer.publicKey) }) return@io
        val now = System.currentTimeMillis()
        if (j.has("n")) {
            val nt = j.optLong("nt", 0).coerceAtMost(now)
            val name = Sanitize.displayText(j.optString("n"), MAX_NAME).trim()
            if (nt > infoTs(groupId, "name_ts") && name.isNotEmpty()) {
                db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("name", name) }, "id = ?", arrayOf(groupId))
                // The first name received when joining the group is not a change: no notice.
                if (name != g.name && (infoTs(groupId, "name_ts") > 0 || !joinedRecently(groupId))) {
                    repo.insertGroupEvent(groupId, GroupEvent.NAME, peerName, name)
                }
                setInfoTs(groupId, "name_ts", nt)
            }
        }
        if (j.has("p")) {
            val pt = j.optLong("pt", 0).coerceAtMost(now)
            if (pt > infoTs(groupId, "photo_ts")) {
                val p = j.optString("p")
                val ok = if (p.isEmpty()) {
                    repo.clearAvatar(groupId); true
                } else {
                    val bytes = runCatching { Base64.decode(p, Base64.NO_WRAP) }.getOrNull()
                    bytes != null && repo.setAvatarFromBytes(groupId, bytes)
                }
                if (ok) {
                    // Notice only for a real change (not for the photo received when joining the group).
                    if (infoTs(groupId, "photo_ts") > 0 || !joinedRecently(groupId)) {
                        repo.insertGroupEvent(groupId, if (p.isEmpty()) GroupEvent.PHOTO_REMOVED else GroupEvent.PHOTO, peerName)
                    }
                    setInfoTs(groupId, "photo_ts", pt)
                }
            }
        }
        repo.notifyChanged()
    }

    /** I joined recently: the name and photo arriving now are the current ones, not a change. */
    private fun joinedRecently(groupId: Long): Boolean =
        db.query("SELECT joined_at FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, myKey()))
            .use { it.moveToFirst() && System.currentTimeMillis() - it.getLong(0) < JOIN_TOLERANCE_MS }

    private fun infoTs(groupId: Long, column: String): Long =
        db.query("SELECT $column FROM chat_groups WHERE contact_id = ?", arrayOf(groupId)).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun setInfoTs(groupId: Long, column: String, ts: Long) {
        db.update("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put(column, ts) }, "contact_id = ?", arrayOf(groupId))
    }

    // ---------------------------------------------------------------- View once

    /** I opened a group "view once": I tell only the sender. */
    internal fun viewOnceOpenedSignal(m: Message, payload: JSONObject) {
        val gid = gidOf(m.contactId) ?: return
        val author = m.senderId ?: return
        enqueue(author, PeerProtocol.VIEW_ONCE_OPENED, payload.put("g", b64(gid)))
    }

    /**
     * A member opened my "view once" (it also counts as read). When everyone has opened it, my
     * encrypted copy is no longer needed: the bubble stays as "viewed".
     */
    suspend fun onViewOnceOpened(peer: Contact, j: JSONObject) = repo.io {
        val (groupId, _) = gid(j)?.let { memberContext(peer, it) } ?: return@io
        val uuid = j.optString("id").takeIf(Sanitize::isValidId) ?: return@io
        val messageId = db.query(
            "SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND view_once = 1",
            arrayOf<Any>(groupId, uuid)
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.READ.name) },
            "message_id = ? AND peer_id = ?", arrayOf(messageId, peer.id))
        recomputeState(messageId)
        val pending = db.query("SELECT COUNT(*) FROM group_deliveries WHERE message_id = ? AND state != ?", arrayOf<Any>(messageId, MessageState.READ.name))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (pending == 0) {
            repo.loadMessage(messageId)?.let { m ->
                repo.deleteAttachment(m.storageKey)
                db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("view_once", 3) }, "id = ?", arrayOf(messageId))
            }
        }
        repo.notifyChanged()
    }

    // ---------------------------------------------------------------- Polls

    /** My vote in a poll ([choices] empty = remove my vote): goes to all members. */
    suspend fun vote(messageId: Long, choices: Collection<Int>) = repo.io {
        val m = repo.loadMessage(messageId) ?: return@io
        val gid = gidOf(m.contactId) ?: return@io
        val poll = Polls.parse(m.body) ?: return@io
        val valid = Polls.validChoices(poll, choices)
        saveVote(messageId, myKey(), valid)
        val payload = JSONObject().put("g", b64(gid)).put("id", m.uuid).put("o", JSONArray(valid))
        ensurePeers(m.contactId)
        peerIds(m.contactId).forEach { enqueue(it, PeerProtocol.POLL_VOTE, payload) }
        repo.notifyChanged()
        repo.requestWork()
    }

    /** A member's vote (comes directly from them, over the encrypted connection). */
    suspend fun onPollVote(peer: Contact, j: JSONObject) = repo.io {
        val (groupId, _) = gid(j)?.let { memberContext(peer, it) } ?: return@io
        val uuid = j.optString("id").takeIf(Sanitize::isValidId) ?: return@io
        val (messageId, body) = db.query(
            "SELECT id, body FROM messages WHERE contact_id = ? AND uuid = ? AND kind = ?",
            arrayOf<Any>(groupId, uuid, MessageKind.TEXT.name)
        ).use { if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null } ?: return@io
        val poll = Polls.parse(body) ?: return@io
        val arr = j.optJSONArray("o") ?: JSONArray()
        val choices = (0 until minOf(arr.length(), Polls.MAX_OPTIONS)).map { arr.optInt(it, -1) }
        saveVote(messageId, peer.publicKey, Polls.validChoices(poll, choices))
        repo.notifyChanged()
    }

    private fun saveVote(messageId: Long, voter: ByteArray, choices: List<Int>) {
        db.insert("poll_votes", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("message_id", messageId)
            put("voter_key", voter)
            put("options", choices.joinToString(","))
            put("updated_at", System.currentTimeMillis())
        })
    }

    // ---------------------------------------------------------------- Message info

    /**
     * For one of my group messages: each member with the state (queued, sent, delivered, read)
     * and when they received / read it (null = not yet, or a version that did not report it).
     */
    class DeliveryInfo(val name: String, val state: MessageState, val deliveredAt: Long? = null, val readAt: Long? = null)

    suspend fun deliveryInfo(messageId: Long): List<DeliveryInfo> = repo.io {
        val groupId = repo.loadMessage(messageId)?.takeIf { it.outgoing }?.contactId ?: return@io emptyList()
        val names = loadGroup(groupId)?.members.orEmpty().filter { it.contactId != null }.associate { it.contactId!! to it.name }
        db.query("SELECT peer_id, state, delivered_at, read_at FROM group_deliveries WHERE message_id = ?", arrayOf(messageId)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val name = names[c.getLong(0)] ?: repo.loadContact(c.getLong(0))?.name ?: continue
                    add(
                        DeliveryInfo(
                            name,
                            runCatching { MessageState.valueOf(c.getString(1)) }.getOrDefault(MessageState.QUEUED),
                            if (c.isNull(2)) null else c.getLong(2),
                            if (c.isNull(3)) null else c.getLong(3),
                        )
                    )
                }
            }
        }.sortedBy { it.name.lowercase() }
    }

    // ================================================================ Network: outgoing

    /** [tree] = the recipient is a tree branch: it will pass the message to its members. */
    class Delivery(val message: Message, val gid: ByteArray, val tree: Boolean)

    /** Group messages still to deliver to this member. */
    suspend fun queuedDeliveries(peerId: Long): List<Delivery> = repo.io {
        db.query(
            """
            SELECT m.*, g.gid AS group_gid, d.role AS delivery_role FROM group_deliveries d
            JOIN messages m ON m.id = d.message_id
            JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE d.peer_id = ? AND d.state = ? AND g.state = ? AND d.not_before <= ?
            ORDER BY m.timestamp, m.id LIMIT 200
            """.trimIndent(),
            arrayOf<Any>(peerId, MessageState.QUEUED.name, GroupState.ACTIVE.name, System.currentTimeMillis())
        ).use { c ->
            buildList {
                val gidCol = c.getColumnIndexOrThrow("group_gid")
                val roleCol = c.getColumnIndexOrThrow("delivery_role")
                while (c.moveToNext()) add(Delivery(with(repo) { c.toMessage() }, c.getBlob(gidCol), c.getInt(roleCol) == ROLE_TREE))
            }
        }
    }

    suspend fun markDeliverySent(messageId: Long, peerId: Long) = repo.io {
        val changed = db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.SENT.name) },
            "message_id = ? AND peer_id = ? AND state = ?", arrayOf<Any>(messageId, peerId, MessageState.QUEUED.name))
        // Edited before reaching this member: the message went out as signed (original), the edit
        // follows it (control messages go out at the next round, so always after the message).
        if (changed > 0) followUpEdit(messageId, peerId)
        // First time the message goes out to someone (for "Info" and for the fallback timings).
        db.execSQL("UPDATE messages SET sent_at = COALESCE(sent_at, ?) WHERE id = ?", arrayOf<Any>(System.currentTimeMillis(), messageId))
        recomputeState(messageId)
        repo.notifyChanged()
    }

    /**
     * The session with this member closed: deliveries written but never confirmed go back to the
     * queue (the member drops duplicates). See [TuIoRepository.requeueUnconfirmed].
     * [peerId] null = all members (at process start, when no session is open).
     */
    suspend fun requeueUnconfirmed(peerId: Long?) = repo.io {
        val where = if (peerId != null) "peer_id = ? AND state = ?" else "state = ?"
        val args: Array<Any> = if (peerId != null) arrayOf(peerId, MessageState.SENT.name) else arrayOf(MessageState.SENT.name)
        // Also others' messages I was passing to them: they used to stay "sent" forever if the
        // connection dropped before the confirmation, and they never got them from me again.
        db.update("group_relays", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.QUEUED.name) },
            where, args)
        val ids = db.query("SELECT DISTINCT message_id FROM group_deliveries WHERE $where", args)
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        if (ids.isEmpty()) return@io
        db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.QUEUED.name) },
            where, args)
        ids.forEach(::recomputeState)
        repo.notifyChanged()
    }

    /** The member confirms receiving one of my group messages. */
    suspend fun markDeliveryDelivered(peerId: Long, gid: ByteArray, uuid: String) = repo.io {
        val messageId = db.query(
            "SELECT m.id FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE g.gid = ? AND m.uuid = ? AND m.outgoing = 1",
            arrayOf(gid, uuid)
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.DELIVERED.name) },
            "message_id = ? AND peer_id = ? AND state != ?", arrayOf<Any>(messageId, peerId, MessageState.READ.name))
        db.execSQL(
            "UPDATE group_deliveries SET delivered_at = COALESCE(delivered_at, ?) WHERE message_id = ? AND peer_id = ?",
            arrayOf<Any>(System.currentTimeMillis(), messageId, peerId),
        )
        recomputeState(messageId)
        repo.notifyChanged()
    }

    /** Message to pass to a member who cannot see it (joined later): no retry. */
    suspend fun dropRelay(messageId: Long, peerId: Long) = repo.io {
        db.delete("group_relays", "message_id = ? AND peer_id = ?", arrayOf(messageId, peerId))
    }

    // ---------------------------------------------------------------- Reliable spreading
    //
    // In a large group the writer sends the message right away only to a few "leaders" (hubs
    // charging and on Wi-Fi, or the first tree branches), who pass it to the others; to the rest
    // the author sends it only as a safety net, after [FALLBACK_MS]. Here:
    // - an unreachable or silent leader triggers the safety net RIGHT AWAY for the members
    //   entrusted to it (previously 3 minutes were waited anyway);
    // - whoever I cannot reach for a long time is also entrusted to active members who already
    //   have the message ("delegation"): they deliver it as soon as that member is back, even if
    //   I am offline meanwhile.

    private class Leader(val peerId: Long, val role: Int, val state: String)

    private fun leadersOf(messageId: Long): List<Leader> =
        db.query(
            "SELECT peer_id, role, state FROM group_deliveries WHERE message_id = ? AND role IN ($ROLE_TREE, $ROLE_HUB)",
            arrayOf(messageId)
        ).use { c -> buildList { while (c.moveToNext()) add(Leader(c.getLong(0), c.getInt(1), c.getString(2))) } }

    private fun confirmed(state: String) = state == MessageState.DELIVERED.name || state == MessageState.READ.name

    /**
     * Leader [leaderId] cannot make it for this message: who gets the safety net now.
     * null = everyone (no hub confirmed it), list = the members of its branch.
     */
    private fun orphansOf(messageId: Long, groupId: Long, uuid: String, leaderId: Long, role: Int): List<Long>? {
        val leaders = leadersOf(messageId)
        return if (role == ROLE_HUB) {
            // Another hub already received it: it takes care of everyone.
            if (leaders.any { it.role == ROLE_HUB && it.peerId != leaderId && confirmed(it.state) }) emptyList() else null
        } else {
            val order = treeOrder(groupId, uuid, myKey())
            val i = order.take(TREE_K).indexOfFirst { repo.findContactIdByKey(it) == leaderId }
            if (i < 0) emptyList() else order.drop(TREE_K + i * TREE_K).take(TREE_K).mapNotNull { repo.findContactIdByKey(it) }
        }
    }

    /** Brings the safety net forward ([peers] null = all members still waiting). */
    private fun releaseFallbacks(messageId: Long, peers: List<Long>?): Int {
        if (peers != null && peers.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val values = ContentValues().apply { put("not_before", now) }
        val base = "message_id = ? AND role = $ROLE_FALLBACK AND state = ? AND not_before > ?"
        return if (peers == null) {
            db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, values, base, arrayOf<Any>(messageId, MessageState.QUEUED.name, now))
        } else {
            peers.sumOf { peer ->
                db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, values, "$base AND peer_id = ?",
                    arrayOf<Any>(messageId, MessageState.QUEUED.name, now, peer))
            }
        }
    }

    /**
     * I cannot connect to this member (failed attempt or waiting between attempts): if it was a
     * leader for my messages, the safety net starts right away for the members I had entrusted to
     * it, and it stops counting as a hub. Returns how many deliveries were brought forward.
     */
    suspend fun onPeerUnreachable(peerIds: Collection<Long>): Int = repo.io {
        var released = 0
        for (peerId in peerIds) {
            repo.loadContact(peerId)?.let { markHub(it, false) }
            db.query(
                """
                SELECT d.message_id, m.contact_id, m.uuid, d.role FROM group_deliveries d JOIN messages m ON m.id = d.message_id
                WHERE d.peer_id = ? AND d.role IN ($ROLE_TREE, $ROLE_HUB) AND d.state IN (?, ?) AND m.outgoing = 1
                """.trimIndent(),
                arrayOf<Any>(peerId, MessageState.QUEUED.name, MessageState.SENT.name)
            ).use { c -> buildList { while (c.moveToNext()) add(listOf(c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3))) } }
                .forEach { (messageId, groupId, uuid, role) ->
                    messageId as Long
                    released += releaseFallbacks(messageId, orphansOf(messageId, groupId as Long, uuid as String, peerId, role as Int))
                }
        }
        released
    }

    /**
     * Leaders the message was sent to but which did not confirm it within [LEADER_ACK_GRACE_MS]
     * (connection died halfway): safety net right away for the members entrusted to them.
     */
    suspend fun promoteStalledFallbacks(): Int = repo.io {
        val now = System.currentTimeMillis()
        db.query(
            """
            SELECT DISTINCT d.message_id, m.contact_id, m.uuid FROM group_deliveries d JOIN messages m ON m.id = d.message_id
            WHERE d.role = $ROLE_FALLBACK AND d.state = ? AND d.not_before > ? AND m.outgoing = 1
              AND m.sent_at IS NOT NULL AND m.sent_at < ?
            """.trimIndent(),
            arrayOf<Any>(MessageState.QUEUED.name, now, now - LEADER_ACK_GRACE_MS)
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getLong(1), c.getString(2))) } }
            .sumOf { (messageId, groupId, uuid) ->
                leadersOf(messageId).filter { it.state == MessageState.SENT.name }
                    .sumOf { releaseFallbacks(messageId, orphansOf(messageId, groupId, uuid, it.peerId, it.role)) }
            }
    }

    /**
     * Delegation: my messages I have been unable to deliver to someone for [DELEGATE_AFTER_MS]
     * (offline, unreachable). I ask 1-2 members who already received them (hubs first, then
     * connected members, then the most recently seen) to deliver them: so they arrive as soon as
     * that member is back, even if I am offline meanwhile. I keep trying anyway; the first to
     * arrive wins, the others are dropped duplicates. Signed (chained) messages only.
     */
    suspend fun delegateStalled(): Int = repo.io {
        val now = System.currentTimeMillis()
        class Row(val messageId: Long, val peerId: Long, val groupId: Long, val uuid: String)
        val rows = db.query(
            """
            SELECT d.message_id, d.peer_id, m.contact_id, m.uuid FROM group_deliveries d
            JOIN messages m ON m.id = d.message_id JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE m.outgoing = 1 AND g.state = ? AND d.state IN (?, ?) AND d.delegated_at IS NULL AND m.g_meta IS NOT NULL
              AND m.timestamp > ? AND (CASE WHEN d.not_before > 0 THEN d.not_before ELSE m.timestamp END) < ?
            LIMIT 500
            """.trimIndent(),
            arrayOf<Any>(GroupState.ACTIVE.name, MessageState.QUEUED.name, MessageState.SENT.name, now - DELEGATE_MAX_AGE_MS, now - DELEGATE_AFTER_MS)
        ).use { c -> buildList { while (c.moveToNext()) add(Row(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))) } }
        if (rows.isEmpty()) return@io 0
        val connected = connectedPeers()
        // helper -> group -> message -> keys of the members to reach
        val plan = mutableMapOf<Long, MutableMap<Long, MutableMap<String, MutableList<String>>>>()
        var delegated = 0
        for ((messageId, msgRows) in rows.groupBy { it.messageId }) {
            val first = msgRows.first()
            val helpers = db.query(
                "SELECT peer_id FROM group_deliveries WHERE message_id = ? AND state IN (?, ?)",
                arrayOf<Any>(messageId, MessageState.DELIVERED.name, MessageState.READ.name)
            ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                .mapNotNull(repo::loadContact).filter { !it.blocked }
                .sortedWith(compareByDescending<Contact> { isHubPeer(it.id) }.thenByDescending { it.id in connected }.thenByDescending { it.lastSeen ?: 0L })
                .take(DELEGATE_HELPERS)
            // Nobody has it yet (or all are blocked): retry at the next round.
            if (helpers.isEmpty()) continue
            for (r in msgRows) {
                val target = repo.loadContact(r.peerId)?.takeIf { !it.blocked } ?: continue
                val targetKey = b64(target.publicKey)
                helpers.forEach { h ->
                    plan.getOrPut(h.id) { mutableMapOf() }.getOrPut(first.groupId) { mutableMapOf() }
                        .getOrPut(first.uuid) { mutableListOf() }.add(targetKey)
                }
                db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                    put("delegated_at", now)
                    put("helpers", helpers.joinToString(",") { it.id.toString() })
                }, "message_id = ? AND peer_id = ?", arrayOf(messageId, r.peerId))
                delegated++
            }
        }
        plan.forEach { (helperId, byGroup) ->
            byGroup.forEach { (groupId, byMessage) ->
                val gid = gidOf(groupId) ?: return@forEach
                byMessage.entries.chunked(DELEGATE_CHUNK).forEach { chunk ->
                    val items = JSONArray()
                    chunk.forEach { (uuid, keys) -> items.put(JSONObject().put("id", uuid).put("k", JSONArray(keys))) }
                    enqueue(helperId, PeerProtocol.GROUP_DELEGATE, JSONObject().put("g", b64(gid)).put("d", items))
                }
            }
        }
        delegated
    }

    /**
     * A member (the author) asks me to deliver THEIR group messages to other members they cannot
     * reach. I add them to the ones to pass on: I send as soon as I find them online.
     * Checks: only messages written by the requester, signed (I relay them as they wrote them),
     * only to group members; whoever joined later does not get them (frameFor).
     */
    suspend fun onDelegate(link: Contact, j: JSONObject) = repo.io {
        if (link.blocked) return@io
        val gid = gid(j) ?: return@io
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return@io
        if (memberRow(groupId, link.publicKey) == null) return@io
        val items = j.optJSONArray("d") ?: return@io
        val me = myKey()
        var added = 0
        for (i in 0 until minOf(items.length(), MAX_DELEGATE_ITEMS)) {
            val item = items.optJSONObject(i) ?: continue
            val uuid = item.optString("id").takeIf(Sanitize::isValidId) ?: continue
            val messageId = db.query(
                "SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND sender_id = ? AND outgoing = 0 AND g_meta IS NOT NULL",
                arrayOf<Any>(groupId, uuid, link.id)
            ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: continue
            val keys = item.optJSONArray("k") ?: continue
            for (n in 0 until minOf(keys.length(), MAX_GROUP_MEMBERS)) {
                val key = runCatching { Base64.decode(keys.getString(n), Base64.NO_WRAP) }.getOrNull() ?: continue
                if (key.contentEquals(me) || key.contentEquals(link.publicKey)) continue
                if (memberRow(groupId, key) == null) continue
                val peer = repo.findContactIdByKey(key)?.let(repo::loadContact)?.takeIf { !it.blocked } ?: continue
                val row = db.insert("group_relays", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                    put("message_id", messageId)
                    put("peer_id", peer.id)
                    put("state", MessageState.QUEUED.name)
                })
                if (row != -1L) added++
            }
        }
        if (added > 0) repo.requestWork()
    }

    // ---------------------------------------------------------------- Periodic recovery

    /** Last message comparison (GROUP_HAVE) with a member, per group (memory only). */
    private val lastSyncAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val lastSyncTry = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val syncCursor = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /**
     * Groups where I have not compared with any member for [olderThan]: for each, ONE member to
     * retry with, rotating among the most recently seen (if one is not there, the next is tried
     * next time). On connecting we exchange the missing messages both ways: I recover theirs, they
     * recover mine, including those the author could not get to them.
     */
    suspend fun stalePeersForSync(olderThan: Long): List<Long> = repo.io {
        val now = System.currentTimeMillis()
        db.query("SELECT contact_id FROM chat_groups WHERE state = ?", arrayOf(GroupState.ACTIVE.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            .mapNotNull { groupId ->
                if (now - (lastSyncAt[groupId] ?: 0L) < olderThan || now - (lastSyncTry[groupId] ?: 0L) < olderThan) return@mapNotNull null
                val candidates = peerIds(groupId).mapNotNull(repo::loadContact).filter { !it.blocked }
                    .sortedByDescending { it.lastSeen ?: 0L }
                if (candidates.isEmpty()) return@mapNotNull null
                lastSyncTry[groupId] = now
                val i = (syncCursor.merge(groupId, 1, Int::plus) ?: 1) - 1
                candidates[i % candidates.size].id
            }.distinct()
    }

    class OutboxItem(val id: Long, val type: Byte, val payload: String)

    /** Control messages (invites, rosters, leaves, reactions, edits) for this contact. */
    suspend fun outbox(peerId: Long): List<OutboxItem> = repo.io {
        db.query("SELECT id, type, payload FROM group_outbox WHERE peer_id = ? ORDER BY id LIMIT 200", arrayOf(peerId))
            .use { c -> buildList { while (c.moveToNext()) add(OutboxItem(c.getLong(0), c.getInt(1).toByte(), c.getString(2))) } }
    }

    suspend fun outboxSent(id: Long) = repo.io {
        db.delete("group_outbox", "id = ?", arrayOf(id))
    }

    /** Group files to request from this member (download requested, not yet arrived). */
    suspend fun downloadRequests(peerId: Long): List<TuIoRepository.DownloadRequest> = repo.io {
        db.query(
            """
            SELECT m.id, m.uuid, m.file_size, g.gid FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE m.sender_id = ? AND m.outgoing = 0 AND m.state = ? AND g.state = ?
            """.trimIndent(),
            arrayOf<Any>(peerId, MessageState.REQUESTED.name, GroupState.ACTIVE.name)
        ).use { c ->
            buildList { while (c.moveToNext()) add(TuIoRepository.DownloadRequest(c.getLong(0), c.getString(1), c.getLong(2), c.getBlob(3))) }
        }
    }

    /** One of my group files, requested by a member it was meant for. */
    suspend fun outgoingFile(peerId: Long, gid: ByteArray, uuid: String): Message? = repo.io {
        db.query(
            """
            SELECT m.* FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id
            WHERE g.gid = ? AND m.uuid = ? AND m.outgoing = 1 AND m.kind = 'FILE'
              AND EXISTS (SELECT 1 FROM group_deliveries d WHERE d.message_id = m.id AND d.peer_id = ?)
            """.trimIndent(),
            arrayOf(gid, uuid, peerId)
        ).use { if (it.moveToFirst()) with(repo) { it.toMessage() } else null }
    }

    // ================================================================ Network: incoming

    /** Invite received from one of my contacts. Returns the invite (for the notification) or null. */
    suspend fun onInvite(from: Contact, j: JSONObject): GroupInvite? = repo.io {
        if (!from.canJoinGroups) return@io null
        val gid = gid(j) ?: return@io null
        // I am already in it, or I left it: no invite (also old invites left in the sender's
        // queue). To rejoin a group you left, delete its chat first.
        val existing = groupIdByGid(gid)?.let(::loadGroup)
        if (existing != null && (existing.isActive || existing.state == GroupState.LEFT)) return@io null
        val count = db.query("SELECT COUNT(*) FROM group_invites", emptyArray()).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (count >= MAX_INVITES) return@io null
        val id = db.insert("group_invites", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("gid", gid)
            put("from_id", from.id)
            put("name", Sanitize.displayText(j.optString("n"), MAX_NAME).ifBlank { "?" })
            put("members", j.optInt("c", 1).coerceIn(1, MAX_GROUP_MEMBERS))
            put("received_at", System.currentTimeMillis())
        })
        if (id == -1L) return@io null
        repo.notifyChanged()
        loadInvites().firstOrNull { it.id == id }
    }

    /** An invitee accepted: they join the group and everyone gets the new list. */
    suspend fun onJoin(from: Contact, j: JSONObject) = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid) ?: return@io
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        if (g.pending.none { it.id == from.id }) return@io // never invited (or invite cancelled)
        val key = bytes(j, "k") ?: return@io
        val onion = bytes(j, "o") ?: return@io
        if (key.contentEquals(myKey())) return@io
        db.delete("group_pending", "group_id = ? AND contact_id = ?", arrayOf(groupId, from.id))
        // They accepted on the 1:1 channel: I know for sure this group identity is my contact.
        if (!from.publicKey.contentEquals(key)) linkContact(key, from.id)
        if (g.members.none { it.key.contentEquals(key) }) {
            if (g.members.size >= MAX_GROUP_MEMBERS) {
                repo.notifyChanged()
                return@io
            }
            val joinerName = Sanitize.displayText(j.optString("n"), MAX_NAME).ifBlank { from.name }
            insertMember(groupId, key, onion, joinerName, false, System.currentTimeMillis(), signKey = bytes(j, "sk"))
            repo.insertGroupEvent(groupId, GroupEvent.JOINED, knownContact(key, null)?.name ?: from.name)
            bumpEpoch(groupId)
        }
        ensurePeers(groupId)
        // The new member does not know our group keys yet: the first list reaches them on the
        // 1:1 channel with whoever invited them (the same one they accepted on).
        val joinerPeer = repo.findContactIdByKey(key)
        broadcastRoster(groupId, extra = listOf(from.id), exclude = setOfNotNull(joinerPeer) - from.id)
        // Current group name and photo to the new member (over the group connection, after the list).
        joinerPeer?.let { broadcastInfo(groupId, name = true, photo = true, only = listOf(it)) }
        repo.notifyChanged()
        repo.requestWork()
    }

    suspend fun onDecline(from: Contact, j: JSONObject) = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid) ?: return@io
        db.delete("group_pending", "group_id = ? AND contact_id = ?", arrayOf(groupId, from.id))
        repo.notifyChanged()
    }

    /**
     * New member list. Accepted only if:
     * - it comes from an admin of the current list and is newer, or
     * - it is the first, from whoever invited me, after I accepted their invite.
     */
    suspend fun onRoster(from: Contact, j: JSONObject) = repo.io {
        val gid = gid(j) ?: return@io
        val epoch = j.getLong("e")
        val arr = j.getJSONArray("m")
        if (arr.length() !in 1..MAX_GROUP_MEMBERS) return@io
        val roster = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val k = bytes(o, "k") ?: return@mapNotNull null
            val on = bytes(o, "o") ?: return@mapNotNull null
            RosterEntry(k, on, Sanitize.displayText(o.optString("n"), MAX_NAME).ifBlank { "?" }, o.optBoolean("a"), o.optLong("t"), bytes(o, "sk"))
        }.distinctBy { it.key.toList() }
        if (roster.none { it.admin }) return@io
        val existingId = groupIdByGid(gid)
        val g = existingId?.let(::loadGroup)
        val invite = loadInvites().firstOrNull { it.gid.contentEquals(gid) && it.fromId == from.id && it.accepted }
        if (g != null && g.isActive) {
            val fromAdmin = g.members.any { it.admin && it.key.contentEquals(from.publicKey) }
            if (epoch <= g.epoch || (!fromAdmin && invite == null)) {
                invite?.let { db.delete("group_invites", "id = ?", arrayOf(it.id)) }
                return@io
            }
        } else if (invite == null) {
            return@io
        }
        val me = myKey()
        val includesMe = roster.any { it.key.contentEquals(me) }
        // Name (in my address book, if any) of the admin who sent me this list.
        val sendingAdmin = g?.members?.firstOrNull { !it.isMe && it.admin && it.key.contentEquals(from.publicKey) }
            ?.let { knownContact(it.key, null)?.name ?: it.name }
        if (existingId == null && !includesMe) return@io
        val name = Sanitize.displayText(j.optString("n"), MAX_NAME).trim().ifBlank { g?.name ?: invite?.groupName ?: "?" }
        val groupId = existingId ?: createGroupRow(name, gid)
        db.update("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("epoch", epoch)
            put("state", (if (includesMe) GroupState.ACTIVE else GroupState.REMOVED).name)
        }, "contact_id = ?", arrayOf(groupId))
        if (includesMe) {
            // The name in the list applies only until one with its timestamp arrives (GROUP_INFO): a
            // list from another admin not yet updated must not roll the name back.
            if (infoTs(groupId, "name_ts") == 0L) {
                db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("name", name) }, "id = ?", arrayOf(groupId))
            }
            // Who joined or is gone compared to the previous list: notices in the chat (not for
            // the first list, when I join).
            if (g != null && g.isActive) {
                roster.filter { r -> g.members.none { it.key.contentEquals(r.key) } && !r.key.contentEquals(me) }
                    .forEach { r -> repo.insertGroupEvent(groupId, GroupEvent.JOINED, knownContact(r.key, null)?.name ?: r.name) }
                // Who is gone: "removed by Ivan" only if the admin sending the list declares it.
                val removedByAdmin = bytes(j, "rm")
                g.members.filter { m -> !m.isMe && roster.none { it.key.contentEquals(m.key) } }
                    .forEach { m ->
                        val by = sendingAdmin?.takeIf { removedByAdmin?.contentEquals(m.key) == true } ?: "?"
                        repo.insertGroupEvent(groupId, GroupEvent.REMOVED, by, m.name)
                    }
                // New admins (appointed by an admin, or replacing the last admin who left).
                roster.filter { r -> r.admin && g.members.any { m -> !m.admin && m.key.contentEquals(r.key) } }
                    .forEach { r ->
                        if (r.key.contentEquals(me)) repo.insertGroupEvent(groupId, GroupEvent.ADMIN_YOU, "?")
                        else repo.insertGroupEvent(groupId, GroupEvent.ADMIN, "?", knownContact(r.key, null)?.name ?: r.name)
                    }
            }
            db.delete("group_members", "group_id = ?", arrayOf(groupId))
            roster.forEach { insertMember(groupId, it.key, it.onion, it.name, it.admin, it.joinedAt.takeIf { t -> t > 0 } ?: System.currentTimeMillis(), it.signKey) }
            ensurePeers(groupId)
            dropQueuedForNonMembers(groupId)
            // Groups created before the chain: my signing key is not in the list yet. I send it to
            // the admins (over the authenticated channel), who add it and republish the list.
            val mySk = identity.groupSigningPublicKey()
            if (roster.none { it.key.contentEquals(me) && it.signKey.contentEquals(mySk) }) {
                val payload = JSONObject().put("g", b64(gid)).put("sk", b64(mySk))
                roster.filter { it.admin && !it.key.contentEquals(me) }
                    .mapNotNull { repo.findContactIdByKey(it.key) }
                    .forEach { enqueue(it, PeerProtocol.GROUP_KEY, payload) }
            }
            if (existingId == null) repo.unarchive(groupId)
        } else {
            // An admin removed me from the group: notice in the chat (besides the bottom bar).
            if (g != null && g.isActive) repo.insertGroupEvent(groupId, GroupEvent.REMOVED_YOU, sendingAdmin ?: "?")
            dropAllQueued(groupId)
            db.delete("group_pending", "group_id = ?", arrayOf(groupId))
        }
        // Whoever invited me sent the list on the 1:1 channel stating their group identity.
        if (invite != null && includesMe) {
            bytes(j, "s")?.takeIf { s -> !s.contentEquals(from.publicKey) && roster.any { it.key.contentEquals(s) } }
                ?.let { linkContact(it, from.id) }
        }
        invite?.let { db.delete("group_invites", "id = ?", arrayOf(it.id)) }
        cleanupPeers()
        repo.notifyChanged()
        repo.requestWork()
    }

    /** A member leaves. Admins publish the new list; the others just remove them. */
    suspend fun onLeave(peer: Contact, j: JSONObject) = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid) ?: return@io
        val g = loadGroup(groupId)?.takeIf { it.isActive } ?: return@io
        val m = g.members.firstOrNull { !it.isMe && it.key.contentEquals(peer.publicKey) } ?: return@io
        deleteMember(groupId, m.key)
        repo.insertGroupEvent(groupId, GroupEvent.LEFT, m.name)
        if (g.iAmAdmin) {
            bumpEpoch(groupId)
            broadcastRoster(groupId)
        }
        dropQueuedForNonMembers(groupId)
        cleanupPeers()
        repo.notifyChanged()
        repo.requestWork()
    }

    /** Group and sender name, if they really are a member of an active group. */
    private fun memberContext(peer: Contact, gid: ByteArray): Pair<Long, String>? {
        if (peer.blocked) return null
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return null
        val rosterName = db.query(
            "SELECT name FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, peer.publicKey)
        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        return groupId to (knownContact(peer.publicKey, peer)?.name ?: rosterName)
    }

    // ================================================================ Message chain
    //
    // Every group message has: the author, a counter (Lamport: one more than the highest the
    // author had seen), the time, the last messages the author had seen (previous "links")
    // and the author's Ed25519 signature over all this and the content. So:
    // - any member can relay it to the others, but nobody can alter or forge it;
    // - all phones put it at the same point of the conversation (counter order), even if it
    //   arrives late: the conversation makes the same sense for everyone;
    // - if a link of the chain is missing, it is requested from whoever is connected.

    /** Result of a group message just saved: chat, message and missing links to request. */
    class Incoming(val group: Contact, val message: Message, val missing: List<String>)

    private class Authored(
        val groupId: Long, val authorId: Long, val authorName: String, val lamport: Long?, val ts: Long,
        val meta: String?, val prev: List<String>, val authorKey: ByteArray,
        val expireMs: Long? = null, val viewOnce: Boolean = false,
        /** File caption as signed by the author (cleaned only when saving it). */
        val caption: String? = null,
        /** Timed photos/videos sent together (signed): one timer for all. */
        val timedGroup: String? = null,
    )

    /** Signs a message I just wrote: counter, previous links, signature. */
    private fun chain(groupId: Long, messageId: Long) {
        val gid = gidOf(groupId) ?: return
        val m = repo.loadMessage(messageId) ?: return
        val sha = fileSha(messageId)
        val lamport = maxLamport(groupId) + 1
        val prev = lastUuids(groupId, PREV_COUNT, excluding = m.uuid)
        val mime = if (m.kind == MessageKind.FILE) m.fileMime ?: "application/octet-stream" else ""
        val me = myKey()
        val once = m.kind == MessageKind.FILE && m.isViewOnce
        val cap = m.caption?.takeIf { m.kind == MessageKind.FILE }
        val tg = m.timedGroup?.takeIf { m.kind == MessageKind.FILE && m.expireMs != null }
        val sig = identity.signGroupMessage(
            signedBytes(gid, m.uuid, me, lamport, m.timestamp, prev, m.kind, m.body, mime, m.fileSize, sha, m.replyTo, extras(m.expireMs, once, cap, tg))
        )
        val meta = JSONObject().put("a", b64(me)).put("lc", lamport).put("ts", m.timestamp)
            .put("p", JSONArray(prev)).put("s", b64(sig))
            .apply { if (m.kind == MessageKind.FILE) put("rn", m.body).put("rm", mime) }
            .apply { m.expireMs?.let { put("x", it) }; if (once) put("v", 1); cap?.let { put("cap", it) }; tg?.let { put("tg", it) } }
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("lamport", lamport)
            put("g_meta", meta.toString())
        }, "id = ?", arrayOf(messageId))
    }

    /** Incoming group text (from the author or relayed by another member). null = duplicate or invalid. */
    suspend fun incomingText(link: Contact, gid: ByteArray, uuid: String, body: String, replyTo: String?, frame: JSONObject): Incoming? = repo.io {
        val a = authorize(link, gid, uuid, frame, MessageKind.TEXT, body, "", 0, null, replyTo) ?: return@io null
        store(a, uuid, replyTo) {
            put("kind", MessageKind.TEXT.name)
            put("body", body)
            put("state", MessageState.RECEIVED.name)
            putExpiry(a.expireMs)
        }?.also { planRelays(a.groupId, it.message.id, uuid, a.authorKey, a.authorId, link, frame) }
    }

    /** Announcement of a file in the group (the content is requested from the author). */
    suspend fun incomingFileOffer(
        link: Contact, gid: ByteArray, uuid: String, rawName: String, rawMime: String, name: String, mime: String,
        size: Long, sha256: ByteArray, autoDownload: Boolean, replyTo: String?, frame: JSONObject,
    ): Incoming? = repo.io {
        val a = authorize(link, gid, uuid, frame, MessageKind.FILE, rawName, rawMime, size, sha256, replyTo) ?: return@io null
        // "View once" applies whatever the inferred type: it must never end up among normal files.
        val once = a.viewOnce
        store(a, uuid, replyTo) {
            put("kind", MessageKind.FILE.name)
            put("body", name.take(120))
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha256)
            // "View once": always downloaded (it is opened only once, inside Kumo).
            put("state", (if (autoDownload || once) MessageState.REQUESTED else MessageState.OFFERED).name)
            // Auto-download: the message appears (and is notified) only when the file has arrived.
            if (autoDownload || once) put("hidden", 1)
            putExpiry(a.expireMs)
            TuIoRepository.cleanCaption(a.caption)?.let { put("caption", it) }
            putTimedGroup(a.expireMs, a.timedGroup)
            if (once) put("view_once", 1)
            if (mime.startsWith("audio/")) Waveform.clean(frame.optString("wf"))?.let { put("waveform", it) }
        }?.also {
            planRelays(a.groupId, it.message.id, uuid, a.authorKey, a.authorId, link, frame)
            // Arrived after the first of its batch was seen: same expiry as the others.
            if (a.timedGroup != null) repo.shareGroupTimers()
        }
    }

    /**
     * Who wrote the message and whether we can trust it:
     * - whoever delivers it must be a group member;
     * - the author must be a member; if not the one delivering it (relayed), the signature is mandatory;
     * - a present but forged signature drops the message.
     */
    private fun authorize(
        link: Contact, gid: ByteArray, uuid: String, j: JSONObject, kind: MessageKind,
        body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?,
    ): Authored? {
        if (link.blocked) return null
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return null
        if (memberRow(groupId, link.publicKey) == null) return null
        // Already here, or deleted by me (manually or by timer): it does not come back.
        if (repo.messageExists(groupId, uuid) || repo.isTombstoned(groupId, uuid)) return null
        val author = bytes(j, "a") ?: link.publicKey
        if (author.contentEquals(myKey())) return null
        val row = memberRow(groupId, author) ?: return null
        val authorContact = repo.findContactIdByKey(author)?.let(repo::loadContact) ?: return null
        if (authorContact.blocked) return null
        // The author had already deleted it "for everyone" before it reached me (only they can).
        if (repo.consumePendingDelete(groupId, uuid, authorContact.id)) return null
        val lamport = if (j.has("lc")) j.optLong("lc").takeIf { it > 0 } else null
        val ts = j.optLong("ts", 0)
        val prev = j.optJSONArray("p")?.let { arr ->
            (0 until minOf(arr.length(), MAX_PREV)).mapNotNull { arr.optString(it).takeIf(Sanitize::isValidId) }
        }.orEmpty()
        val sig = j.optString("s").takeIf { it.isNotEmpty() }?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
        val direct = author.contentEquals(link.publicKey)
        val signKey = row.second
        // Timed / "view once": these are signed too (nobody can strip them).
        val expireMs = if (j.has("x")) j.optLong("x", 0).takeIf { it > 0 } else null
        val viewOnce = kind == MessageKind.FILE && j.optInt("v", 0) == 1
        // Caption (files only): signed as is; too long = invalid.
        val caption = j.optString("cap").takeIf { kind == MessageKind.FILE && it.isNotEmpty() }
        if (caption != null && caption.length > TuIoRepository.MAX_CAPTION_CHARS * 2) return null
        // Timed photo/video batch: signed; an invalid id = invalid message.
        val timedGroup = j.optString("tg").takeIf { kind == MessageKind.FILE && expireMs != null && it.isNotEmpty() }
        if (timedGroup != null && validTimedGroup(timedGroup) == null) return null
        val verified = if (sig != null && signKey != null && lamport != null) {
            runCatching<Unit> {
                Ed25519Verify(signKey).verify(sig, signedBytes(gid, uuid, author, lamport, ts, prev, kind, body, mime, size, sha, replyTo, extras(expireMs, viewOnce, caption, timedGroup)))
            }.isSuccess
        } else false
        if (sig != null && signKey != null && !verified) return null // forged signature: dropped
        if (!direct && !verified) return null // relayed without a verifiable signature: not trusted
        // Only messages with a verified signature can be relayed to others (as the author wrote them).
        val meta = if (verified) JSONObject().put("a", b64(author)).put("lc", lamport).put("ts", ts)
            .put("p", JSONArray(prev)).put("s", b64(sig!!))
            .apply { if (kind == MessageKind.FILE) put("rn", body).put("rm", mime) }
            .apply { expireMs?.let { put("x", it) }; if (viewOnce) put("v", 1); caption?.let { put("cap", it) }; timedGroup?.let { put("tg", it) } }.toString() else null
        val name = knownContact(author, authorContact)?.name ?: row.first
        return Authored(groupId, authorContact.id, name, lamport, ts, meta, prev, author, expireMs, viewOnce, caption, timedGroup)
    }

    private fun store(a: Authored, uuid: String, replyTo: String?, content: ContentValues.() -> Unit): Incoming? {
        val now = System.currentTimeMillis()
        repo.unarchive(a.groupId)
        // The author's time (never in the future), but never before the messages they had already
        // seen (previous links and the message replied to): with a clock behind, the answer would end
        // up above the question. This way the chat, in time order, always makes sense.
        val seen = (a.prev + listOfNotNull(replyTo)).filter(Sanitize::isValidId)
        val floor = if (seen.isEmpty()) 0L else db.query(
            "SELECT MAX(timestamp) FROM messages WHERE contact_id = ? AND uuid IN (${seen.joinToString(",") { "?" }})",
            arrayOf<Any>(a.groupId, *seen.toTypedArray())
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        val ts = maxOf(a.ts.takeIf { it in 1..now } ?: now, minOf(floor + 1, now))
        val id = db.insert("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            content()
            put("uuid", uuid)
            put("contact_id", a.groupId)
            put("outgoing", 0)
            put("timestamp", ts)
            put("sender_id", a.authorId)
            put("sender_name", a.authorName)
            put("reply_to", replyTo?.takeIf(Sanitize::isValidId))
            put("lamport", a.lamport ?: (maxLamport(a.groupId) + 1))
            put("g_meta", a.meta)
        })
        if (id == -1L) return null
        repo.notifyChanged()
        val group = repo.loadContact(a.groupId) ?: return null
        val m = repo.loadMessage(id) ?: return null
        return Incoming(group, m, a.prev.filterNot { repo.messageExists(a.groupId, it) || repo.isTombstoned(a.groupId, it) })
    }

    /**
     * The message as signed by the author, to deliver or relay it. null = not relayable.
     * With [toPeer]: only if that member was already in the group when it was written
     * (newcomers do not get the earlier history, as in other apps).
     */
    suspend fun frameFor(messageId: Long, toPeer: Contact? = null): Pair<Byte, JSONObject>? = repo.io { frameNow(messageId, toPeer) }

    /** Text with mentions translated into the names I chose (previews, forwards outside the group). */
    internal fun plainMentions(groupId: Long, text: String): String {
        if ("@[k:" !in text) return text
        val names = loadGroup(groupId)?.members?.associate { Mentions.id(it.key) to it.name }.orEmpty()
        return Mentions.plain(text) { names[it] }
    }

    private fun frameNow(messageId: Long, toPeer: Contact?): Pair<Byte, JSONObject>? = run {
        if (toPeer != null && !visibleTo(messageId, toPeer)) return@run null
        buildFrame(messageId)
    }

    /** Was member [peer] in the group when the message was written? */
    private fun visibleTo(messageId: Long, peer: Contact): Boolean =
        db.query(
            """
            SELECT m.timestamp, gm.joined_at FROM messages m JOIN group_members gm ON gm.group_id = m.contact_id
            WHERE m.id = ? AND gm.member_key = ?
            """.trimIndent(),
            arrayOf(messageId, peer.publicKey)
        ).use { it.moveToFirst() && it.getLong(0) >= it.getLong(1) - JOIN_TOLERANCE_MS }

    private fun buildFrame(messageId: Long): Pair<Byte, JSONObject>? {
        return db.query(
            """
            SELECT m.uuid, m.kind, m.body, m.file_mime, m.file_size, m.file_sha256, m.reply_to, m.g_meta, m.outgoing, g.gid, m.waveform
            FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE m.id = ?
            """.trimIndent(),
            arrayOf(messageId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val meta = if (c.isNull(7)) null else JSONObject(c.getString(7))
            // Messages from before the chain: only mine, and only directly (unsigned).
            if (meta == null && c.getLong(8) != 1L) return null
            val kind = MessageKind.valueOf(c.getString(1))
            val j = JSONObject().put("id", c.getString(0)).put("g", b64(c.getBlob(9)))
            if (!c.isNull(6)) j.put("r", c.getString(6))
            meta?.let { j.put("a", it.getString("a")).put("lc", it.getLong("lc")).put("ts", it.getLong("ts")).put("p", it.getJSONArray("p")).put("s", it.getString("s")) }
            // Signed fields of a timed / "view once" message: relayed unchanged.
            meta?.let {
                if (it.has("x")) j.put("x", it.getLong("x")); if (it.optInt("v", 0) == 1) j.put("v", 1)
                it.optString("cap").takeIf { c -> c.isNotEmpty() }?.let { c -> j.put("cap", c) }
            it.optString("tg").takeIf { g -> g.isNotEmpty() }?.let { g -> j.put("tg", g) }
            }
            when (kind) {
                // Edited text: the signed original (the edit travels separately, see broadcastEdit).
                MessageKind.TEXT -> PeerProtocol.TEXT to j.put("body", meta?.optString("ob")?.takeIf { it.isNotEmpty() } ?: c.getString(2))
                MessageKind.FILE -> {
                    val sha = if (c.isNull(5)) return null else c.getBlob(5)
                    PeerProtocol.FILE_OFFER to j
                        .put("name", meta?.optString("rn")?.takeIf { it.isNotEmpty() } ?: c.getString(2))
                        .put("mime", meta?.optString("rm")?.takeIf { it.isNotEmpty() } ?: (if (c.isNull(3)) "application/octet-stream" else c.getString(3)))
                        .put("size", c.getLong(4))
                        .put("sha", b64(sha))
                        // Voice note waveform (unsigned: only drawn, harmless if altered).
                        .apply { if (!c.isNull(10)) put("wf", c.getString(10)) }
                }
                MessageKind.EVENT -> null // local notices: never sent
            }
        }
    }

    /**
     * When a connection with a member opens: for each shared group, the latest messages I have.
     * They do the same: each sends the other what they are missing.
     */
    suspend fun haveFrames(peer: Contact): List<JSONObject> = repo.io {
        sharedGroups(peer).map { (groupId, gid) ->
            JSONObject().put("g", b64(gid)).put("ids", JSONArray(lastUuids(groupId, SYNC_WINDOW, relayableOnly = true)))
                .put("hub", iAmHub()) // I act as a hub: writers can send to me and I spread it
                // Time of the last name/photo I received: if an admin has newer ones they send them.
                .put("nt", infoTs(groupId, "name_ts")).put("pt", infoTs(groupId, "photo_ts"))
        }
    }

    /** Name/photo already resent to a member ("group:member" → when): at most every 6 hours. */
    private val infoResent = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * As admin, on connecting with a member: if their group name/photo are older than mine (or
     * they never got them: older version, or offline when they changed), I resend them. Previously
     * name and photo were sent only at the moment of the change: whoever missed them never got
     * them. Versions that do not report the time ("pt" missing) get them anyway.
     */
    private fun resendInfoIfOld(groupId: Long, peer: Contact, j: JSONObject) {
        if (loadGroup(groupId)?.iAmAdmin != true) return
        val myNt = infoTs(groupId, "name_ts")
        val myPt = infoTs(groupId, "photo_ts")
        val needName = myNt > 0 && (!j.has("nt") || j.optLong("nt") < myNt)
        val needPhoto = myPt > 0 && (!j.has("pt") || j.optLong("pt") < myPt)
        if (!needName && !needPhoto) return
        val key = "$groupId:${peer.id}"
        val now = System.currentTimeMillis()
        if (now - (infoResent[key] ?: 0L) < INFO_RESEND_INTERVAL) return
        infoResent[key] = now
        broadcastInfo(groupId, name = needName, photo = needPhoto, only = listOf(peer.id))
        repo.requestWork()
    }

    /** Reply to GROUP_HAVE: my messages they are missing and the list of those I am missing. */
    class SyncReply(val send: List<Long>, val want: JSONObject?)

    suspend fun onHave(peer: Contact, j: JSONObject): SyncReply? = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid)?.takeIf(::isActiveGroup) ?: return@io null
        if (peer.blocked || memberRow(groupId, peer.publicKey) == null) return@io null
        lastSyncAt[groupId] = System.currentTimeMillis()
        markHub(peer, j.optBoolean("hub"))
        resendInfoIfOld(groupId, peer, j)
        val theirs = ids(j)
        val send = relayable(groupId, SYNC_WINDOW, since = joinedAt(groupId, peer)).filter { (_, uuid) -> uuid !in theirs }.map { it.first }
        val missing = theirs.filterNot { repo.messageExists(groupId, it) || repo.isTombstoned(groupId, it) }.take(SYNC_WINDOW)
        SyncReply(send, missing.takeIf { it.isNotEmpty() }?.let { JSONObject().put("g", j.getString("g")).put("ids", JSONArray(it)) })
    }

    /** A member asks us for missing links: the ones we have (and can relay). */
    suspend fun onWant(peer: Contact, j: JSONObject): List<Long> = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid)?.takeIf(::isActiveGroup) ?: return@io emptyList()
        if (peer.blocked || memberRow(groupId, peer.publicKey) == null) return@io emptyList()
        val wanted = ids(j).toSet()
        relayable(groupId, 1_000, since = joinedAt(groupId, peer)).filter { it.second in wanted }.map { it.first }.take(SYNC_WINDOW)
    }

    /** Request for missing links to send to whoever just delivered us a message. */
    fun wantFrame(group: Contact, missing: List<String>): JSONObject? {
        val gid = gidOf(group.id) ?: return null
        return missing.takeIf { it.isNotEmpty() }?.let { JSONObject().put("g", b64(gid)).put("ids", JSONArray(it.take(SYNC_WINDOW))) }
    }

    /** Members (local contacts) to relay a message to, if they are connected right now. */
    suspend fun memberPeers(groupId: Long): Set<Long> = repo.io { peerIds(groupId).toSet() }

    /**
     * Whom to sync with to recover missed messages: the most recently seen members (one online is
     * enough to get everything). [groupId] null = all active groups.
     */
    suspend fun syncPeers(groupId: Long?, perGroup: Int): List<Long> = repo.io {
        val groups = groupId?.let { listOf(it) } ?: db.query("SELECT contact_id FROM chat_groups WHERE state = ?", arrayOf(GroupState.ACTIVE.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        groups.filter(::isActiveGroup).flatMap { gId ->
            peerIds(gId).mapNotNull(repo::loadContact).filter { !it.blocked }
                .sortedByDescending { it.lastSeen ?: 0L }.take(perGroup).map { it.id }
        }.distinct()
    }

    /** A member (groups created before the chain) sends me their signing key: as admin I add it. */
    suspend fun onGroupKey(peer: Contact, j: JSONObject) = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid) ?: return@io
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        val sk = bytes(j, "sk") ?: return@io
        val m = g.members.firstOrNull { !it.isMe && it.key.contentEquals(peer.publicKey) } ?: return@io
        if (m.signKey.contentEquals(sk)) return@io
        memberRowId(groupId, m.key)?.let { row ->
            db.update("group_members", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("sign_key", sk) }, "rowid = ?", arrayOf(row))
        }
        bumpEpoch(groupId)
        broadcastRoster(groupId)
        repo.notifyChanged()
        repo.requestWork()
    }

    // ================================================================ "Let's add each other"
    //
    // Two group members who are not contacts already have each other's keys (from the group list,
    // signed by an admin): it is enough that both agree to become contacts (Invisible mode).
    // They stay "unverified" until they compare the safety code.

    fun observePeerRequests(): Flow<List<PeerRequest>> = repo.changes.map {
        db.query(
            """
            SELECT r.contact_id, c.name, r.group_name, r.created_at FROM peer_requests r JOIN contacts c ON c.id = r.contact_id
            WHERE r.outgoing = 0 AND c.blocked = 0 AND c.status = ? ORDER BY r.created_at DESC
            """.trimIndent(),
            arrayOf(ContactStatus.GROUP_PEER.name)
        ).use { c -> buildList { while (c.moveToNext()) add(PeerRequest(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))) } }
    }.flowOn(Dispatchers.IO)

    /** I ask a member (not yet a contact) to add each other as contacts. */
    suspend fun requestContact(peerId: Long) = repo.io {
        val peer = repo.loadContact(peerId)?.takeIf { it.isGroupPeer && !it.blocked } ?: return@io
        val groupName = sharedGroupName(peer) ?: return@io
        if (hasRequest(peerId, outgoing = false)) {
            acceptNow(peerId) // they had already asked
        } else {
            db.insert("peer_requests", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
                put("contact_id", peerId)
                put("outgoing", 1)
                put("group_name", groupName)
                put("created_at", System.currentTimeMillis())
            })
            enqueue(peerId, PeerProtocol.PEER_REQUEST, JSONObject().put("n", myName()).put("gn", groupName))
        }
        repo.notifyChanged()
        repo.requestWork()
    }

    /** Incoming request. If I had asked too, we become contacts right away. */
    suspend fun onPeerRequest(peer: Contact, j: JSONObject): PeerRequest? = repo.io {
        if (!peer.isGroupPeer || peer.blocked || sharedGroupName(peer) == null) return@io null
        if (hasRequest(peer.id, outgoing = true)) {
            acceptNow(peer.id)
            repo.notifyChanged()
            repo.requestWork()
            return@io null
        }
        val groupName = Sanitize.displayText(j.optString("gn"), MAX_NAME).ifBlank { sharedGroupName(peer) }
        db.insert("peer_requests", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("contact_id", peer.id)
            put("outgoing", 0)
            put("group_name", groupName)
            put("created_at", System.currentTimeMillis())
        })
        repo.notifyChanged()
        PeerRequest(peer.id, peer.name, groupName, System.currentTimeMillis())
    }

    suspend fun acceptPeerRequest(contactId: Long) = repo.io {
        if (!hasRequest(contactId, outgoing = false)) return@io
        acceptNow(contactId)
        repo.notifyChanged()
        repo.requestWork()
    }

    suspend fun declinePeerRequest(contactId: Long) = repo.io {
        db.delete("peer_requests", "contact_id = ? AND outgoing = 0", arrayOf(contactId))
        repo.notifyChanged()
    }

    /**
     * They accepted my request (or write to me privately after accepting it: their "yes" may
     * arrive after the first message). Returns true if we are now contacts.
     */
    suspend fun onPeerAccept(peer: Contact): Boolean = repo.io {
        if (!peer.isGroupPeer || !hasRequest(peer.id, outgoing = true)) return@io false
        upgradeToContact(peer.id)
        repo.notifyChanged()
        true
    }

    private fun acceptNow(contactId: Long) {
        upgradeToContact(contactId)
        enqueue(contactId, PeerProtocol.PEER_ACCEPT, JSONObject())
    }

    /** From group member to real contact (Invisible, unverified, messages to accept). */
    private fun upgradeToContact(contactId: Long) {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("status", ContactStatus.ACTIVE.name)
            put("mode", ConnectionMode.HIDDEN.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 0)
            put("archived", 0)
        }, "id = ? AND status = ?", arrayOf<Any>(contactId, ContactStatus.GROUP_PEER.name))
        db.delete("peer_requests", "contact_id = ?", arrayOf(contactId))
    }

    internal fun hasRequest(contactId: Long, outgoing: Boolean): Boolean =
        db.query("SELECT 1 FROM peer_requests WHERE contact_id = ? AND outgoing = ?", arrayOf<Any>(contactId, if (outgoing) 1 else 0))
            .use { it.moveToFirst() }

    suspend fun hasOutgoingRequest(contactId: Long): Boolean = repo.io { hasRequest(contactId, outgoing = true) }

    /** Name of an active group we are both in (null = none: no requests). */
    private fun sharedGroupName(peer: Contact): String? =
        sharedGroups(peer).firstOrNull()?.let { (groupId, _) -> repo.loadContact(groupId)?.name }

    /** Active groups this contact is also in (with their group key). */
    private fun sharedGroups(peer: Contact): List<Pair<Long, ByteArray>> =
        db.query(
            """
            SELECT g.contact_id, g.gid FROM chat_groups g JOIN group_members m ON m.group_id = g.contact_id
            WHERE g.state = ? AND m.member_key = ?
            """.trimIndent(),
            arrayOf(GroupState.ACTIVE.name, peer.publicKey)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getBlob(1)) } }

    // ---------------------------------------------------------------- Chain internals

    /** Roster name and signing key of a member (null = not in the group). */
    private fun memberRow(groupId: Long, key: ByteArray): Pair<String, ByteArray?>? =
        db.query("SELECT name, sign_key FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, key))
            .use { if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) null else it.getBlob(1)) else null }

    private fun maxLamport(groupId: Long): Long =
        db.query("SELECT MAX(lamport) FROM messages WHERE contact_id = ?", arrayOf(groupId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }

    /** Latest group messages in chain order (newest first). */
    private fun lastUuids(groupId: Long, limit: Int, excluding: String? = null, relayableOnly: Boolean = false): List<String> =
        db.query(
            // Scheduled messages do not exist for the others yet: never referenced as previous links.
            "SELECT uuid FROM messages WHERE contact_id = ? AND uuid != ? AND kind != 'EVENT' AND state != 'SCHEDULED' ${if (relayableOnly) "AND g_meta IS NOT NULL" else ""} " +
                "ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit",
            arrayOf<Any>(groupId, excluding.orEmpty())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /**
     * (id, uuid) of the latest messages I can relay (signed by the author), only those written
     * after [since] (when the recipient joined the group).
     */
    private fun relayable(groupId: Long, limit: Int, since: Long): List<Pair<Long, String>> =
        db.query(
            "SELECT id, uuid FROM messages WHERE contact_id = ? AND g_meta IS NOT NULL AND timestamp >= ? " +
                "ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit",
            arrayOf<Any>(groupId, since - JOIN_TOLERANCE_MS)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }

    /** When this member joined the group (according to the admins' list). */
    private fun joinedAt(groupId: Long, peer: Contact): Long =
        db.query("SELECT joined_at FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, peer.publicKey))
            .use { if (it.moveToFirst()) it.getLong(0) else Long.MAX_VALUE }

    private fun ids(j: JSONObject): List<String> = j.optJSONArray("ids")?.let { arr ->
        (0 until minOf(arr.length(), MAX_IDS)).mapNotNull { arr.optString(it).takeIf(Sanitize::isValidId) }
    }.orEmpty()

    private fun fileSha(messageId: Long): ByteArray? =
        db.query("SELECT file_sha256 FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }

    /** What the author signs: group, id, author, counter, time, previous links and content. */
    private fun signedBytes(
        gid: ByteArray, uuid: String, author: ByteArray, lamport: Long, ts: Long, prev: List<String>,
        kind: MessageKind, body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?, extra: String = "",
    ): ByteArray = (listOf(
        "kumo-group-v1", b64(gid), uuid, b64(author), lamport.toString(), ts.toString(), prev.joinToString(","),
        kind.name, body, mime, size.toString(), sha?.let(::b64).orEmpty(), replyTo.orEmpty(),
    ) + listOfNotNull(extra.takeIf { it.isNotEmpty() })).joinToString("\u0000").toByteArray(Charsets.UTF_8)

    /**
     * Fields added in 1.5 (timed message, "view once"), signed only if present:
     * normal messages have the same signature as before.
     */
    private fun extras(expireMs: Long?, viewOnce: Boolean, caption: String? = null, timedGroup: String? = null): String =
        // The caption (1.12) goes last: it may contain ";" and "=" without ambiguity. Signed only if present.
        // The timed photo/video batch (1.13, a UUID) before the caption, only if present.
        listOfNotNull(expireMs?.let { "x=$it" }, "v=1".takeIf { viewOnce }, timedGroup?.let { "g=$it" }, caption?.let { "c=$it" }).joinToString(";")

    /**
     * Content of a group file: only if announced by THIS member and requested by us.
     * Returns the slot and the group chat id (for the file's storage key).
     */
    suspend fun beginIncomingFile(peer: Contact, gid: ByteArray, uuid: String, size: Long, sha256: ByteArray): Pair<TuIoRepository.IncomingFileSlot, Long>? = repo.io {
        val (groupId, _) = memberContext(peer, gid) ?: return@io null
        val row = db.query(
            "SELECT id, state, file_size, file_sha256 FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND sender_id = ?",
            arrayOf<Any>(groupId, uuid, peer.id)
        ).use { if (it.moveToFirst()) arrayOf<Any?>(it.getLong(0), it.getString(1), it.getLong(2), it.getBlob(3)) else null } ?: return@io null
        val state = row[1] as String
        if (state != MessageState.REQUESTED.name && state != MessageState.RECEIVING.name) return@io null
        if (row[2] as Long != size || !(row[3] as ByteArray?).contentEquals(sha256)) return@io null
        val id = row[0] as Long
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.RECEIVING.name)
            put("transferred", 0)
        }, "id = ?", arrayOf(id))
        repo.notifyChanged()
        TuIoRepository.IncomingFileSlot(id, fromOffer = true) to groupId
    }

    /** A member's reaction to a group message ("" = removed). */
    suspend fun incomingReaction(peer: Contact, gid: ByteArray, uuid: String, emoji: String?) = repo.io {
        val (groupId, _) = memberContext(peer, gid) ?: return@io
        val messageId = db.query("SELECT id FROM messages WHERE contact_id = ? AND uuid = ?", arrayOf<Any>(groupId, uuid))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        if (emoji == null) {
            db.delete("group_reactions", "message_id = ? AND peer_id = ?", arrayOf(messageId, peer.id))
        } else {
            db.insert("group_reactions", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
                put("message_id", messageId)
                put("peer_id", peer.id)
                put("emoji", emoji)
            })
        }
        repo.notifyChanged()
    }

    /** A member edited one of their messages (or a caption): the previous version stays in the history. */
    suspend fun incomingEdit(peer: Contact, gid: ByteArray, uuid: String, text: String) = repo.io {
        val (groupId, _) = memberContext(peer, gid) ?: return@io
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind IN (?, ?) AND sender_id = ?",
            arrayOf<Any>(groupId, uuid, MessageKind.TEXT.name, MessageKind.FILE.name, peer.id)
        ).use { if (it.moveToFirst()) with(repo) { it.toMessage() } else null } ?: return@io
        keepSignedBody(m)
        repo.applyIncomingEdit(m, text)
    }

    // ================================================================ For the chat UI

    /** Adds everyone's reactions and the delivery state of my messages to the group bubbles. */
    internal fun decorate(groupId: Long, messages: List<Message>): List<Message> {
        if (messages.isEmpty()) return messages
        val reactions = mutableMapOf<Long, MutableList<String>>()
        db.query(
            "SELECT r.message_id, r.emoji FROM group_reactions r JOIN messages m ON m.id = r.message_id WHERE m.contact_id = ?",
            arrayOf(groupId)
        ).use { c -> while (c.moveToNext()) reactions.getOrPut(c.getLong(0)) { mutableListOf() }.add(c.getString(1)) }
        val delivery = mutableMapOf<Long, Pair<Int, Int>>()
        db.query(
            """
            SELECT d.message_id, SUM(CASE WHEN d.state IN (?, ?) THEN 1 ELSE 0 END), COUNT(*)
            FROM group_deliveries d JOIN messages m ON m.id = d.message_id
            WHERE m.contact_id = ? GROUP BY d.message_id
            """.trimIndent(),
            arrayOf<Any>(MessageState.DELIVERED.name, MessageState.READ.name, groupId)
        ).use { c -> while (c.moveToNext()) delivery[c.getLong(0)] = c.getInt(1) to c.getInt(2) }
        val polls = pollViews(groupId, messages)
        return messages.map { m ->
            val all = reactions[m.id].orEmpty() + listOfNotNull(m.myReaction)
            val summary = all.groupingBy { it }.eachCount().entries
                .sortedByDescending { it.value }
                .joinToString("  ") { (e, n) -> if (n > 1) "$e $n" else e }
                .ifBlank { null }
            val (delivered, total) = delivery[m.id] ?: (0 to 0)
            val poll = polls[m.id]
            if (summary == null && total == 0 && poll == null) m
            else m.copy(groupReactions = summary, groupDelivered = delivered, groupTotal = total, poll = poll)
        }
    }

    /** Chat polls with the current members' votes (names as I see them; mine separately). */
    private fun pollViews(groupId: Long, messages: List<Message>): Map<Long, PollView> {
        val parsed = messages.mapNotNull { m -> if (m.kind == MessageKind.TEXT) Polls.parse(m.body)?.let { m.id to it } else null }.toMap()
        if (parsed.isEmpty()) return emptyMap()
        val me = myKey()
        val names = loadGroup(groupId)?.members.orEmpty().associate { b64(it.key) to it.name }
        val votes = mutableMapOf<Long, MutableList<Pair<ByteArray, List<Int>>>>()
        db.query(
            "SELECT v.message_id, v.voter_key, v.options FROM poll_votes v JOIN messages m ON m.id = v.message_id WHERE m.contact_id = ?",
            arrayOf(groupId)
        ).use { c ->
            while (c.moveToNext()) {
                val choices = c.getString(2).split(',').mapNotNull { it.toIntOrNull() }
                votes.getOrPut(c.getLong(0)) { mutableListOf() }.add(c.getBlob(1) to choices)
            }
        }
        return parsed.mapValues { (id, poll) ->
            // Only members still in the group (or me) count.
            val list = votes[id].orEmpty().filter { (k, ch) -> ch.isNotEmpty() && (k.contentEquals(me) || b64(k) in names) }
            val mine = list.firstOrNull { it.first.contentEquals(me) }?.second?.toSet().orEmpty()
            val voters = poll.options.indices.map { i ->
                list.filter { (k, ch) -> i in ch && !k.contentEquals(me) }.mapNotNull { names[b64(it.first)] }
            }
            PollView(poll, voters, mine, list.size)
        }
    }

    // ================================================================ Internals

    private class RosterEntry(
        val key: ByteArray, val onion: ByteArray, val name: String, val admin: Boolean, val joinedAt: Long, val signKey: ByteArray?,
    )

    private fun createGroupRow(name: String, gid: ByteArray): Long {
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", name)
            put("public_key", ByteArray(32).also(random::nextBytes))
            put("onion_key", ByteArray(32))
            put("mode", ConnectionMode.HIDDEN.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 1)
            put("status", ContactStatus.GROUP.name)
            put("created_at", System.currentTimeMillis())
        })
        db.insert("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("contact_id", id)
            put("gid", gid)
            put("epoch", 0L)
            put("state", GroupState.ACTIVE.name)
        })
        return id
    }

    private fun insertMember(
        groupId: Long, key: ByteArray, onion: ByteArray, name: String, admin: Boolean, joinedAt: Long, signKey: ByteArray? = null,
    ) {
        db.insert("group_members", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
            put("group_id", groupId)
            put("member_key", key)
            put("onion_key", onion)
            put("name", name)
            put("admin", if (admin) 1 else 0)
            put("joined_at", joinedAt)
            if (signKey != null) put("sign_key", signKey) else putNull("sign_key")
        })
    }

    /** A member's row: looked up with a query (see the note on SQLCipher and BLOBs in authorizePeer). */
    private fun memberRowId(groupId: Long, key: ByteArray): Long? =
        db.query("SELECT rowid FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, key))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun deleteMember(groupId: Long, key: ByteArray) {
        memberRowId(groupId, key)?.let { db.delete("group_members", "rowid = ?", arrayOf(it)) }
    }

    private fun bumpEpoch(groupId: Long) {
        db.execSQL("UPDATE chat_groups SET epoch = epoch + 1 WHERE contact_id = ?", arrayOf<Any>(groupId))
    }

    private fun setState(groupId: Long, state: GroupState) {
        db.update("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", state.name) },
            "contact_id = ?", arrayOf(groupId))
    }

    /** Group file being auto-downloaded, not yet visible (see [TuIoRepository.isAwaitingFile]). */
    suspend fun awaitingFile(gid: ByteArray, uuid: String): Boolean = repo.io {
        val groupId = groupIdByGid(gid) ?: return@io false
        repo.isAwaitingFile(groupId, uuid)
    }

    /** Local group chat with this network id (null = I am not part of it). */
    suspend fun chatIdOf(gid: ByteArray): Long? = repo.io { groupIdByGid(gid) }

    private fun groupIdByGid(gid: ByteArray): Long? =
        db.query("SELECT contact_id FROM chat_groups WHERE gid = ?", arrayOf(gid))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun gidOf(groupId: Long): ByteArray? =
        db.query("SELECT gid FROM chat_groups WHERE contact_id = ? AND state = ?", arrayOf<Any>(groupId, GroupState.ACTIVE.name))
            .use { if (it.moveToFirst()) it.getBlob(0) else null }

    /**
     * Every member (except me) needs a local contact to connect to: if they are not already one of
     * my contacts with the same key, a hidden contact is created (GROUP_PEER, Tor only).
     */
    private fun ensurePeers(groupId: Long) {
        val me = myKey()
        db.query("SELECT member_key, onion_key, name FROM group_members WHERE group_id = ?", arrayOf(groupId)).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getBlob(0), c.getBlob(1), c.getString(2))) }
        }.forEach { (key, onion, name) ->
            if (key.contentEquals(me)) return@forEach
            val existing = repo.findContactIdByKey(key)?.let(repo::loadContact)
            when {
                existing == null -> db.insert("contacts", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                    put("name", name)
                    put("public_key", key)
                    put("onion_key", onion)
                    put("mode", ConnectionMode.HIDDEN.name)
                    put("verification", VerificationMethod.NONE.name)
                    put("auto_accept", 1)
                    put("status", ContactStatus.GROUP_PEER.name)
                    put("created_at", System.currentTimeMillis())
                })
                existing.isGroupPeer && (!existing.onionKey.contentEquals(onion) || existing.name != name) ->
                    db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                        put("onion_key", onion)
                        put("name", name)
                    }, "id = ?", arrayOf(existing.id))
            }
        }
    }

    /** Local contacts of the group members (me excluded). */
    private fun peerIds(groupId: Long): List<Long> {
        val me = myKey()
        return db.query("SELECT member_key FROM group_members WHERE group_id = ?", arrayOf(groupId))
            .use { c -> buildList { while (c.moveToNext()) add(c.getBlob(0)) } }
            .filterNot { it.contentEquals(me) }
            .mapNotNull { repo.findContactIdByKey(it) }
    }

    private fun broadcastRoster(
        groupId: Long, extra: Collection<Long> = emptyList(), exclude: Set<Long> = emptySet(), removedKey: ByteArray? = null,
    ) {
        val g = loadGroup(groupId) ?: return
        ensurePeers(groupId)
        val payload = JSONObject()
            .put("g", b64(g.gid))
            .put("e", g.epoch)
            .put("n", g.name)
            .put("s", b64(myKey())) // my group identity (needed by whoever receives the list on the 1:1 channel)
            // Member I (admin) just removed: the others see "Ivan removed Bob", and don't confuse it
            // with someone leaving on their own. Older versions ignore the field.
            .apply { removedKey?.let { put("rm", b64(it)) } }
            .put("m", JSONArray().apply {
                g.members.forEach { m ->
                    put(JSONObject().put("k", b64(m.key)).put("o", b64(m.onionKey)).put("n", m.rosterName).put("a", m.admin).put("t", m.joinedAt)
                        .apply { m.signKey?.let { put("sk", b64(it)) } })
                }
            })
        ((peerIds(groupId) + extra).distinct() - exclude).forEach { enqueue(it, PeerProtocol.GROUP_ROSTER, payload) }
    }

    private fun enqueue(peerId: Long, type: Byte, payload: JSONObject) {
        db.insert("group_outbox", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("peer_id", peerId)
            put("type", type.toInt())
            put("payload", payload.toString())
            put("created_at", System.currentTimeMillis())
        })
    }

    /** Queued messages for whoever is no longer in the group: they will not be sent. */
    private fun dropQueuedForNonMembers(groupId: Long) {
        val peers = peerIds(groupId)
        val keep = if (peers.isEmpty()) "" else "AND peer_id NOT IN (${peers.joinToString(",")})"
        db.execSQL(
            "DELETE FROM group_deliveries WHERE state = ? $keep AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)",
            arrayOf<Any>(MessageState.QUEUED.name, groupId)
        )
        // Also others' messages I had to pass to them (tree, hub, delegation).
        db.execSQL(
            "DELETE FROM group_relays WHERE 1 = 1 $keep AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)",
            arrayOf<Any>(groupId)
        )
    }

    private fun dropAllQueued(groupId: Long) {
        db.execSQL(
            "DELETE FROM group_deliveries WHERE state = ? AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)",
            arrayOf<Any>(MessageState.QUEUED.name, groupId)
        )
        db.execSQL(
            "UPDATE messages SET state = ? WHERE contact_id = ? AND outgoing = 1 AND state = ?",
            arrayOf<Any>(MessageState.SENT.name, groupId, MessageState.QUEUED.name)
        )
    }

    /**
     * Hidden contacts of members who no longer share any active group with me (and to whom I
     * have nothing left to send): deleted, so they can no longer connect to me.
     */
    internal fun cleanupPeers() {
        db.execSQL(
            """
            DELETE FROM contacts WHERE status = ?
              AND NOT EXISTS (SELECT 1 FROM group_members gm JOIN chat_groups g ON g.contact_id = gm.group_id
                              WHERE g.state = ? AND gm.member_key = contacts.public_key)
              AND NOT EXISTS (SELECT 1 FROM group_outbox o WHERE o.peer_id = contacts.id)
            """.trimIndent(),
            arrayOf<Any>(ContactStatus.GROUP_PEER.name, GroupState.ACTIVE.name)
        )
    }

    suspend fun cleanup() = repo.io { cleanupPeers() }

    /**
     * State shown for one of my messages (as in other apps): ✓ sent as soon as it reaches
     * someone, ✓✓ delivered when it reaches everyone, blue ✓✓ when everyone has read it.
     */
    private fun recomputeState(messageId: Long) {
        val states = db.query("SELECT state FROM group_deliveries WHERE message_id = ?", arrayOf(messageId))
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        if (states.isEmpty()) return
        val state = when {
            states.all { it == MessageState.READ.name } -> MessageState.READ
            states.all { it == MessageState.DELIVERED.name || it == MessageState.READ.name } -> MessageState.DELIVERED
            states.any { it != MessageState.QUEUED.name } -> MessageState.SENT
            else -> MessageState.QUEUED
        }
        setMessageState(messageId, state)
    }

    private fun setMessageState(messageId: Long, state: MessageState) {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", state.name) },
            "id = ?", arrayOf(messageId))
    }

    private fun gid(j: JSONObject): ByteArray? = bytes(j, "g")?.takeIf { it.size == GID_LEN }

    private fun bytes(j: JSONObject, key: String): ByteArray? =
        j.optString(key).takeIf { it.isNotEmpty() }
            ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
            ?.takeIf { it.size == 32 }

    companion object {
        const val GID_LEN = 32
        /** Previous links cited by each message. */
        private const val PREV_COUNT = 2
        private const val MAX_PREV = 8
        /** Messages compared when two members connect (the last N of each group). */
        private const val SYNC_WINDOW = 100
        /** Group name/photo resent to the same member at most every 6 hours (the photo is heavy). */
        private const val INFO_RESEND_INTERVAL = 6 * 60 * 60_000L
        private const val MAX_IDS = 200
        /** Tree fan-out: the author sends to 4, each of them to 4 (20 people in 2 hops). */
        const val TREE_K = 4
        private const val MAX_TREE_K = 8
        /** Up to how many other members everyone is sent to directly (no tree needed). */
        private const val SMALL_GROUP = 4
        /** Safety net: the author sends directly to whoever is not reached after 3 minutes. */
        private const val FALLBACK_MS = 3 * 60_000L
        /** A member stays a "hub" for us for 20 minutes after the last announcement. */
        private const val HUB_TTL_MS = 20 * 60_000L
        /** Leader the message was sent to that does not confirm within 30 s: fall back. */
        private const val LEADER_ACK_GRACE_MS = 30_000L
        /** Member unreached for 10 minutes: also entrust them to other active members. */
        private const val DELEGATE_AFTER_MS = 10 * 60_000L
        /** Only messages from the last week are delegated. */
        private const val DELEGATE_MAX_AGE_MS = 7L * 24 * 60 * 60_000L
        /** Members to entrust each delivery to (redundancy: if one is offline there is the other). */
        private const val DELEGATE_HELPERS = 2
        /** Messages per delegation frame (the frame stays under 64 KB) and accepted per frame. */
        private const val DELEGATE_CHUNK = 30
        private const val MAX_DELEGATE_ITEMS = 60
        private const val ROLE_DIRECT = 0
        private const val ROLE_FALLBACK = 1
        private const val ROLE_TREE = 2
        private const val ROLE_HUB = 3

        /** Tolerance on phone clocks when deciding whether a member was already there. */
        private const val JOIN_TOLERANCE_MS = 10 * 60_000L
        const val MAX_NAME = 40
        /** Max pending group invites kept (protects against someone sending too many). */
        private const val MAX_INVITES = 50

    /** Max ids in a group read receipt. */
    private const val MAX_READ_IDS = 200

    /** Invite accepted but unanswered for this long: removed automatically. */
    private const val STALE_INVITE_MS = 7L * 24 * 60 * 60 * 1000

        fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

        /** Group id from a frame (field "g"), null if missing or invalid. */
        fun gidFrom(j: JSONObject): ByteArray? =
            j.optString("g").takeIf { it.isNotEmpty() }
                ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
                ?.takeIf { it.size == GID_LEN }
    }
}
