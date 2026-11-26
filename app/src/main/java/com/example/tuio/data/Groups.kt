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
 * Gruppi senza server.
 *
 * - Ogni messaggio del gruppo viene inviato da chi lo scrive direttamente a ciascun membro, sullo
 *   stesso canale Noise cifrato delle chat 1:1 (fan-out). Nessuna chiave di gruppo condivisa:
 *   niente da rubare e niente da revocare quando qualcuno esce.
 * - La lista dei membri (\"roster\") è decisa solo dagli amministratori e ha un numero di versione
 *   (epoch). Si accetta solo se arriva, sul canale autenticato da Noise, da un membro che è
 *   amministratore nella lista attuale; per chi entra, dal contatto che lo ha invitato.
 * - Tutto il traffico del gruppo usa l'identità Invisibile (solo Tor): i membri non vedono mai
 *   l'indirizzo IP degli altri e non possono collegare l'identità Veloce di nessuno.
 * - I membri che non sono miei contatti diventano contatti nascosti (status GROUP_PEER), usati solo
 *   per il gruppo: nessuna chat privata, spariscono quando non condividiamo più gruppi.
 *
 * Batteria: si riceve sul servizio onion già attivo (nessun polling); si trasmette solo quando
 * qualcuno scrive. Niente \"sta scrivendo\" e niente conferme di lettura nei gruppi.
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

    // ================================================================ Osservazione (UI)

    fun observeGroup(groupId: Long): Flow<GroupInfo?> =
        repo.changes.map { loadGroup(groupId) }.flowOn(Dispatchers.IO)

    fun observeInvites(): Flow<List<GroupInvite>> =
        repo.changes.map { purgeStaleInvites(); loadInvites() }.flowOn(Dispatchers.IO)

    /**
     * Inviti che non hanno più senso e resterebbero bloccati in cima alla lista:
     * - per gruppi in cui sono già dentro o da cui sono uscito io;
     * - accettati ma senza risposta da [STALE_INVITE_MS] (chi invitava l'ha annullato o non c'è più).
     * Niente BLOB nei parametri (SQLCipher li trasformerebbe in testo): solo sottoquery.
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

    /** Contatti che posso invitare in un gruppo (veri contatti, già collegati, non bloccati). */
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
     * Il mio contatto vero dietro un membro: lo stesso contatto (stessa chiave, se è un contatto
     * Invisibile) oppure quello collegato in group_links. null = non è tra i miei contatti.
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

    // ================================================================ Azioni dell'utente

    /**
     * Crea un gruppo di cui sono l'amministratore e invita i contatti scelti. Gli invitati entrano
     * quando accettano. Restituisce l'id della chat del gruppo.
     */
    suspend fun createGroup(name: String, contactIds: List<Long>): Long = repo.io {
        val clean = Sanitize.displayText(name, MAX_NAME).trim()
        require(clean.isNotBlank()) { "Nome mancante" }
        val now = System.currentTimeMillis()
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", clean)
            // Chiavi segnaposto: la chat del gruppo non si collega a nessuno (lo fanno i membri).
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

    /** Un amministratore invita altri contatti. Restituisce quanti inviti sono partiti. */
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
            // Avviso solo per me: "Hai invitato Pippo" (gli altri vedranno quando entra).
            repo.insertGroupEvent(groupId, GroupEvent.INVITED, null, c.name)
            room--
            sent++
        }
        return sent
    }

    /** Annulla un invito non ancora accettato. */
    suspend fun cancelInvite(groupId: Long, contactId: Long) = repo.io {
        db.delete("group_pending", "group_id = ? AND contact_id = ?", arrayOf(groupId, contactId))
        dropQueuedInvites(groupId, contactId)
        repo.notifyChanged()
    }

    /** Inviti non ancora partiti (a un contatto, o a tutti se [contactId] è null): non partono più. */
    private fun dropQueuedInvites(groupId: Long, contactId: Long?) {
        val gid = db.query("SELECT gid FROM chat_groups WHERE contact_id = ?", arrayOf(groupId))
            .use { if (it.moveToFirst()) it.getBlob(0) else null } ?: return
        // Il payload è il JSON salvato da enqueue: si cerca l'id del gruppo così come vi compare.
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

    /** Accetto un invito: mando a chi mi ha invitato la mia identità Invisibile per il gruppo. */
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

    /** Un amministratore rinomina il gruppo: il nuovo nome arriva a tutti. */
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

    /** Rende amministratore un membro (solo un amministratore può farlo). */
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

    /** Toglie un membro dal gruppo: anche lui riceve la nuova lista, così sa di essere uscito. */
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
     * Esco dal gruppo. Se sono l'unico amministratore, prima nomino il membro più anziano, così
     * il gruppo non resta senza nessuno che possa gestirlo. La chat resta in sola lettura.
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
            // Da admin pubblico la lista senza di me: gli altri la accettano (viene da un admin).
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
        // Eventuali inviti ricevuti per questo gruppo: sono uscito, non devono restare.
        db.execSQL("DELETE FROM group_invites WHERE gid IN (SELECT gid FROM chat_groups WHERE contact_id = ?)", arrayOf<Any>(groupId))
    }

    // ================================================================ Messaggi in uscita

    /**
     * Nuovo messaggio mio nel gruppo: una consegna in coda per ogni membro. Senza altri membri
     * (tutti usciti o inviti non ancora accettati) il messaggio resta solo qui.
     */
    internal fun fanOut(groupId: Long, messageId: Long) {
        chain(groupId, messageId)
        ensurePeers(groupId)
        val peers = peerIds(groupId)
        if (peers.isEmpty()) {
            setMessageState(messageId, MessageState.SENT)
            return
        }
        // Chi riceve subito: i nodi (in carica e in Wi-Fi) che lo diffondono a tutti; se non ce ne
        // sono, i primi rami dell'albero; in ogni caso chi è già collegato (costa poco). Gli altri
        // li raggiungono nodi e rami: l'autore li contatta lui solo come rete di sicurezza, dopo
        // [FALLBACK_MS], se nessuno gli ha confermato che ce l'hanno.
        val roles = mutableMapOf<Long, Int>()
        if (iAmHub() || peers.size <= SMALL_GROUP) {
            peers.forEach { roles[it] = ROLE_DIRECT } // gruppo piccolo, o sono io il nodo: a tutti subito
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

    // ---------------------------------------------------------------- Nodi e albero

    /** Il mio telefono fa da nodo adesso? (impostato dal gestore delle connessioni). */
    @Volatile var iAmHub: () -> Boolean = { false }

    /** Membri con un collegamento già aperto (impostato dal gestore delle connessioni). */
    @Volatile var connectedPeers: () -> Set<Long> = { emptySet() }

    /** Membri che hanno detto di fare da nodo, fino a quando (solo in memoria). */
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
     * Ordine dell'albero per un messaggio: i membri (autore escluso) mescolati in modo diverso per
     * ogni messaggio ma uguale su tutti i telefoni (hash di id messaggio + chiave). I primi
     * [TREE_K] li raggiunge l'autore; il ramo i passa il messaggio ai membri in posizione
     * TREE_K + i*TREE_K ... (con 20 persone bastano 2 passaggi).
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
     * Messaggio appena ricevuto: a chi lo passo io. Da nodo a tutti; da ramo dell'albero (l'ho
     * ricevuto dall'autore con "tr") ai miei membri nell'albero. Nessun doppione: chi ce l'ha già
     * lo scarta, e per chi conferma lo dico all'autore.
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

    /** Messaggi di altri membri che devo passare a questo membro. */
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
     * Il membro [peer] conferma un messaggio che gli ho passato io: lo dico all'autore (così lui non
     * deve mandarglielo di nuovo). Solo per i messaggi che gli avevo passato davvero.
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
        // Ha ricevuto solo l'annuncio di un file che sta ancora scaricando: per l'autore non è
        // "consegnato" (lo conferma lui stesso all'autore quando il file è completo).
        if (!notifyAuthor) return@io
        val authorId = row.second ?: return@io
        enqueue(authorId, PeerProtocol.GROUP_SEEN, JSONObject().put("g", b64(gid)).put("id", uuid).put("k", JSONArray(listOf(b64(peer.publicKey)))))
        repo.requestWork()
    }

    /** Un membro mi dice chi ha ricevuto un mio messaggio (passato da lui): niente rete di sicurezza per loro. */
    suspend fun onSeen(link: Contact, j: JSONObject) = repo.io {
        val gid = gid(j) ?: return@io
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return@io
        if (memberRow(groupId, link.publicKey) == null) return@io
        val uuid = j.optString("id").takeIf(Sanitize::isValidId) ?: return@io
        val messageId = db.query("SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1", arrayOf<Any>(groupId, uuid))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        // Ci si fida solo di chi ho scelto io per QUESTO messaggio: un ramo dell'albero o un nodo
        // (per i membri affidati a lui, la rete di sicurezza in attesa) oppure un membro a cui ho
        // delegato la consegna a qualcuno (solo per quel qualcuno). Altrimenti un membro qualsiasi
        // potrebbe dirmi "l'hanno ricevuto tutti" e farmi smettere di mandarlo agli altri.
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
            // Consegna delegata a chi me lo sta dicendo (vedi delegateStalled).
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
     * Conferme di lettura nel gruppo (come nelle altre app: ✓✓ blu quando l'hanno letto tutti).
     * Ho aperto la chat del gruppo: a ciascun autore dei messaggi nuovi dico quali ho letto, sul
     * collegamento diretto con lui (cifrato, via Tor). Solo autori ancora membri e non bloccati.
     * Va chiamata PRIMA di segnare i messaggi come visti (usa seen = 0).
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

    /** Un membro ha letto questi miei messaggi del gruppo. */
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
            // Letto implica ricevuto: niente più invii (né rete di sicurezza) verso di lui.
            db.execSQL(
                "UPDATE group_deliveries SET state = ?, read_at = COALESCE(read_at, ?), delivered_at = COALESCE(delivered_at, ?) " +
                    "WHERE message_id = ? AND peer_id = ?",
                arrayOf<Any>(MessageState.READ.name, now, now, messageId, peer.id),
            )
            recomputeState(messageId)
            // Mio messaggio a tempo: la mia copia comincia a sparire dalla prima lettura.
            repo.startSenderTimers("id = ?", arrayOf(messageId), now)
        }
        if (messageIds.isNotEmpty()) repo.notifyChanged()
    }

    internal fun isActiveGroup(contactId: Long): Boolean =
        db.query("SELECT 1 FROM chat_groups WHERE contact_id = ? AND state = ?", arrayOf<Any>(contactId, GroupState.ACTIVE.name))
            .use { it.moveToFirst() }

    internal fun isGroup(contactId: Long): Boolean =
        db.query("SELECT 1 FROM chat_groups WHERE contact_id = ?", arrayOf(contactId)).use { it.moveToFirst() }

    /** La mia reazione a un messaggio del gruppo: va a tutti i membri. */
    internal fun broadcastReaction(m: Message, emoji: String?) {
        val gid = gidOf(m.contactId) ?: return
        val payload = JSONObject().put("id", m.uuid).put("e", emoji.orEmpty()).put("g", b64(gid))
        ensurePeers(m.contactId)
        peerIds(m.contactId).forEach { enqueue(it, PeerProtocol.REACTION, payload) }
    }

    /** Ho modificato un mio messaggio del gruppo: la modifica va a chi l'aveva già ricevuto. */
    internal fun broadcastEdit(m: Message, text: String) {
        val gid = gidOf(m.contactId) ?: return
        val payload = JSONObject().put("id", m.uuid).put("body", text).put("g", b64(gid))
        db.query(
            "SELECT peer_id FROM group_deliveries WHERE message_id = ? AND state != ?",
            arrayOf<Any>(m.id, MessageState.QUEUED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            .forEach { enqueue(it, PeerProtocol.EDIT, payload) }
    }

    /**
     * Ho eliminato "per tutti" un mio messaggio del gruppo: lo dico a tutti i membri (anche a chi
     * non l'ha ancora ricevuto, così non gli comparirà più tardi da un altro membro).
     */
    internal fun broadcastDelete(groupId: Long, uuid: String) {
        val gid = gidOf(groupId) ?: return
        val payload = JSONObject().put("id", uuid).put("g", b64(gid))
        ensurePeers(groupId)
        peerIds(groupId).forEach { enqueue(it, PeerProtocol.DELETE, payload) }
    }

    /** Un membro ha eliminato "per tutti" un SUO messaggio: solo l'autore può farlo. */
    suspend fun incomingDelete(peer: Contact, gid: ByteArray, uuid: String) = repo.io {
        val (groupId, name) = memberContext(peer, gid) ?: return@io
        if (!Sanitize.isValidId(uuid)) return@io
        repo.removeDeletedByAuthor(groupId, uuid, "outgoing = 0 AND sender_id = ?", arrayOf(peer.id), actor = name, pendingSender = peer.id)
    }

    /** Messaggio di controllo per un contatto (anche 1:1): parte al prossimo collegamento con lui. */
    internal fun enqueueControl(peerId: Long, type: Byte, payload: JSONObject) = enqueue(peerId, type, payload)

    /** Ho fissato (o tolto) un messaggio in cima al gruppo: lo vedono tutti. */
    internal fun broadcastPin(groupId: Long, uuid: String?) {
        val gid = gidOf(groupId) ?: return
        val payload = JSONObject().put("g", b64(gid)).put("id", uuid.orEmpty())
        ensurePeers(groupId)
        peerIds(groupId).forEach { enqueue(it, PeerProtocol.PIN, payload) }
    }

    /** Un membro ha fissato (o tolto) un messaggio in cima al gruppo. */
    suspend fun onPin(peer: Contact, j: JSONObject) = repo.io {
        val (groupId, _) = gid(j)?.let { memberContext(peer, it) } ?: return@io
        val uuid = j.optString("id").takeIf { it.isNotEmpty() }
        if (uuid != null && (!Sanitize.isValidId(uuid) || !repo.messageExists(groupId, uuid))) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("pinned_msg", uuid) }, "id = ?", arrayOf(groupId))
        repo.notifyChanged()
    }

    // ---------------------------------------------------------------- Nome e foto del gruppo

    /** Un admin ha cambiato (o tolto) la foto del gruppo sul suo telefono: arriva a tutti. */
    suspend fun photoChanged(groupId: Long) = repo.io {
        if (loadGroup(groupId)?.iAmAdmin != true) return@io
        setInfoTs(groupId, "photo_ts", System.currentTimeMillis())
        val removed = repo.loadContact(groupId)?.avatarKey == null
        repo.insertGroupEvent(groupId, if (removed) GroupEvent.PHOTO_REMOVED else GroupEvent.PHOTO, null)
        repo.notifyChanged()
        broadcastInfo(groupId, name = false, photo = true)
        repo.requestWork()
    }

    /** Nome e/o foto attuali, con la loro ora di modifica, a tutti i membri (o solo a [only]). */
    private fun broadcastInfo(groupId: Long, name: Boolean, photo: Boolean, only: Collection<Long>? = null) {
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return
        val payload = JSONObject().put("g", b64(g.gid))
        if (name) payload.put("n", g.name).put("nt", infoTs(groupId, "name_ts"))
        if (photo) {
            val pt = infoTs(groupId, "photo_ts")
            // Mai impostata da un admin (ts = 0): la foto locale resta mia e non si manda.
            if (pt > 0) payload.put("p", repo.groupPhotoJpeg(groupId)?.let(::b64).orEmpty()).put("pt", pt)
        }
        if (!payload.has("n") && !payload.has("p")) return
        ensurePeers(groupId)
        (only ?: peerIds(groupId)).forEach { enqueue(it, PeerProtocol.GROUP_INFO, payload) }
    }

    /** Nome/foto da un admin: si applicano solo se più recenti di quelli che ho. */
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
                // Il primo nome ricevuto entrando nel gruppo non è un cambio: niente avviso.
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
                    // Avviso solo per un cambio vero (non per la foto ricevuta entrando nel gruppo).
                    if (infoTs(groupId, "photo_ts") > 0 || !joinedRecently(groupId)) {
                        repo.insertGroupEvent(groupId, if (p.isEmpty()) GroupEvent.PHOTO_REMOVED else GroupEvent.PHOTO, peerName)
                    }
                    setInfoTs(groupId, "photo_ts", pt)
                }
            }
        }
        repo.notifyChanged()
    }

    /** Sono entrato da poco: nome e foto che arrivano adesso sono quelli attuali, non un cambio. */
    private fun joinedRecently(groupId: Long): Boolean =
        db.query("SELECT joined_at FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, myKey()))
            .use { it.moveToFirst() && System.currentTimeMillis() - it.getLong(0) < JOIN_TOLERANCE_MS }

    private fun infoTs(groupId: Long, column: String): Long =
        db.query("SELECT $column FROM chat_groups WHERE contact_id = ?", arrayOf(groupId)).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun setInfoTs(groupId: Long, column: String, ts: Long) {
        db.update("chat_groups", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put(column, ts) }, "contact_id = ?", arrayOf(groupId))
    }

    // ---------------------------------------------------------------- Visualizza una volta

    /** Ho aperto un "visualizza una volta" del gruppo: lo dico solo a chi l'ha inviato. */
    internal fun viewOnceOpenedSignal(m: Message, payload: JSONObject) {
        val gid = gidOf(m.contactId) ?: return
        val author = m.senderId ?: return
        enqueue(author, PeerProtocol.VIEW_ONCE_OPENED, payload.put("g", b64(gid)))
    }

    /**
     * Un membro ha aperto il mio "visualizza una volta" (conta anche come letto). Quando l'hanno
     * aperto tutti, la mia copia cifrata non serve più: la bolla resta come "visualizzata".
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

    // ---------------------------------------------------------------- Sondaggi

    /** Il mio voto a un sondaggio ([choices] vuoto = tolgo il voto): va a tutti i membri. */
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

    /** Voto di un membro (arriva direttamente da lui, sul collegamento cifrato). */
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

    // ---------------------------------------------------------------- Info messaggio

    /**
     * Per un mio messaggio del gruppo: ogni membro con lo stato (in coda, inviato, consegnato, letto)
     * e quando l'ha ricevuto / letto (null = non ancora, o versione che non lo diceva).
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

    // ================================================================ Rete: in uscita

    /** [tree] = il destinatario è un ramo dell'albero: passerà il messaggio ai suoi membri. */
    class Delivery(val message: Message, val gid: ByteArray, val tree: Boolean)

    /** Messaggi del gruppo ancora da consegnare a questo membro. */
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
        db.update("group_deliveries", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.SENT.name) },
            "message_id = ? AND peer_id = ? AND state = ?", arrayOf<Any>(messageId, peerId, MessageState.QUEUED.name))
        // Prima volta che il messaggio parte verso qualcuno (per "Info" e per i tempi di ripiego).
        db.execSQL("UPDATE messages SET sent_at = COALESCE(sent_at, ?) WHERE id = ?", arrayOf<Any>(System.currentTimeMillis(), messageId))
        recomputeState(messageId)
        repo.notifyChanged()
    }

    /**
     * La sessione con questo membro si è chiusa: le consegne scritte ma mai confermate tornano in
     * coda (il membro scarta i doppioni). Vedi [TuIoRepository.requeueUnconfirmed].
     * [peerId] null = tutti i membri (all'avvio del processo, quando nessuna sessione è aperta).
     */
    suspend fun requeueUnconfirmed(peerId: Long?) = repo.io {
        val where = if (peerId != null) "peer_id = ? AND state = ?" else "state = ?"
        val args: Array<Any> = if (peerId != null) arrayOf(peerId, MessageState.SENT.name) else arrayOf(MessageState.SENT.name)
        // Anche i messaggi di altri che gli stavo passando io: prima restavano "inviati" per sempre
        // se il collegamento cadeva prima della conferma, e lui non li riceveva più da me.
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

    /** Il membro conferma di aver ricevuto un mio messaggio del gruppo. */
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

    /** Messaggio da passare a un membro che non può vederlo (entrato dopo): non si riprova. */
    suspend fun dropRelay(messageId: Long, peerId: Long) = repo.io {
        db.delete("group_relays", "message_id = ? AND peer_id = ?", arrayOf(messageId, peerId))
    }

    // ---------------------------------------------------------------- Diffusione affidabile
    //
    // In un gruppo grande chi scrive manda il messaggio subito solo ad alcuni "capofila" (i nodi in
    // carica e in Wi-Fi, oppure i primi rami dell'albero), che lo passano agli altri; a chi resta
    // l'autore lo manda lui solo come rete di sicurezza, dopo [FALLBACK_MS]. Qui:
    // - un capofila irraggiungibile o muto fa partire SUBITO la rete di sicurezza per i membri che
    //   gli erano affidati (prima si aspettavano comunque 3 minuti);
    // - chi non riesco a raggiungere per molto tempo lo affido anche a membri attivi che il
    //   messaggio ce l'hanno già ("delega"): lo consegnano loro appena torna, anche se io nel
    //   frattempo sono offline.

    private class Leader(val peerId: Long, val role: Int, val state: String)

    private fun leadersOf(messageId: Long): List<Leader> =
        db.query(
            "SELECT peer_id, role, state FROM group_deliveries WHERE message_id = ? AND role IN ($ROLE_TREE, $ROLE_HUB)",
            arrayOf(messageId)
        ).use { c -> buildList { while (c.moveToNext()) add(Leader(c.getLong(0), c.getInt(1), c.getString(2))) } }

    private fun confirmed(state: String) = state == MessageState.DELIVERED.name || state == MessageState.READ.name

    /**
     * Il capofila [leaderId] non ce la fa per questo messaggio: a chi tocca adesso la rete di
     * sicurezza. null = a tutti (nessun nodo l'ha confermato), lista = i membri del suo ramo.
     */
    private fun orphansOf(messageId: Long, groupId: Long, uuid: String, leaderId: Long, role: Int): List<Long>? {
        val leaders = leadersOf(messageId)
        return if (role == ROLE_HUB) {
            // Un altro nodo l'ha già ricevuto: ci pensa lui a tutti.
            if (leaders.any { it.role == ROLE_HUB && it.peerId != leaderId && confirmed(it.state) }) emptyList() else null
        } else {
            val order = treeOrder(groupId, uuid, myKey())
            val i = order.take(TREE_K).indexOfFirst { repo.findContactIdByKey(it) == leaderId }
            if (i < 0) emptyList() else order.drop(TREE_K + i * TREE_K).take(TREE_K).mapNotNull { repo.findContactIdByKey(it) }
        }
    }

    /** Anticipa la rete di sicurezza ([peers] null = tutti i membri ancora in attesa). */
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
     * Non riesco a collegarmi a questo membro (tentativo fallito o in attesa tra un tentativo e
     * l'altro): se era capofila di miei messaggi, la rete di sicurezza parte subito per i membri
     * che gli avevo affidato, e smette di contare come nodo. Restituisce quante consegne ha anticipato.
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
     * Capofila a cui il messaggio è partito ma che non l'ha confermato entro [LEADER_ACK_GRACE_MS]
     * (collegamento morto a metà): rete di sicurezza subito per i membri affidati a lui.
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
     * Delega: miei messaggi che da [DELEGATE_AFTER_MS] non riesco a consegnare a qualcuno (è
     * offline, irraggiungibile). Chiedo a 1-2 membri che li hanno già ricevuti (prima i nodi, poi
     * chi è collegato, poi chi è stato visto più di recente) di consegnarglieli loro: così arrivano
     * appena torna, anche se io nel frattempo sono offline. Io continuo comunque a provarci; il
     * primo che arriva vince, gli altri sono doppioni scartati. Solo messaggi firmati (catena).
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
        // aiutante -> gruppo -> messaggio -> chiavi dei membri da raggiungere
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
            // Nessuno ce l'ha ancora (o sono tutti bloccati): si riprova al prossimo giro.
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
     * Un membro (l'autore) mi chiede di consegnare dei SUOI messaggi del gruppo ad altri membri che
     * lui non riesce a raggiungere. Li metto tra quelli da passare: parto appena li trovo online.
     * Controlli: solo messaggi scritti da chi me lo chiede, firmati (li ritrasmetto come li ha
     * scritti lui), solo verso membri del gruppo; chi è entrato dopo non li riceve (frameFor).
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

    // ---------------------------------------------------------------- Recupero periodico

    /** Ultimo confronto dei messaggi (GROUP_HAVE) con un membro, per gruppo (solo in memoria). */
    private val lastSyncAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val lastSyncTry = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val syncCursor = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /**
     * Gruppi in cui da [olderThan] non mi sono confrontato con nessun membro: per ciascuno UN membro
     * con cui riprovare, a rotazione tra i visti più di recente (se uno non c'è, la volta dopo si
     * prova il successivo). Collegandoci ci scambiamo i messaggi mancanti in entrambi i sensi: io
     * recupero i suoi, lui i miei, anche quelli che l'autore non riusciva a fargli arrivare.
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

    /** Messaggi di controllo (inviti, liste membri, uscite, reazioni, modifiche) per questo contatto. */
    suspend fun outbox(peerId: Long): List<OutboxItem> = repo.io {
        db.query("SELECT id, type, payload FROM group_outbox WHERE peer_id = ? ORDER BY id LIMIT 200", arrayOf(peerId))
            .use { c -> buildList { while (c.moveToNext()) add(OutboxItem(c.getLong(0), c.getInt(1).toByte(), c.getString(2))) } }
    }

    suspend fun outboxSent(id: Long) = repo.io {
        db.delete("group_outbox", "id = ?", arrayOf(id))
    }

    /** File del gruppo da chiedere a questo membro (download richiesto, non ancora arrivato). */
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

    /** Un mio file del gruppo, chiesto da un membro a cui era destinato. */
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

    // ================================================================ Rete: in arrivo

    /** Invito ricevuto da un mio contatto. Restituisce l'invito (per la notifica) o null. */
    suspend fun onInvite(from: Contact, j: JSONObject): GroupInvite? = repo.io {
        if (!from.canJoinGroups) return@io null
        val gid = gid(j) ?: return@io null
        // Ci sono già, oppure ne sono uscito io: niente invito (anche vecchi inviti rimasti in coda
        // a chi l'aveva mandato). Per rientrare in un gruppo abbandonato si elimina prima la sua chat.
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

    /** Un invitato ha accettato: entra nel gruppo e tutti ricevono la nuova lista. */
    suspend fun onJoin(from: Contact, j: JSONObject) = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid) ?: return@io
        val g = loadGroup(groupId)?.takeIf { it.iAmAdmin } ?: return@io
        if (g.pending.none { it.id == from.id }) return@io // mai invitato (o invito annullato)
        val key = bytes(j, "k") ?: return@io
        val onion = bytes(j, "o") ?: return@io
        if (key.contentEquals(myKey())) return@io
        db.delete("group_pending", "group_id = ? AND contact_id = ?", arrayOf(groupId, from.id))
        // Ha accettato sul canale 1:1: so con certezza che questa identità di gruppo è il mio contatto.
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
        // Il nuovo membro non conosce ancora le nostre chiavi di gruppo: la prima lista gli arriva
        // sul canale 1:1 con chi l'ha invitato (lo stesso su cui ha accettato).
        val joinerPeer = repo.findContactIdByKey(key)
        broadcastRoster(groupId, extra = listOf(from.id), exclude = setOfNotNull(joinerPeer) - from.id)
        // Nome e foto attuali del gruppo al nuovo membro (sul collegamento del gruppo, dopo la lista).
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
     * Nuova lista dei membri. Accettata solo se:
     * - arriva da un amministratore della lista attuale ed è più recente, oppure
     * - è la prima, da chi mi ha invitato, dopo che ho accettato il suo invito.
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
        // Nome (nella mia rubrica, se c'è) dell'admin che mi ha mandato questa lista.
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
            // Il nome nella lista vale solo finché non ne arriva uno con la sua ora (GROUP_INFO): una
            // lista di un altro admin non ancora aggiornato non deve riportare indietro il nome.
            if (infoTs(groupId, "name_ts") == 0L) {
                db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("name", name) }, "id = ?", arrayOf(groupId))
            }
            // Chi è entrato o non c'è più rispetto alla lista precedente: avvisi nella chat (non
            // alla prima lista, quando entro io).
            if (g != null && g.isActive) {
                roster.filter { r -> g.members.none { it.key.contentEquals(r.key) } && !r.key.contentEquals(me) }
                    .forEach { r -> repo.insertGroupEvent(groupId, GroupEvent.JOINED, knownContact(r.key, null)?.name ?: r.name) }
                // Chi non c'è più: "rimosso da Ivan" solo se l'admin che manda la lista lo dichiara.
                val removedByAdmin = bytes(j, "rm")
                g.members.filter { m -> !m.isMe && roster.none { it.key.contentEquals(m.key) } }
                    .forEach { m ->
                        val by = sendingAdmin?.takeIf { removedByAdmin?.contentEquals(m.key) == true } ?: "?"
                        repo.insertGroupEvent(groupId, GroupEvent.REMOVED, by, m.name)
                    }
                // Nuovi amministratori (nominati da un admin, o al posto dell'ultimo admin uscito).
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
            // Gruppi creati prima della catena: la mia chiave di firma non è ancora nella lista. La
            // mando agli admin (sul canale autenticato), che la aggiungono e ripubblicano la lista.
            val mySk = identity.groupSigningPublicKey()
            if (roster.none { it.key.contentEquals(me) && it.signKey.contentEquals(mySk) }) {
                val payload = JSONObject().put("g", b64(gid)).put("sk", b64(mySk))
                roster.filter { it.admin && !it.key.contentEquals(me) }
                    .mapNotNull { repo.findContactIdByKey(it.key) }
                    .forEach { enqueue(it, PeerProtocol.GROUP_KEY, payload) }
            }
            if (existingId == null) repo.unarchive(groupId)
        } else {
            // Un admin mi ha tolto dal gruppo: avviso in chat (oltre alla barra in basso).
            if (g != null && g.isActive) repo.insertGroupEvent(groupId, GroupEvent.REMOVED_YOU, sendingAdmin ?: "?")
            dropAllQueued(groupId)
            db.delete("group_pending", "group_id = ?", arrayOf(groupId))
        }
        // Chi mi ha invitato mi ha mandato la lista sul canale 1:1 indicando la sua identità di gruppo.
        if (invite != null && includesMe) {
            bytes(j, "s")?.takeIf { s -> !s.contentEquals(from.publicKey) && roster.any { it.key.contentEquals(s) } }
                ?.let { linkContact(it, from.id) }
        }
        invite?.let { db.delete("group_invites", "id = ?", arrayOf(it.id)) }
        cleanupPeers()
        repo.notifyChanged()
        repo.requestWork()
    }

    /** Un membro esce. Gli amministratori pubblicano la nuova lista; gli altri lo tolgono e basta. */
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

    /** Gruppo e nome del mittente, se è davvero un membro di un gruppo attivo. */
    private fun memberContext(peer: Contact, gid: ByteArray): Pair<Long, String>? {
        if (peer.blocked) return null
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return null
        val rosterName = db.query(
            "SELECT name FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, peer.publicKey)
        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        return groupId to (knownContact(peer.publicKey, peer)?.name ?: rosterName)
    }

    // ================================================================ Catena dei messaggi
    //
    // Ogni messaggio del gruppo ha: l'autore, un contatore (Lamport: uno in più del più alto che
    // l'autore aveva visto), l'ora, gli ultimi messaggi che l'autore aveva visto ("anelli" precedenti)
    // e la firma Ed25519 dell'autore su tutto questo e sul contenuto. Così:
    // - qualsiasi membro può ritrasmetterlo agli altri, ma nessuno può alterarlo o inventarne;
    // - tutti i telefoni lo mettono nello stesso punto della conversazione (ordine per contatore),
    //   anche se arriva tardi: il discorso ha lo stesso senso per tutti;
    // - se manca un anello della catena, lo si chiede a chi è collegato.

    /** Esito di un messaggio di gruppo appena salvato: chat, messaggio e anelli mancanti da chiedere. */
    class Incoming(val group: Contact, val message: Message, val missing: List<String>)

    private class Authored(
        val groupId: Long, val authorId: Long, val authorName: String, val lamport: Long?, val ts: Long,
        val meta: String?, val prev: List<String>, val authorKey: ByteArray,
        val expireMs: Long? = null, val viewOnce: Boolean = false,
        /** Didascalia del file così come firmata dall'autore (si ripulisce solo per salvarla). */
        val caption: String? = null,
        /** Foto/video a tempo inviati insieme (firmato): un solo timer per tutti. */
        val timedGroup: String? = null,
    )

    /** Firmo un mio messaggio appena scritto: contatore, anelli precedenti, firma. */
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

    /** Testo del gruppo in arrivo (dall'autore o ritrasmesso da un altro membro). null = duplicato o non valido. */
    suspend fun incomingText(link: Contact, gid: ByteArray, uuid: String, body: String, replyTo: String?, frame: JSONObject): Incoming? = repo.io {
        val a = authorize(link, gid, uuid, frame, MessageKind.TEXT, body, "", 0, null, replyTo) ?: return@io null
        store(a, uuid, replyTo) {
            put("kind", MessageKind.TEXT.name)
            put("body", body)
            put("state", MessageState.RECEIVED.name)
            putExpiry(a.expireMs)
        }?.also { planRelays(a.groupId, it.message.id, uuid, a.authorKey, a.authorId, link, frame) }
    }

    /** Annuncio di un file nel gruppo (il contenuto si chiede all'autore). */
    suspend fun incomingFileOffer(
        link: Contact, gid: ByteArray, uuid: String, rawName: String, rawMime: String, name: String, mime: String,
        size: Long, sha256: ByteArray, autoDownload: Boolean, replyTo: String?, frame: JSONObject,
    ): Incoming? = repo.io {
        val a = authorize(link, gid, uuid, frame, MessageKind.FILE, rawName, rawMime, size, sha256, replyTo) ?: return@io null
        // "Visualizza una volta" vale qualunque sia il tipo dedotto: non deve mai finire tra i file normali.
        val once = a.viewOnce
        store(a, uuid, replyTo) {
            put("kind", MessageKind.FILE.name)
            put("body", name.take(120))
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha256)
            // "Visualizza una volta": si scarica sempre (si apre una volta sola, dentro Kumo).
            put("state", (if (autoDownload || once) MessageState.REQUESTED else MessageState.OFFERED).name)
            // Scaricamento automatico: il messaggio compare (e si notifica) solo quando il file è arrivato.
            if (autoDownload || once) put("hidden", 1)
            putExpiry(a.expireMs)
            TuIoRepository.cleanCaption(a.caption)?.let { put("caption", it) }
            putTimedGroup(a.expireMs, a.timedGroup)
            if (once) put("view_once", 1)
        }?.also {
            planRelays(a.groupId, it.message.id, uuid, a.authorKey, a.authorId, link, frame)
            // Arrivato dopo che il primo del suo gruppo è stato visto: stessa scadenza degli altri.
            if (a.timedGroup != null) repo.shareGroupTimers()
        }
    }

    /**
     * Chi ha scritto il messaggio e se possiamo fidarci:
     * - chi ce lo consegna deve essere un membro del gruppo;
     * - l'autore deve essere un membro; se non è chi ce lo consegna (ritrasmesso), la firma è obbligatoria;
     * - una firma presente ma falsa scarta il messaggio.
     */
    private fun authorize(
        link: Contact, gid: ByteArray, uuid: String, j: JSONObject, kind: MessageKind,
        body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?,
    ): Authored? {
        if (link.blocked) return null
        val groupId = groupIdByGid(gid)?.takeIf(::isActiveGroup) ?: return null
        if (memberRow(groupId, link.publicKey) == null) return null
        // Già qui, oppure eliminato da me (a mano o a tempo): non torna indietro.
        if (repo.messageExists(groupId, uuid) || repo.isTombstoned(groupId, uuid)) return null
        val author = bytes(j, "a") ?: link.publicKey
        if (author.contentEquals(myKey())) return null
        val row = memberRow(groupId, author) ?: return null
        val authorContact = repo.findContactIdByKey(author)?.let(repo::loadContact) ?: return null
        if (authorContact.blocked) return null
        // L'autore l'aveva già eliminato "per tutti" prima che mi arrivasse (solo lui può farlo).
        if (repo.consumePendingDelete(groupId, uuid, authorContact.id)) return null
        val lamport = if (j.has("lc")) j.optLong("lc").takeIf { it > 0 } else null
        val ts = j.optLong("ts", 0)
        val prev = j.optJSONArray("p")?.let { arr ->
            (0 until minOf(arr.length(), MAX_PREV)).mapNotNull { arr.optString(it).takeIf(Sanitize::isValidId) }
        }.orEmpty()
        val sig = j.optString("s").takeIf { it.isNotEmpty() }?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
        val direct = author.contentEquals(link.publicKey)
        val signKey = row.second
        // Messaggio a tempo / "visualizza una volta": anche questi sono firmati (nessuno può toglierli).
        val expireMs = if (j.has("x")) j.optLong("x", 0).takeIf { it > 0 } else null
        val viewOnce = kind == MessageKind.FILE && j.optInt("v", 0) == 1
        // Didascalia (solo file): firmata così com'è; troppo lunga = non valida.
        val caption = j.optString("cap").takeIf { kind == MessageKind.FILE && it.isNotEmpty() }
        if (caption != null && caption.length > TuIoRepository.MAX_CAPTION_CHARS * 2) return null
        // Gruppo di foto/video a tempo: firmato; un id non valido = messaggio non valido.
        val timedGroup = j.optString("tg").takeIf { kind == MessageKind.FILE && expireMs != null && it.isNotEmpty() }
        if (timedGroup != null && validTimedGroup(timedGroup) == null) return null
        val verified = if (sig != null && signKey != null && lamport != null) {
            runCatching<Unit> {
                Ed25519Verify(signKey).verify(sig, signedBytes(gid, uuid, author, lamport, ts, prev, kind, body, mime, size, sha, replyTo, extras(expireMs, viewOnce, caption, timedGroup)))
            }.isSuccess
        } else false
        if (sig != null && signKey != null && !verified) return null // firma falsa: scartato
        if (!direct && !verified) return null // ritrasmesso senza firma verificabile: non ci si fida
        // Solo i messaggi con firma verificata si possono ritrasmettere ad altri (come li ha scritti l'autore).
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
        // Ora dell'autore (mai nel futuro), ma mai prima dei messaggi che lui aveva già visto (anelli
        // precedenti e messaggio a cui risponde): con un orologio indietro la risposta finirebbe sopra
        // la domanda. Così la chat, in ordine di ora, ha sempre senso.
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
     * Il messaggio così come l'ha firmato l'autore, per consegnarlo o ritrasmetterlo. null = non
     * ritrasmissibile. Con [toPeer]: solo se quel membro era già nel gruppo quando è stato scritto
     * (chi entra non riceve la cronologia di prima, come nelle altre app).
     */
    suspend fun frameFor(messageId: Long, toPeer: Contact? = null): Pair<Byte, JSONObject>? = repo.io { frameNow(messageId, toPeer) }

    /** Testo con le menzioni tradotte nei nomi scelti da me (anteprime, inoltri fuori dal gruppo). */
    internal fun plainMentions(groupId: Long, text: String): String {
        if ("@[k:" !in text) return text
        val names = loadGroup(groupId)?.members?.associate { Mentions.id(it.key) to it.name }.orEmpty()
        return Mentions.plain(text) { names[it] }
    }

    private fun frameNow(messageId: Long, toPeer: Contact?): Pair<Byte, JSONObject>? = run {
        if (toPeer != null && !visibleTo(messageId, toPeer)) return@run null
        buildFrame(messageId)
    }

    /** Il membro [peer] era nel gruppo quando il messaggio è stato scritto? */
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
            SELECT m.uuid, m.kind, m.body, m.file_mime, m.file_size, m.file_sha256, m.reply_to, m.g_meta, m.outgoing, g.gid
            FROM messages m JOIN chat_groups g ON g.contact_id = m.contact_id WHERE m.id = ?
            """.trimIndent(),
            arrayOf(messageId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val meta = if (c.isNull(7)) null else JSONObject(c.getString(7))
            // Messaggi di prima della catena: solo i miei, e solo direttamente (senza firma).
            if (meta == null && c.getLong(8) != 1L) return null
            val kind = MessageKind.valueOf(c.getString(1))
            val j = JSONObject().put("id", c.getString(0)).put("g", b64(c.getBlob(9)))
            if (!c.isNull(6)) j.put("r", c.getString(6))
            meta?.let { j.put("a", it.getString("a")).put("lc", it.getLong("lc")).put("ts", it.getLong("ts")).put("p", it.getJSONArray("p")).put("s", it.getString("s")) }
            // Campi firmati di un messaggio a tempo / "visualizza una volta": ritrasmessi tali e quali.
            meta?.let {
                if (it.has("x")) j.put("x", it.getLong("x")); if (it.optInt("v", 0) == 1) j.put("v", 1)
                it.optString("cap").takeIf { c -> c.isNotEmpty() }?.let { c -> j.put("cap", c) }
            it.optString("tg").takeIf { g -> g.isNotEmpty() }?.let { g -> j.put("tg", g) }
            }
            when (kind) {
                MessageKind.TEXT -> PeerProtocol.TEXT to j.put("body", c.getString(2))
                MessageKind.FILE -> {
                    val sha = if (c.isNull(5)) return null else c.getBlob(5)
                    PeerProtocol.FILE_OFFER to j
                        .put("name", meta?.optString("rn")?.takeIf { it.isNotEmpty() } ?: c.getString(2))
                        .put("mime", meta?.optString("rm")?.takeIf { it.isNotEmpty() } ?: (if (c.isNull(3)) "application/octet-stream" else c.getString(3)))
                        .put("size", c.getLong(4))
                        .put("sha", b64(sha))
                }
                MessageKind.EVENT -> null // avvisi locali: mai inviati
            }
        }
    }

    /**
     * All'apertura di un collegamento con un membro: per ogni gruppo in comune, gli ultimi messaggi
     * che ho. Lui fa lo stesso: ognuno manda all'altro quelli che gli mancano.
     */
    suspend fun haveFrames(peer: Contact): List<JSONObject> = repo.io {
        sharedGroups(peer).map { (groupId, gid) ->
            JSONObject().put("g", b64(gid)).put("ids", JSONArray(lastUuids(groupId, SYNC_WINDOW, relayableOnly = true)))
                .put("hub", iAmHub()) // faccio da nodo: chi scrive può mandare a me e io lo diffondo
                // Ora dell'ultimo nome/foto che ho ricevuto: se un admin ne ha di più recenti me li manda.
                .put("nt", infoTs(groupId, "name_ts")).put("pt", infoTs(groupId, "photo_ts"))
        }
    }

    /** Nome/foto già rimandati a un membro ("gruppo:membro" → quando): al massimo ogni 6 ore. */
    private val infoResent = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Da admin, al collegamento con un membro: se il suo nome/foto del gruppo sono più vecchi dei
     * miei (o non li ha mai ricevuti: versione precedente, o era offline quando sono cambiati), glieli
     * rimando. Prima nome e foto partivano solo al momento della modifica: chi li perdeva non li
     * riceveva più. Le versioni che non dicono l'ora ("pt" assente) li ricevono comunque.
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

    /** Risposta a GROUP_HAVE: i miei messaggi che a lui mancano e la lista di quelli che mancano a me. */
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

    /** Un membro ci chiede degli anelli mancanti: quelli che abbiamo (e possiamo ritrasmettere). */
    suspend fun onWant(peer: Contact, j: JSONObject): List<Long> = repo.io {
        val groupId = gid(j)?.let(::groupIdByGid)?.takeIf(::isActiveGroup) ?: return@io emptyList()
        if (peer.blocked || memberRow(groupId, peer.publicKey) == null) return@io emptyList()
        val wanted = ids(j).toSet()
        relayable(groupId, 1_000, since = joinedAt(groupId, peer)).filter { it.second in wanted }.map { it.first }.take(SYNC_WINDOW)
    }

    /** Richiesta di anelli mancanti da mandare a chi ci ha appena consegnato un messaggio. */
    fun wantFrame(group: Contact, missing: List<String>): JSONObject? {
        val gid = gidOf(group.id) ?: return null
        return missing.takeIf { it.isNotEmpty() }?.let { JSONObject().put("g", b64(gid)).put("ids", JSONArray(it.take(SYNC_WINDOW))) }
    }

    /** Membri (contatti locali) a cui ritrasmettere un messaggio, se sono collegati in questo momento. */
    suspend fun memberPeers(groupId: Long): Set<Long> = repo.io { peerIds(groupId).toSet() }

    /**
     * Con chi sincronizzarsi per recuperare i messaggi persi: i membri visti più di recente (basta
     * che uno sia online per avere tutto). [groupId] null = tutti i gruppi attivi.
     */
    suspend fun syncPeers(groupId: Long?, perGroup: Int): List<Long> = repo.io {
        val groups = groupId?.let { listOf(it) } ?: db.query("SELECT contact_id FROM chat_groups WHERE state = ?", arrayOf(GroupState.ACTIVE.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        groups.filter(::isActiveGroup).flatMap { gId ->
            peerIds(gId).mapNotNull(repo::loadContact).filter { !it.blocked }
                .sortedByDescending { it.lastSeen ?: 0L }.take(perGroup).map { it.id }
        }.distinct()
    }

    /** Un membro (gruppi creati prima della catena) mi manda la sua chiave di firma: da admin la aggiungo. */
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

    // ================================================================ "Aggiungiamoci ai contatti"
    //
    // Due membri di un gruppo che non sono contatti hanno già le chiavi l'uno dell'altro (dalla lista
    // del gruppo, firmata da un admin): basta che entrambi siano d'accordo per diventare contatti
    // (modalità Invisibile). Restano "non verificati" finché non confrontano il codice di sicurezza.

    fun observePeerRequests(): Flow<List<PeerRequest>> = repo.changes.map {
        db.query(
            """
            SELECT r.contact_id, c.name, r.group_name, r.created_at FROM peer_requests r JOIN contacts c ON c.id = r.contact_id
            WHERE r.outgoing = 0 AND c.blocked = 0 AND c.status = ? ORDER BY r.created_at DESC
            """.trimIndent(),
            arrayOf(ContactStatus.GROUP_PEER.name)
        ).use { c -> buildList { while (c.moveToNext()) add(PeerRequest(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))) } }
    }.flowOn(Dispatchers.IO)

    /** Chiedo a un membro (non ancora contatto) di aggiungerci ai contatti. */
    suspend fun requestContact(peerId: Long) = repo.io {
        val peer = repo.loadContact(peerId)?.takeIf { it.isGroupPeer && !it.blocked } ?: return@io
        val groupName = sharedGroupName(peer) ?: return@io
        if (hasRequest(peerId, outgoing = false)) {
            acceptNow(peerId) // ce l'aveva già chiesto lui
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

    /** Richiesta in arrivo. Se gliel'avevo chiesto anch'io, si diventa contatti subito. */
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
     * Ha accettato la mia richiesta (o mi scrive in privato dopo averla accettata: il suo "sì" può
     * arrivare dopo il primo messaggio). Restituisce true se ora siamo contatti.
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

    /** Da membro del gruppo a contatto vero (Invisibile, non verificato, messaggi da accettare). */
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

    /** Nome di un gruppo attivo in cui ci siamo entrambi (null = nessuno: niente richieste). */
    private fun sharedGroupName(peer: Contact): String? =
        sharedGroups(peer).firstOrNull()?.let { (groupId, _) -> repo.loadContact(groupId)?.name }

    /** Gruppi attivi in cui c'è anche questo contatto (con la sua chiave di gruppo). */
    private fun sharedGroups(peer: Contact): List<Pair<Long, ByteArray>> =
        db.query(
            """
            SELECT g.contact_id, g.gid FROM chat_groups g JOIN group_members m ON m.group_id = g.contact_id
            WHERE g.state = ? AND m.member_key = ?
            """.trimIndent(),
            arrayOf(GroupState.ACTIVE.name, peer.publicKey)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getBlob(1)) } }

    // ---------------------------------------------------------------- Interni della catena

    /** Nome nella lista e chiave di firma di un membro (null = non è nel gruppo). */
    private fun memberRow(groupId: Long, key: ByteArray): Pair<String, ByteArray?>? =
        db.query("SELECT name, sign_key FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, key))
            .use { if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) null else it.getBlob(1)) else null }

    private fun maxLamport(groupId: Long): Long =
        db.query("SELECT MAX(lamport) FROM messages WHERE contact_id = ?", arrayOf(groupId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }

    /** Ultimi messaggi del gruppo nell'ordine della catena (i più recenti per primi). */
    private fun lastUuids(groupId: Long, limit: Int, excluding: String? = null, relayableOnly: Boolean = false): List<String> =
        db.query(
            "SELECT uuid FROM messages WHERE contact_id = ? AND uuid != ? AND kind != 'EVENT' ${if (relayableOnly) "AND g_meta IS NOT NULL" else ""} " +
                "ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit",
            arrayOf<Any>(groupId, excluding.orEmpty())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /**
     * (id, uuid) degli ultimi messaggi che posso ritrasmettere (firmati dall'autore), solo quelli
     * scritti dopo [since] (l'ingresso nel gruppo di chi li riceve).
     */
    private fun relayable(groupId: Long, limit: Int, since: Long): List<Pair<Long, String>> =
        db.query(
            "SELECT id, uuid FROM messages WHERE contact_id = ? AND g_meta IS NOT NULL AND timestamp >= ? " +
                "ORDER BY COALESCE(lamport, 0) DESC, timestamp DESC LIMIT $limit",
            arrayOf<Any>(groupId, since - JOIN_TOLERANCE_MS)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }

    /** Quando questo membro è entrato nel gruppo (secondo la lista degli admin). */
    private fun joinedAt(groupId: Long, peer: Contact): Long =
        db.query("SELECT joined_at FROM group_members WHERE group_id = ? AND member_key = ?", arrayOf(groupId, peer.publicKey))
            .use { if (it.moveToFirst()) it.getLong(0) else Long.MAX_VALUE }

    private fun ids(j: JSONObject): List<String> = j.optJSONArray("ids")?.let { arr ->
        (0 until minOf(arr.length(), MAX_IDS)).mapNotNull { arr.optString(it).takeIf(Sanitize::isValidId) }
    }.orEmpty()

    private fun fileSha(messageId: Long): ByteArray? =
        db.query("SELECT file_sha256 FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }

    /** Ciò che l'autore firma: gruppo, id, autore, contatore, ora, anelli precedenti e contenuto. */
    private fun signedBytes(
        gid: ByteArray, uuid: String, author: ByteArray, lamport: Long, ts: Long, prev: List<String>,
        kind: MessageKind, body: String, mime: String, size: Long, sha: ByteArray?, replyTo: String?, extra: String = "",
    ): ByteArray = (listOf(
        "kumo-group-v1", b64(gid), uuid, b64(author), lamport.toString(), ts.toString(), prev.joinToString(","),
        kind.name, body, mime, size.toString(), sha?.let(::b64).orEmpty(), replyTo.orEmpty(),
    ) + listOfNotNull(extra.takeIf { it.isNotEmpty() })).joinToString("\u0000").toByteArray(Charsets.UTF_8)

    /**
     * Campi aggiunti nella 1.5 (messaggio a tempo, "visualizza una volta"), firmati solo se presenti:
     * i messaggi normali hanno la stessa firma di prima.
     */
    private fun extras(expireMs: Long?, viewOnce: Boolean, caption: String? = null, timedGroup: String? = null): String =
        // La didascalia (1.12) va per ultima: può contenere ";" e "=" senza ambiguità. Firmata solo se c'è.
        // Il gruppo di foto/video a tempo (1.13, un UUID) prima della didascalia, solo se c'è.
        listOfNotNull(expireMs?.let { "x=$it" }, "v=1".takeIf { viewOnce }, timedGroup?.let { "g=$it" }, caption?.let { "c=$it" }).joinToString(";")

    /**
     * Contenuto di un file del gruppo: solo se annunciato da QUESTO membro e richiesto da noi.
     * Restituisce lo slot e l'id della chat del gruppo (per la chiave del file nell'archivio).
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

    /** Reazione di un membro a un messaggio del gruppo ("" = tolta). */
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

    /** Un membro ha modificato un suo messaggio: il testo precedente resta nella cronologia. */
    suspend fun incomingEdit(peer: Contact, gid: ByteArray, uuid: String, text: String) = repo.io {
        val (groupId, _) = memberContext(peer, gid) ?: return@io
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = ? AND sender_id = ?",
            arrayOf<Any>(groupId, uuid, MessageKind.TEXT.name, peer.id)
        ).use { if (it.moveToFirst()) with(repo) { it.toMessage() } else null } ?: return@io
        if (m.body == text) return@io
        val now = System.currentTimeMillis()
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("body", text)
            put("edited_at", now)
            put("edit_history", repo.encodeHistory(m.editHistory + EditedVersion(m.body, now)))
        }, "id = ?", arrayOf(m.id))
        repo.notifyChanged()
    }

    // ================================================================ Per la UI della chat

    /** Aggiunge alle bolle del gruppo le reazioni di tutti e lo stato di consegna dei miei messaggi. */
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

    /** Sondaggi della chat con i voti dei membri attuali (nomi come li vedo io; il mio a parte). */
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
            // Contano solo i membri ancora nel gruppo (o io).
            val list = votes[id].orEmpty().filter { (k, ch) -> ch.isNotEmpty() && (k.contentEquals(me) || b64(k) in names) }
            val mine = list.firstOrNull { it.first.contentEquals(me) }?.second?.toSet().orEmpty()
            val voters = poll.options.indices.map { i ->
                list.filter { (k, ch) -> i in ch && !k.contentEquals(me) }.mapNotNull { names[b64(it.first)] }
            }
            PollView(poll, voters, mine, list.size)
        }
    }

    // ================================================================ Interni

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

    /** Riga di un membro: cercata con una query (vedi nota su SQLCipher e BLOB in authorizePeer). */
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

    /** File del gruppo in scaricamento automatico, non ancora visibile (vedi [TuIoRepository.isAwaitingFile]). */
    suspend fun awaitingFile(gid: ByteArray, uuid: String): Boolean = repo.io {
        val groupId = groupIdByGid(gid) ?: return@io false
        repo.isAwaitingFile(groupId, uuid)
    }

    /** Chat locale del gruppo con questo id di rete (null = non ne faccio parte). */
    suspend fun chatIdOf(gid: ByteArray): Long? = repo.io { groupIdByGid(gid) }

    private fun groupIdByGid(gid: ByteArray): Long? =
        db.query("SELECT contact_id FROM chat_groups WHERE gid = ?", arrayOf(gid))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun gidOf(groupId: Long): ByteArray? =
        db.query("SELECT gid FROM chat_groups WHERE contact_id = ? AND state = ?", arrayOf<Any>(groupId, GroupState.ACTIVE.name))
            .use { if (it.moveToFirst()) it.getBlob(0) else null }

    /**
     * Ogni membro (tranne me) deve avere un contatto locale per collegarsi a lui: se non è già un
     * mio contatto con la stessa chiave, si crea un contatto nascosto (GROUP_PEER, solo Tor).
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

    /** Contatti locali dei membri del gruppo (me escluso). */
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
            .put("s", b64(myKey())) // la mia identità di gruppo (serve a chi riceve la lista sul canale 1:1)
            // Membro appena tolto da me (admin): gli altri vedono "Ivan ha rimosso Pippo", non lo
            // confondono con chi esce da sé. Le versioni precedenti ignorano il campo.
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

    /** Messaggi in coda per chi non è più nel gruppo: non partono più. */
    private fun dropQueuedForNonMembers(groupId: Long) {
        val peers = peerIds(groupId)
        val keep = if (peers.isEmpty()) "" else "AND peer_id NOT IN (${peers.joinToString(",")})"
        db.execSQL(
            "DELETE FROM group_deliveries WHERE state = ? $keep AND message_id IN (SELECT id FROM messages WHERE contact_id = ?)",
            arrayOf<Any>(MessageState.QUEUED.name, groupId)
        )
        // Anche i messaggi di altri che dovevo passare loro (albero, nodo, delega).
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
     * Contatti nascosti dei membri che non condividono più alcun gruppo attivo con me (e a cui non
     * devo più inviare nulla): eliminati, così non possono più collegarsi a me.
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
     * Stato mostrato per un mio messaggio (come nelle altre app): ✓ inviato appena arriva a
     * qualcuno, ✓✓ consegnato quando arriva a tutti, ✓✓ blu quando l'hanno letto tutti.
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
        /** Anelli precedenti citati da ogni messaggio. */
        private const val PREV_COUNT = 2
        private const val MAX_PREV = 8
        /** Messaggi confrontati quando due membri si collegano (gli ultimi N di ogni gruppo). */
        private const val SYNC_WINDOW = 100
        /** Nome/foto del gruppo rimandati allo stesso membro al massimo ogni 6 ore (la foto pesa). */
        private const val INFO_RESEND_INTERVAL = 6 * 60 * 60_000L
        private const val MAX_IDS = 200
        /** Ramificazione dell'albero: l'autore manda a 4, ognuno a 4 (20 persone in 2 passaggi). */
        const val TREE_K = 4
        private const val MAX_TREE_K = 8
        /** Fino a quanti altri membri si manda a tutti direttamente (l'albero non serve). */
        private const val SMALL_GROUP = 4
        /** Rete di sicurezza: l'autore manda lui a chi non risulta raggiunto dopo 3 minuti. */
        private const val FALLBACK_MS = 3 * 60_000L
        /** Un membro resta "nodo" per noi per 20 minuti dall'ultimo annuncio. */
        private const val HUB_TTL_MS = 20 * 60_000L
        /** Capofila a cui il messaggio è partito ma che non lo conferma entro 30 s: si ripiega. */
        private const val LEADER_ACK_GRACE_MS = 30_000L
        /** Membro non raggiunto da 10 minuti: lo affido anche ad altri membri attivi. */
        private const val DELEGATE_AFTER_MS = 10 * 60_000L
        /** Si delegano solo messaggi dell'ultima settimana. */
        private const val DELEGATE_MAX_AGE_MS = 7L * 24 * 60 * 60_000L
        /** Membri a cui affidare ciascuna consegna (ridondanza: se uno è offline c'è l'altro). */
        private const val DELEGATE_HELPERS = 2
        /** Messaggi per frame di delega (il frame resta sotto i 64 KB) e accettati per frame. */
        private const val DELEGATE_CHUNK = 30
        private const val MAX_DELEGATE_ITEMS = 60
        private const val ROLE_DIRECT = 0
        private const val ROLE_FALLBACK = 1
        private const val ROLE_TREE = 2
        private const val ROLE_HUB = 3

        /** Tolleranza sugli orologi dei telefoni nel decidere se un membro c'era già. */
        private const val JOIN_TOLERANCE_MS = 10 * 60_000L
        const val MAX_NAME = 40
        /** Inviti ai gruppi in sospeso conservati al massimo (protegge da chi ne manda troppi). */
        private const val MAX_INVITES = 50

    /** Massimo di id in una conferma di lettura del gruppo. */
    private const val MAX_READ_IDS = 200

    /** Invito accettato senza risposta per tutto questo tempo: si toglie da solo. */
    private const val STALE_INVITE_MS = 7L * 24 * 60 * 60 * 1000

        fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

        /** Id del gruppo da un frame (campo "g"), null se assente o non valido. */
        fun gidFrom(j: JSONObject): ByteArray? =
            j.optString("g").takeIf { it.isNotEmpty() }
                ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
                ?.takeIf { it.size == GID_LEN }
    }
}
