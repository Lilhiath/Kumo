package com.example.tuio.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.example.tuio.crypto.IdentityManager
import com.example.tuio.invite.Invite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Unico punto di accesso ai dati: contatti, messaggi, inviti, allegati. Tutto cifrato a riposo. */
class TuIoRepository(
    private val database: SecureDatabase,
    private val identity: IdentityManager,
    private val attachments: AttachmentStore,
) {
    /** Incrementato ad ogni scrittura: i Flow osservati dalla UI si aggiornano. */
    internal val changes = MutableStateFlow(0L)
    internal val db get() = database.db
    private val random = SecureRandom()

    /** Gruppi (vedi [GroupManager]). */
    val groups: GroupManager by lazy { GroupManager(this, identity) }

    /** Segnala al gestore delle connessioni che c'è qualcosa da inviare. */
    private val _workSignal = Channel<Unit>(Channel.CONFLATED)
    val workSignal: ReceiveChannel<Unit> get() = _workSignal

    fun requestWork() {
        _workSignal.trySend(Unit)
    }

    /** Contatti per cui l'utente ha appena fatto qualcosa: ci si collega subito (vedi [takeUrgent]). */
    private val urgent: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Come [requestWork], ma il collegamento a [contactId] parte subito anche dopo tentativi falliti. */
    fun requestWork(contactId: Long?) {
        contactId?.let(urgent::add)
        requestWork()
    }

    /** Contatti urgenti (e svuota l'elenco). */
    fun takeUrgent(): List<Long> = urgent.toList().also { urgent.removeAll(it.toSet()) }

    // ================================================================ Osservazione (UI)

    /** Chat dell'elenco principale ([archived] = false) o dell'archivio ([archived] = true). */
    fun observeChats(archived: Boolean = false): Flow<List<ChatSummary>> =
        changes.map { loadChats(archived) }.flowOn(Dispatchers.IO)

    /** Contatti bloccati, per la schermata Impostazioni → Utenti bloccati. */
    fun observeBlocked(): Flow<List<Contact>> = changes.map {
        db.query("SELECT * FROM contacts WHERE blocked = 1 ORDER BY name COLLATE NOCASE", emptyArray())
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
    }.flowOn(Dispatchers.IO)

    fun observeContact(id: Long): Flow<Contact?> = changes.map { loadContact(id) }.flowOn(Dispatchers.IO)

    fun observeMessages(contactId: Long): Flow<List<Message>> =
        changes.map {
            val list = loadMessages(contactId)
            if (groups.isGroup(contactId)) groups.decorate(contactId, list) else list
        }.flowOn(Dispatchers.IO)


    // ================================================================ Inviti

    /**
     * Crea un invito monouso per la modalità scelta. Il QR mostrato di persona scade dopo
     * [QR_VALIDITY_MINUTES] (si usa subito); l'invito a distanza dopo [INVITE_VALIDITY_HOURS]
     * (l'altro deve avere il tempo di installare l'app). Un invito usato non vale più.
     */
    suspend fun createInvite(mode: ConnectionMode, inPerson: Boolean, validityMs: Long? = null): Invite = io {
        purgeExpiredInvites()
        val token = ByteArray(Invite.TOKEN_LEN).also(random::nextBytes)
        val now = System.currentTimeMillis()
        val validity = validityMs ?: if (inPerson) TimeUnit.MINUTES.toMillis(QR_VALIDITY_MINUTES)
        else TimeUnit.HOURS.toMillis(INVITE_VALIDITY_HOURS)
        db.insert("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("token", token)
            put("mode", mode.name)
            put("created_at", now)
            put("expires_at", now + validity)
        })
        notifyChanged()
        Invite(mode, identity.identity(mode).publicKey, token, identity.onionPublicKey(mode))
    }

    /**
     * Associa all'invito il nome/numero del destinatario (es. scelto dalla rubrica): quando si
     * collegherà, il contatto apparirà con questo nome invece di quello che si è dato da solo.
     * Se la chat "in attesa" esiste già (invito già inviato), si aggiorna anche il suo nome.
     */
    suspend fun labelInvite(token: ByteArray, label: String?, phone: String?, fallbackName: String) = io {
        val rowId = inviteRowId(token) ?: return@io
        val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }?.take(40)
        val cleanPhone = phone?.takeIf { it.isNotBlank() }
        db.update("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("label", cleanLabel)
            put("phone", cleanPhone)
        }, "rowid = ?", arrayOf(rowId))
        invitedContactId(token)?.let { id ->
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("name", cleanLabel ?: cleanPhone ?: fallbackName)
                put("phone", cleanPhone)
            }, "id = ?", arrayOf(id))
            notifyChanged()
        }
    }

    /**
     * L'invito è stato inviato (SMS o altra app): la chat compare subito, con il nome scelto da
     * noi, "in attesa" finché l'altro non lo accetta (vedi [authorizePeer]). Una sola chat per
     * invito, anche se lo si invia più volte. Restituisce l'id del contatto.
     */
    suspend fun createInvitedContact(
        token: ByteArray, mode: ConnectionMode, label: String?, phone: String?, fallbackName: String,
    ): Long? = io {
        if (inviteRowId(token) == null) return@io null
        val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }?.take(40)
        val cleanPhone = phone?.takeIf { it.isNotBlank() }
        invitedContactId(token)?.let { return@io it }
        // Le chiavi dell'altro arriveranno solo quando accetta: per ora segnaposto casuali (la
        // colonna public_key è UNIQUE e NOT NULL). Un contatto INVITED non viene mai contattato.
        val placeholder = ByteArray(32).also(random::nextBytes)
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", cleanLabel ?: cleanPhone ?: fallbackName)
            put("phone", cleanPhone)
            put("public_key", placeholder)
            put("onion_key", ByteArray(32))
            put("mode", mode.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 0)
            put("status", ContactStatus.INVITED.name)
            put("created_at", System.currentTimeMillis())
            put("invite_token", token)
        })
        notifyChanged()
        id
    }

    /** Inviti creati, non ancora usati e non scaduti: chi li ha può ancora collegarsi a noi. */
    fun observePendingInvites(): Flow<Int> = changes.map {
        db.query("SELECT COUNT(*) FROM invites WHERE used = 0 AND expires_at > ?", arrayOf(System.currentTimeMillis()))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }.flowOn(Dispatchers.IO)

    /**
     * Annulla tutti gli inviti non ancora usati: nessuno potrà più usarli per collegarsi. Le chat
     * "in attesa" di quegli inviti non avrebbero più senso e vengono eliminate.
     */
    suspend fun revokePendingInvites() = io {
        db.delete("invites", "used = 0", emptyArray())
        fileUuids("contact_id IN (SELECT id FROM contacts WHERE status = ?)", arrayOf(ContactStatus.INVITED.name))
            .forEach(attachments::delete)
        db.delete("contacts", "status = ?", arrayOf(ContactStatus.INVITED.name))
        notifyChanged()
    }

    /** Gli inviti scaduti non servono più a nulla: si eliminano. */
    private fun purgeExpiredInvites() {
        db.delete("invites", "used = 0 AND expires_at <= ?", arrayOf(System.currentTimeMillis()))
    }

    /** true se l'invito è nostro (l'utente ha scansionato/aperto il proprio codice). */
    fun isOwnInvite(invite: Invite): Boolean =
        ConnectionMode.entries.any { identity.identity(it).publicKey.contentEquals(invite.publicKey) }

    /**
     * Aggiunge (o aggiorna) un contatto da un invito ricevuto. La modalità è quella dell'invito.
     * [mergeWith] = la chat "in attesa" che avevo creato invitando io la stessa persona (inviti
     * incrociati): viene unita a questa, così resta una sola chat verso quell'utente.
     */
    suspend fun addContactFromInvite(
        invite: Invite,
        name: String,
        phone: String?,
        verification: VerificationMethod,
        mergeWith: Long? = null,
    ): Long = io {
        val existing = findContactIdByKey(invite.publicKey)
        val id = if (existing != null) {
            val wasGroupPeer = loadContact(existing)?.isGroupPeer == true
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("name", name)
                put("onion_key", invite.onionKey)
                // Era solo un membro di un mio gruppo: ora diventa un contatto vero.
                if (wasGroupPeer) {
                    put("status", ContactStatus.PENDING_HANDSHAKE.name)
                    put("mode", invite.mode.name)
                    put("auto_accept", 0)
                    phone?.takeIf { it.isNotBlank() }?.let { put("phone", it) }
                }
                if (verification != VerificationMethod.NONE) put("verification", verification.name)
                // Lo presento al prossimo collegamento: se dall'altra parte c'è una chat "in
                // attesa" creata con questo invito, viene unita alla nostra (niente doppioni).
                put("invite_token", invite.token)
            }, "id = ?", arrayOf(existing))
            existing
        } else {
            db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("name", name)
                put("phone", phone?.takeIf { it.isNotBlank() })
                put("public_key", invite.publicKey)
                put("onion_key", invite.onionKey)
                put("mode", invite.mode.name)
                put("verification", verification.name)
                put("auto_accept", 0)
                put("status", ContactStatus.PENDING_HANDSHAKE.name)
                put("created_at", System.currentTimeMillis())
                put("invite_token", invite.token)
            })
        }
        if (mergeWith != null && mergeWith != id) {
            // L'invito che avevo mandato io non serve più: annullato, così nessuno può usarlo.
            loadContact(mergeWith)?.takeIf { it.isInvited }?.inviteToken?.let(::inviteRowId)?.let { rowId ->
                db.delete("invites", "rowid = ? AND used = 0", arrayOf(rowId))
            }
            mergeContactInto(mergeWith, id)
        }
        notifyChanged()
        requestWork(id)
        id
    }

    // ================================================================ Chat sicura dalla chat Veloce

    /**
     * Dalla chat Veloce con una persona crea la chat sicura (Invisibile, solo Tor) con la stessa
     * persona, senza SMS: l'invito Invisibile monouso viaggia DENTRO il collegamento cifrato e
     * autenticato della chat Veloce, e il telefono dell'altro lo accetta da solo. Chi presenta il
     * token non può che essere lui, quindi la nuova chat eredita la verifica del codice e la
     * ricezione automatica. Restituisce l'id della chat sicura (quella esistente, se c'è già).
     */
    suspend fun createSecureTwin(fastId: Long): Long? {
        val c = getContact(fastId) ?: return null
        if (c.mode != ConnectionMode.FAST || c.status != ContactStatus.ACTIVE || c.blocked) return null
        c.twinId?.let { id -> if (getContact(id) != null) return id }
        val invite = createInvite(ConnectionMode.HIDDEN, inPerson = false, validityMs = TWIN_INVITE_VALIDITY_MS)
        labelInvite(invite.token, c.name, c.phone, c.name)
        val id = createInvitedContact(invite.token, ConnectionMode.HIDDEN, c.name, c.phone, c.name) ?: return null
        io {
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("verification", c.verification.name)
                put("auto_accept", if (c.autoAccept) 1 else 0)
                put("twin_id", fastId)
            }, "id = ?", arrayOf(id))
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("twin_id", id) }, "id = ?", arrayOf(fastId))
            insertGroupEvent(fastId, GroupEvent.SECURE_TWIN, null)
            groups.enqueueControl(fastId, com.example.tuio.net.PeerProtocol.SECURE_INVITE, org.json.JSONObject().put("i", invite.encode()))
            notifyChanged()
        }
        requestWork(fastId)
        return id
    }

    /**
     * Il contatto Veloce mi propone la chat sicura (dalla nostra chat cifrata). NON si accetta da
     * sola: accettando, lui conoscerà anche la mia identità Invisibile e potrà collegarla a quella
     * Veloce. Lo decido io, con un tocco ([acceptSecureTwinOffer]). Solo inviti Invisibili, solo da
     * un contatto Veloce attivo e non bloccato.
     */
    suspend fun incomingSecureInvite(contact: Contact, encoded: String) {
        if (contact.blocked || contact.mode != ConnectionMode.FAST || contact.status != ContactStatus.ACTIVE) return
        Invite.parse(Invite.SCHEME_PREFIX + encoded)?.takeIf { it.mode == ConnectionMode.HIDDEN } ?: return
        if (contact.twinId != null && getContact(contact.twinId) != null) return
        io {
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("twin_offer", encoded) }, "id = ?", arrayOf(contact.id))
            notifyChanged()
        }
    }

    /** Rifiuto (o ignoro) la proposta di chat sicura: nessuna risposta, lui non saprà nulla. */
    suspend fun declineSecureTwinOffer(contactId: Long) = io {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { putNull("twin_offer") }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /** Accetto la proposta: creo la chat sicura con lui e il telefono si collega via Tor. Restituisce l'id. */
    suspend fun acceptSecureTwinOffer(contactId: Long): Long? {
        val contact = getContact(contactId) ?: return null
        val encoded = contact.twinOffer ?: return null
        declineSecureTwinOffer(contactId) // la proposta si usa una volta sola
        if (contact.blocked || contact.mode != ConnectionMode.FAST || contact.status != ContactStatus.ACTIVE) return null
        val invite = Invite.parse(Invite.SCHEME_PREFIX + encoded)?.takeIf { it.mode == ConnectionMode.HIDDEN } ?: return null
        // Una sola chat sicura per contatto.
        contact.twinId?.let { id -> if (getContact(id) != null) return id }
        // Mai una chiave già nota: un contatto non deve poter "agganciare" la sua chat Veloce alla
        // chat sicura di un'altra persona (scriveresti a lei credendo di scrivere a lui).
        if (io { findContactIdByKey(invite.publicKey) } != null) return null
        val id = addContactFromInvite(invite, contact.name, contact.phone, contact.verification)
        io {
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("twin_id", contact.id)
                put("auto_accept", if (contact.autoAccept) 1 else 0)
            }, "id = ?", arrayOf(id))
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("twin_id", id) }, "id = ?", arrayOf(contact.id))
            insertGroupEvent(contact.id, GroupEvent.SECURE_TWIN, contact.name)
            notifyChanged()
        }
        requestWork(id)
        return id
    }

    /** Chat "in attesa" (inviti che ho mandato e che nessuno ha ancora accettato). */
    suspend fun invitedContacts(): List<Contact> = io {
        db.query("SELECT * FROM contacts WHERE status = ? ORDER BY created_at DESC", arrayOf(ContactStatus.INVITED.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
    }

    /**
     * Unisce una chat "in attesa" ([fromId]) alla chat vera con la stessa persona ([intoId]):
     * i messaggi scritti nell'attesa passano alla chat vera (e partono), foto e info personali
     * si conservano, la chat in attesa sparisce. Una sola chat verso lo stesso utente.
     */
    private fun mergeContactInto(fromId: Long, intoId: Long) {
        if (fromId == intoId) return
        val from = loadContact(fromId)?.takeIf { it.isInvited } ?: return
        val into = loadContact(intoId) ?: return
        db.update("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply { put("contact_id", intoId) },
            "contact_id = ?", arrayOf(fromId))
        val values = ContentValues().apply {
            if (into.avatarKey == null && from.avatarKey != null) put("avatar_key", from.avatarKey)
            val extra = into.extraInfo + from.extraInfo.filter { it !in into.extraInfo }
            if (extra != into.extraInfo) put("extra_info", encodeFields(extra))
            if (into.pinnedAt == null && from.pinnedAt != null) put("pinned_at", from.pinnedAt)
            if (into.phone == null && from.phone != null) put("phone", from.phone)
        }
        if (values.size() > 0) db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, values, "id = ?", arrayOf(intoId))
        if (into.avatarKey != null) from.avatarKey?.let(attachments::delete)
        db.delete("contacts", "id = ?", arrayOf(fromId))
        notifyChanged()
    }

    /**
     * Un contatto già noto si collega presentando un mio invito (inviti incrociati: ci eravamo
     * invitati a vicenda). L'invito si consuma e la chat "in attesa" creata con quell'invito
     * viene unita alla chat esistente.
     */
    private fun consumeInviteFor(contactId: Long, token: ByteArray, mode: ConnectionMode) {
        val rowId = db.query("SELECT rowid FROM invites WHERE token = ? AND mode = ? AND used = 0", arrayOf(token, mode.name))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return
        db.update("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("used", 1) }, "rowid = ?", arrayOf(rowId))
        val placeholder = invitedContactId(token)
        // Un membro di un mio gruppo (non ancora contatto) usa un mio invito: diventa un contatto
        // vero, con il nome che avevo scelto per l'invito.
        if (loadContact(contactId)?.isGroupPeer == true) {
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("status", ContactStatus.ACTIVE.name)
                put("auto_accept", 0)
                placeholder?.let(::loadContact)?.name?.let { put("name", it) }
            }, "id = ?", arrayOf(contactId))
        }
        placeholder?.let { mergeContactInto(it, contactId) }
        notifyChanged()
    }

    // ================================================================ Contatti (UI)

    fun myPublicKey(mode: ConnectionMode): ByteArray = identity.identity(mode).publicKey

    suspend fun setAutoAccept(contactId: Long, enabled: Boolean) = updateContact(contactId) {
        put("auto_accept", if (enabled) 1 else 0)
    }

    suspend fun markVerified(contactId: Long, method: VerificationMethod) = updateContact(contactId) {
        put("verification", method.name)
    }

    suspend fun renameContact(contactId: Long, name: String) = updateContact(contactId) {
        put("name", name)
    }

    /**
     * Blocca/sblocca un contatto. Da bloccato non ci si collega più a lui e le sue connessioni
     * vengono rifiutate (vedi [authorizePeer]); sbloccandolo, i messaggi in coda ripartono.
     */
    suspend fun setBlocked(contactId: Long, blocked: Boolean) {
        updateContact(contactId) { put("blocked", if (blocked) 1 else 0) }
        if (!blocked) requestWork(contactId)
    }

    suspend fun setArchived(contactId: Long, archived: Boolean) = updateContact(contactId) {
        put("archived", if (archived) 1 else 0)
    }

    /** Disattiva/riattiva le chiamate con questo contatto (solo su questo telefono). */
    suspend fun setCallsDisabled(contactId: Long, disabled: Boolean) = updateContact(contactId) {
        put("calls_disabled", if (disabled) 1 else 0)
    }

    /**
     * Fissa (o sblocca) una chat in cima alla lista. Restituisce false se ce ne sono già
     * [MAX_PINNED] fissate: l'utente deve prima toglierne una.
     */
    suspend fun setPinned(contactId: Long, pinned: Boolean): Boolean = io {
        if (pinned) {
            val count = db.query("SELECT COUNT(*) FROM contacts WHERE pinned_at IS NOT NULL AND id != ?", arrayOf(contactId))
                .use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (count >= MAX_PINNED) return@io false
        }
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            if (pinned) put("pinned_at", System.currentTimeMillis()) else putNull("pinned_at")
        }, "id = ?", arrayOf(contactId))
        notifyChanged()
        true
    }

    // ================================================================ Cassaforte

    /**
     * La Cassaforte: una "chat" con se stessi per note, foto, video e file privati. Si crea al
     * primo uso; [name] è solo un'etichetta (es. per la schermata Spazio occupato).
     */
    suspend fun ensureVault(name: String): Long = io {
        db.query("SELECT id FROM contacts WHERE status = ? LIMIT 1", arrayOf(ContactStatus.VAULT.name))
            .use { if (it.moveToFirst()) it.getLong(0) else null }
            ?.let { return@io it }
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", name)
            // Chiavi segnaposto: la Cassaforte non si collega mai a nessuno.
            put("public_key", ByteArray(32).also(random::nextBytes))
            put("onion_key", ByteArray(32))
            put("mode", ConnectionMode.HIDDEN.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 1)
            put("status", ContactStatus.VAULT.name)
            put("created_at", System.currentTimeMillis())
        })
        notifyChanged()
        id
    }

    private fun isVault(contactId: Long): Boolean =
        db.query("SELECT 1 FROM contacts WHERE id = ? AND status = ?", arrayOf<Any>(contactId, ContactStatus.VAULT.name))
            .use { it.moveToFirst() }

    suspend fun deleteContact(contactId: Long) = io {
        val contact = loadContact(contactId)
        // Gruppo: prima si esce (gli altri lo sanno), poi si elimina la chat.
        if (contact?.isGroup == true) groups.leaveNow(contactId)
        // Chat "in attesa": si annulla anche l'invito, così nessuno può più usarlo.
        contact?.takeIf { it.isInvited }?.inviteToken?.let(::inviteRowId)?.let { rowId ->
            db.delete("invites", "rowid = ? AND used = 0", arrayOf(rowId))
        }
        contact?.avatarKey?.let(attachments::delete)
        fileUuids("contact_id = ?", arrayOf(contactId)).forEach(attachments::delete)
        db.delete("contacts", "id = ?", arrayOf(contactId))
        groups.cleanupPeers()
        notifyChanged()
        requestWork()
    }

    // ================================================================ Messaggi (UI)

    /**
     * [replyTo] = id del messaggio a cui si risponde (citato sopra la risposta).
     * [expireMs] = messaggio a tempo: sparisce da tutti i telefoni dopo tanto, da quando è letto.
     */
    suspend fun sendText(contactId: Long, text: String, replyTo: String? = null, expireMs: Long? = null) = io {
        require(text.length <= MAX_TEXT_CHARS) { "Messaggio troppo lungo" }
        insertOutgoing(contactId, UUID.randomUUID().toString(), MessageKind.TEXT, text, null, 0, null, replyTo, expireMs = expireMs)
    }

    /**
     * Importa (cifrando) il file scelto e lo mette in coda. Dalle foto e dai video vengono tolti
     * i metadati (posizione GPS, modello del telefono...): vedi [MediaMetadata].
     * [viewOnce] = foto/video "visualizza una volta".
     */
    suspend fun sendFile(
        contactId: Long, uri: Uri, replyTo: String? = null, viewOnce: Boolean = false, hd: Boolean = true,
        caption: String? = null, expireMs: Long? = null, timedGroup: String? = null,
    ) = io {
        val uuid = UUID.randomUUID().toString()
        // Qualità normale: foto e video ridotti (molto più veloci via Tor); altrimenti l'originale.
        val f = (if (hd) null else attachments.importShrunk(uri, uuid, MAX_FILE_SIZE))
            ?: attachments.import(uri, uuid, MAX_FILE_SIZE)
        val media = f.mime.startsWith("image/") || f.mime.startsWith("video/")
        // A tempo: solo foto e video (un file si legge con altre app, che potrebbero tenerne una copia).
        if (expireMs != null && !media) {
            attachments.delete(uuid)
            throw IllegalArgumentException("Solo foto e video a tempo")
        }
        val once = viewOnce && media && !isVault(contactId)
        insertOutgoing(
            contactId, uuid, MessageKind.FILE, f.name, f.mime, f.size, f.sha256, replyTo, viewOnce = once,
            expireMs = expireMs, caption = cleanCaption(caption), timedGroup = timedGroup,
        )
    }

    /** Messaggio vocale appena registrato: cifrato nell'archivio, in coda, file in chiaro cancellato. */
    suspend fun sendVoice(contactId: Long, recording: java.io.File, replyTo: String? = null) = io {
        try {
            val uuid = UUID.randomUUID().toString()
            val f = attachments.importFile(recording, uuid, "audio/mp4", MAX_FILE_SIZE)
            insertOutgoing(contactId, uuid, MessageKind.FILE, f.name, f.mime, f.size, f.sha256, replyTo)
        } finally {
            recording.delete()
        }
    }

    /**
     * Accetta un messaggio in attesa. Per i file accettati parte il download se quello
     * automatico è attivo per quel tipo ([autoDownload]), altrimenti resta "da scaricare".
     */
    suspend fun approveMessage(messageId: Long, autoDownload: (String?) -> Boolean) = io {
        val m = loadMessage(messageId) ?: return@io
        setState(messageId, approvedState(m, autoDownload))
        if (m.kind == MessageKind.FILE) requestWork(m.senderId ?: m.contactId)
        notifyChanged()
    }

    private fun approvedState(m: Message, autoDownload: (String?) -> Boolean) = when {
        m.kind != MessageKind.FILE -> MessageState.RECEIVED
        autoDownload(m.fileMime) -> MessageState.REQUESTED
        else -> MessageState.OFFERED
    }

    /** L'utente tocca "Scarica": il file verrà chiesto al mittente appena raggiungibile. */
    suspend fun requestDownload(messageId: Long) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.REQUESTED.name)
        }, "id = ? AND state IN (?, ?)", arrayOf<Any>(messageId, MessageState.OFFERED.name, MessageState.NO_SPACE.name))
        notifyChanged()
        requestWork(loadMessage(messageId)?.let { it.senderId ?: it.contactId })
    }

    /** Elimina i messaggi scelti da QUESTO telefono (testo sovrascritto, allegati cancellati). */
    suspend fun deleteMessages(contactId: Long, ids: Collection<Long>) = io {
        ids.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = arrayOf<Any>(contactId, *chunk.toTypedArray())
            fileUuids("contact_id = ? AND id IN ($placeholders)", args).forEach(attachments::delete)
            tombstone("contact_id = ? AND id IN ($placeholders)", args)
            db.delete("messages", "contact_id = ? AND id IN ($placeholders)", args)
        }
        notifyChanged()
    }

    /**
     * Si possono eliminare "per tutti" solo messaggi MIEI, in una chat con altri (non la
     * Cassaforte) a cui posso ancora scrivere.
     */
    suspend fun canDeleteForEveryone(contactId: Long, ids: Collection<Long>): Boolean = io {
        val c = loadContact(contactId) ?: return@io false
        if (ids.isEmpty() || c.isVault || c.isGroupPeer || c.blocked || c.isInvited) return@io false
        if (c.isGroup && !groups.isActiveGroup(contactId)) return@io false
        ids.all { id -> loadMessage(id)?.let { it.contactId == contactId && it.outgoing && it.kind != MessageKind.EVENT } == true }
    }

    /**
     * Elimina "per tutti" i miei messaggi scelti: spariscono da qui e, appena raggiungibili, dai
     * telefoni degli altri (dove resta l'avviso "messaggio eliminato"). Un messaggio ancora in coda
     * non è mai partito: si cancella e basta.
     */
    suspend fun deleteForEveryone(contactId: Long, ids: Collection<Long>) = io {
        val c = loadContact(contactId) ?: return@io
        if (!canDeleteForEveryone(contactId, ids)) return@io
        ids.mapNotNull(::loadMessage).forEach { m ->
            val reached = m.state != MessageState.QUEUED || c.isGroup
            attachments.delete(m.storageKey)
            tombstone("id = ?", arrayOf(m.id))
            db.delete("messages", "id = ?", arrayOf(m.id))
            if (!reached) return@forEach
            insertGroupEvent(contactId, GroupEvent.DELETED, null, timestamp = m.timestamp)
            if (c.isGroup) groups.broadcastDelete(contactId, m.uuid)
            else groups.enqueueControl(contactId, com.example.tuio.net.PeerProtocol.DELETE, org.json.JSONObject().put("id", m.uuid))
        }
        notifyChanged()
        requestWork()
    }

    /**
     * Un contatto ha eliminato "per tutti" un SUO messaggio della nostra chat 1:1: lo tolgo e lascio
     * l'avviso. Se non mi era ancora arrivato, ne ricordo l'id perché non compaia più tardi.
     */
    suspend fun incomingDelete(contact: Contact, uuid: String) = io {
        if (contact.blocked || contact.isGroupPeer || !Sanitize.isValidId(uuid)) return@io
        removeDeletedByAuthor(contact.id, uuid, "outgoing = 0", emptyArray(), actor = contact.name, pendingSender = null)
    }

    /**
     * Toglie il messaggio [uuid] (solo se corrisponde a [authorWhere], cioè è davvero dell'autore
     * che lo chiede) e mette l'avviso al suo posto. Usato anche dai gruppi.
     */
    internal fun removeDeletedByAuthor(chatId: Long, uuid: String, authorWhere: String, authorArgs: Array<Any>, actor: String, pendingSender: Long?) {
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND kind != 'EVENT' AND $authorWhere",
            arrayOf<Any>(chatId, uuid, *authorArgs)
        ).use { if (it.moveToFirst()) it.toMessage() else null }
        if (m == null) {
            // Non ancora arrivato: se poi arriva, non deve comparire. Con un limite, perché nessuno
            // possa riempire il database di richieste per messaggi inesistenti.
            if (messageExists(chatId, uuid)) return // c'è, ma non è suo: si ignora
            val now = System.currentTimeMillis()
            if (pendingSender == null) {
                // Chat 1:1: nella nostra chat solo lui scrive i messaggi in arrivo.
                val recent = db.query("SELECT COUNT(*) FROM msg_tombstones WHERE contact_id = ? AND created_at > ?", arrayOf<Any>(chatId, now - TOMBSTONE_KEEP_MS))
                    .use { if (it.moveToFirst()) it.getInt(0) else 0 }
                if (recent >= MAX_EARLY_DELETES) return
                db.insert("msg_tombstones", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                    put("contact_id", chatId); put("uuid", uuid); put("created_at", now)
                })
            } else {
                // Gruppi: NON si scarta l'id per tutti (un membro potrebbe così censurare i messaggi
                // degli altri): vale solo se il messaggio, quando arriva, è proprio di [pendingSender].
                val recent = db.query("SELECT COUNT(*) FROM pending_deletes WHERE chat_id = ? AND sender_id = ?", arrayOf<Any>(chatId, pendingSender))
                    .use { if (it.moveToFirst()) it.getInt(0) else 0 }
                if (recent >= MAX_EARLY_DELETES) return
                db.insert("pending_deletes", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                    put("chat_id", chatId); put("uuid", uuid); put("sender_id", pendingSender); put("created_at", now)
                })
            }
            return
        }
        attachments.delete(m.storageKey)
        db.insert("msg_tombstones", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("contact_id", chatId); put("uuid", uuid); put("created_at", System.currentTimeMillis())
        })
        db.delete("messages", "id = ?", arrayOf(m.id))
        // Un messaggio rifiutato o mai visto (in attesa di approvazione) sparisce senza avviso.
        if (m.state != MessageState.REJECTED) insertGroupEvent(chatId, GroupEvent.DELETED, actor, timestamp = m.timestamp)
        notifyChanged()
    }

    /** Svuota tutta la chat con un contatto (il contatto resta). */
    suspend fun clearChat(contactId: Long) = io {
        fileUuids("contact_id = ?", arrayOf(contactId)).forEach(attachments::delete)
        tombstone("contact_id = ?", arrayOf(contactId))
        db.delete("messages", "contact_id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /**
     * Gruppi: ricordo gli id dei messaggi eliminati (a mano o a tempo), così la sincronizzazione
     * con gli altri membri non me li riporta indietro. Solo l'id, nessun contenuto.
     */
    private fun tombstone(where: String, args: Array<Any>) {
        db.execSQL(
            "INSERT OR IGNORE INTO msg_tombstones(contact_id, uuid, created_at) " +
                "SELECT contact_id, uuid, ? FROM messages WHERE contact_id IN (SELECT contact_id FROM chat_groups) AND $where",
            arrayOf<Any>(System.currentTimeMillis(), *args),
        )
    }

    internal fun isTombstoned(contactId: Long, uuid: String): Boolean =
        db.query("SELECT 1 FROM msg_tombstones WHERE contact_id = ? AND uuid = ?", arrayOf<Any>(contactId, uuid)).use { it.moveToFirst() }

    /**
     * Gruppi: l'autore [senderId] aveva già eliminato "per tutti" questo messaggio prima che mi
     * arrivasse? Se sì non lo si salva, e da ora l'id resta tra quelli eliminati.
     */
    internal fun consumePendingDelete(chatId: Long, uuid: String, senderId: Long): Boolean {
        val n = db.delete("pending_deletes", "chat_id = ? AND uuid = ? AND sender_id = ?", arrayOf<Any>(chatId, uuid, senderId))
        if (n > 0) db.insert("msg_tombstones", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("contact_id", chatId); put("uuid", uuid); put("created_at", System.currentTimeMillis())
        })
        return n > 0
    }

    /**
     * Pulizia periodica:
     * - messaggi a tempo scaduti: cancellati con i loro allegati (testo sovrascritto: secure_delete);
     * - "visualizza una volta" inviati da me: la mia copia serve solo finché gli altri la scaricano;
     * - id dei messaggi eliminati nei gruppi, dopo un po' non servono più.
     */
    suspend fun purgeExpired() = io {
        val now = System.currentTimeMillis()
        // File nascosti in attesa da troppo (il mittente non torna online): si mostrano comunque,
        // così l'utente sa che c'è qualcosa da scaricare.
        val shown = db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("hidden", 0) },
            "hidden = 1 AND timestamp < ?", arrayOf<Any>(now - HIDDEN_MAX_MS))
        if (shown > 0) notifyChanged()
        // Miei messaggi a tempo di cui non è mai arrivata la conferma di lettura (l'altro le ha spente,
        // o ha una versione vecchia): la mia copia sparisce comunque, dopo [TIMED_SENDER_MAX_MS].
        db.execSQL(
            "UPDATE messages SET expires_at = ? WHERE outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL AND timestamp < ?",
            arrayOf<Any>(now, now - TIMED_SENDER_MAX_MS),
        )
        val where = "expires_at IS NOT NULL AND expires_at <= ? AND state != ?"
        val args = arrayOf<Any>(now, MessageState.RECEIVING.name)
        val keys = fileUuids(where, args)
        // Messaggi ricevuti che spariscono: al loro posto un piccolo avviso (uno per chat e per
        // pulizia, con quanti sono), così si capisce che c'era qualcosa ed è stato eliminato.
        val vanished = db.query(
            "SELECT contact_id, MIN(timestamp), COUNT(*) FROM messages WHERE $where AND outgoing = 0 AND kind != 'EVENT' GROUP BY contact_id",
            args
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getLong(1), c.getInt(2))) } }
        tombstone(where, args)
        val deleted = db.delete("messages", where, args)
        keys.forEach(attachments::delete)
        vanished.forEach { (contactId, ts, count) ->
            insertGroupEvent(contactId, GroupEvent.TIMER_DELETED, null, count.toString(), timestamp = ts)
        }
        val oldOnce = db.query(
            "SELECT id, uuid, contact_id FROM messages WHERE outgoing = 1 AND view_once = 1 AND timestamp < ?",
            arrayOf<Any>(now - VIEW_ONCE_KEEP_MS)
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getString(1), c.getLong(2))) } }
        oldOnce.forEach { (id, uuid, contactId) ->
            attachments.delete(storageKey(uuid, contactId, outgoing = true))
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("view_once", 2) }, "id = ?", arrayOf(id))
        }
        db.delete("msg_tombstones", "created_at < ?", arrayOf(now - TOMBSTONE_KEEP_MS))
        db.delete("pending_deletes", "created_at < ?", arrayOf(now - TOMBSTONE_KEEP_MS))
        if (deleted > 0 || oldOnce.isNotEmpty()) notifyChanged()
    }

    // ================================================================ Visualizza una volta, importanti, fissati

    /**
     * Ho aperto (e chiuso) una foto/video "visualizza una volta": il file viene cancellato e la
     * bolla resta come "visualizzata". Con le conferme di lettura attive lo dico a chi l'ha
     * inviata, così anche lui la toglie dalla sua chat.
     */
    suspend fun markViewOnceOpened(messageId: Long, receiptsEnabled: Boolean) = io {
        val m = loadMessage(messageId) ?: return@io
        if (m.outgoing || m.viewOnce != 1) return@io
        attachments.delete(m.storageKey)
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("view_once", 2) }, "id = ?", arrayOf(messageId))
        if (receiptsEnabled) {
            val payload = org.json.JSONObject().put("id", m.uuid)
            if (groups.isGroup(m.contactId)) groups.viewOnceOpenedSignal(m, payload)
            else if (!isVault(m.contactId)) groups.enqueueControl(m.contactId, com.example.tuio.net.PeerProtocol.VIEW_ONCE_OPENED, payload)
            requestWork()
        }
        notifyChanged()
    }

    internal fun deleteAttachment(key: String) = attachments.delete(key)

    /**
     * Il contatto ha aperto il mio "visualizza una volta": la mia copia cifrata in Kumo non serve
     * più (l'originale sul telefono, se c'è, non viene toccato). Nella chat resta "visualizzata".
     */
    suspend fun incomingViewOnceOpened(contact: Contact, uuid: String) = io {
        if (contact.blocked || contact.isGroupPeer) return@io
        val id = db.query(
            "SELECT id FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND view_once = 1",
            arrayOf<Any>(contact.id, uuid)
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@io
        attachments.delete(storageKey(uuid, contact.id, outgoing = true))
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("view_once", 3) }, "id = ?", arrayOf(id))
        notifyChanged()
    }

    /** Segna (o toglie) come importanti: restano solo su questo telefono. */
    suspend fun setStarred(ids: Collection<Long>, starred: Boolean) = io {
        ids.chunked(200).forEach { chunk ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("starred", if (starred) 1 else 0) },
                "id IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray<Any>())
        }
        notifyChanged()
    }

    /** Un messaggio trovato (importanti, ricerca), con la chat a cui appartiene. */
    class FoundMessage(val message: Message, val chatName: String, val isGroup: Boolean, val isVault: Boolean, val text: String)

    fun observeStarred(): Flow<List<FoundMessage>> = changes.map {
        findMessages("m.starred = 1", emptyArray(), limit = 500)
    }.flowOn(Dispatchers.IO)

    /** Cerca nei messaggi di tutte le chat (testi e nomi dei file), solo sul telefono. */
    suspend fun searchMessages(query: String): List<FoundMessage> = io {
        val q = query.trim()
        if (q.length < 2) return@io emptyList()
        val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        findMessages("m.body LIKE ? ESCAPE '\\' AND m.view_once = 0", arrayOf(like), limit = 100)
            // LIKE ignora maiuscole/minuscole solo per le lettere senza accento: controllo finale qui.
            .filter { it.text.contains(q, ignoreCase = true) }
    }

    private fun findMessages(where: String, args: Array<Any>, limit: Int): List<FoundMessage> =
        db.query(
            """
            SELECT m.*, c.name AS chat_name, c.status AS chat_status FROM messages m JOIN contacts c ON c.id = m.contact_id
            WHERE $where AND m.state NOT IN (?, ?) AND m.hidden = 0 AND m.kind != 'EVENT' AND c.status != ? AND c.blocked = 0
              AND (m.expires_at IS NULL OR m.expires_at > ?)
            ORDER BY m.timestamp DESC LIMIT $limit
            """.trimIndent(),
            arrayOf(*args, MessageState.PENDING_APPROVAL.name, MessageState.REJECTED.name, ContactStatus.GROUP_PEER.name, System.currentTimeMillis())
        ).use { c ->
            buildList {
                val nameCol = c.getColumnIndexOrThrow("chat_name")
                val statusCol = c.getColumnIndexOrThrow("chat_status")
                while (c.moveToNext()) {
                    val m = c.toMessage()
                    val status = c.getString(statusCol)
                    val group = status == ContactStatus.GROUP.name
                    val text = if (m.kind == MessageKind.TEXT) Polls.plain(if (group) groups.plainMentions(m.contactId, m.body) else m.body) else m.body
                    add(FoundMessage(m, c.getString(nameCol), group, status == ContactStatus.VAULT.name, text))
                }
            }
        }

    /** Messaggio fissato in cima alla chat ([uuid] null = tolto). Nelle chat con altri lo vedono anche loro. */
    suspend fun setPinnedMessage(contactId: Long, uuid: String?) = io {
        val c = loadContact(contactId) ?: return@io
        if (c.isGroupPeer || c.blocked) return@io
        if (c.isGroup && !groups.isActiveGroup(contactId)) return@io
        if (uuid != null && !messageExists(contactId, uuid)) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("pinned_msg", uuid) }, "id = ?", arrayOf(contactId))
        when {
            c.isVault -> Unit
            c.isGroup -> groups.broadcastPin(contactId, uuid)
            else -> groups.enqueueControl(contactId, com.example.tuio.net.PeerProtocol.PIN, org.json.JSONObject().put("id", uuid.orEmpty()))
        }
        notifyChanged()
        requestWork()
    }

    /** Il contatto ha fissato (o tolto) un messaggio della nostra chat. */
    suspend fun incomingPin(contact: Contact, uuid: String?) = io {
        if (contact.blocked || contact.isGroupPeer) return@io
        if (uuid != null && !messageExists(contact.id, uuid)) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("pinned_msg", uuid) }, "id = ?", arrayOf(contact.id))
        notifyChanged()
    }

    // ================================================================ Notifiche
    //
    // (Dalla 1.12 i messaggi a tempo si scelgono per il singolo messaggio, dalla graffetta: non c'è
    // più un timer della chat. Le impostazioni di chat inviate dalle versioni precedenti, CHAT_TIMER,
    // vengono ignorate: i loro messaggi a tempo portano comunque la durata, e sono rispettati.)

    /** Notifiche silenziate fino a [until] (null = riattivate, [Long.MAX_VALUE] = sempre). */
    suspend fun setMuted(contactId: Long, until: Long?) = updateContact(contactId) { put("muted_until", until) }

    /** Un messaggio rifiutato viene cancellato: testo azzerato (secure_delete) e file eliminato. */
    suspend fun rejectMessage(messageId: Long) = io {
        fileUuids("id = ?", arrayOf(messageId)).forEach(attachments::delete)
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.REJECTED.name)
            put("body", "")
        }, "id = ?", arrayOf(messageId))
        notifyChanged()
    }

    /** Accetta tutti i messaggi in attesa di un contatto e attiva la ricezione automatica. */
    suspend fun approveAllAndTrust(contactId: Long, autoDownload: (String?) -> Boolean) = io {
        db.query("SELECT * FROM messages WHERE contact_id = ? AND state = ?", arrayOf<Any>(contactId, MessageState.PENDING_APPROVAL.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.toMessage()) } }
            .forEach { setState(it.id, approvedState(it, autoDownload)) }
        requestWork(contactId)
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("auto_accept", 1)
        }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    // ================================================================ Rete (ConnectionManager)

    suspend fun getContact(id: Long): Contact? = io { loadContact(id) }

    suspend fun findContactByKey(key: ByteArray): Contact? = io { findContactIdByKey(key)?.let(::loadContact) }

    /**
     * Contatti a cui collegarsi ora: messaggi in coda o primo collegamento da completare.
     * Mai i contatti bloccati: non devono nemmeno sapere quando siamo online.
     */
    suspend fun contactsNeedingConnection(): List<Contact> = io {
        db.query(
            """
            SELECT * FROM contacts c WHERE c.blocked = 0 AND c.status NOT IN (?, ?, ?) AND (c.status = ?
               OR EXISTS (SELECT 1 FROM messages m WHERE m.contact_id = c.id AND m.outgoing = 1 AND m.state = ?)
               OR EXISTS (SELECT 1 FROM messages m WHERE m.contact_id = c.id AND m.outgoing = 0 AND m.seen = 1)
               OR EXISTS (SELECT 1 FROM messages m WHERE m.contact_id = c.id AND m.reaction_sync = 1)
               OR EXISTS (SELECT 1 FROM messages m WHERE m.contact_id = c.id AND m.edit_sync = 1)
               OR c.invite_token IS NOT NULL
               OR EXISTS (SELECT 1 FROM messages m WHERE m.contact_id = c.id AND m.outgoing = 0 AND m.state = ?)
               OR EXISTS (SELECT 1 FROM group_deliveries d WHERE d.peer_id = c.id AND d.state = 'QUEUED' AND d.not_before <= ${System.currentTimeMillis()})
               OR EXISTS (SELECT 1 FROM group_relays r WHERE r.peer_id = c.id AND r.state = 'QUEUED')
               OR EXISTS (SELECT 1 FROM group_outbox o WHERE o.peer_id = c.id)
               OR c.profile_push = 1
               OR EXISTS (SELECT 1 FROM messages m WHERE m.sender_id = c.id AND m.outgoing = 0 AND m.state = 'REQUESTED'))
            """.trimIndent(),
            // Mai le chat "in attesa" (INVITED, chiavi dell'altro ancora sconosciute), la
            // Cassaforte (VAULT) e la chat di un gruppo (GROUP): non sono persone a cui collegarsi.
            arrayOf(ContactStatus.INVITED.name, ContactStatus.VAULT.name, ContactStatus.GROUP.name, ContactStatus.PENDING_HANDSHAKE.name, MessageState.QUEUED.name, MessageState.REQUESTED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
    }

    suspend fun queuedMessages(contactId: Long): List<Message> = io {
        db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND outgoing = 1 AND state = ? ORDER BY timestamp",
            arrayOf<Any>(contactId, MessageState.QUEUED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.toMessage()) } }
    }

    /**
     * Decide se accettare una connessione in arrivo. Restituisce l'id del contatto oppure null.
     * - Contatto noto, non bloccato, con la stessa modalità → accettato.
     * - Sconosciuto con un token d'invito valido, non usato, non scaduto e della stessa modalità
     *   → nuovo contatto creato (token consumato).
     * - Tutto il resto (contatti bloccati compresi) → rifiutato.
     */
    suspend fun authorizePeer(
        mode: ConnectionMode,
        publicKey: ByteArray,
        name: String,
        onionKey: ByteArray?,
        token: ByteArray?,
    ): Long? = io {
        findContactIdByKey(publicKey)?.let { id ->
            val ok = loadContact(id)?.let { c -> c.mode == mode && !c.blocked } == true
            // Inviti incrociati: mi presenta un MIO invito pur essendo già un contatto noto.
            if (ok && token != null) consumeInviteFor(id, token, mode)
            return@io id.takeIf { ok }
        }
        if (token == null || onionKey == null || onionKey.size != 32) return@io null
        // Il token si cerca con una query (che lega i BLOB correttamente) e si aggiorna per rowid:
        // update/delete di SQLCipher convertono gli argomenti in testo e un BLOB non troverebbe
        // mai la riga (l'invito non verrebbe segnato come usato).
        val invite = db.query(
            "SELECT rowid, label, phone FROM invites WHERE token = ? AND mode = ? AND used = 0 AND expires_at > ?",
            arrayOf(token, mode.name, System.currentTimeMillis())
        ).use { c -> if (c.moveToFirst()) Triple(c.getLong(0), c.getString(1), c.getString(2)) else null } ?: return@io null
        val (rowId, label, invitePhone) = invite
        db.update("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("used", 1) },
            "rowid = ?", arrayOf(rowId))
        val peerName = Sanitize.displayText(name, 40).ifBlank { "Kumo" }

        // Chat già creata all'invio dell'invito: si completa con le chiavi vere, tenendo il nome
        // scelto da noi (quello che si è dato lui solo se non ne avevamo scelto uno).
        invitedContactId(token)?.let { id ->
            db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                if (label == null) put("name", peerName)
                put("public_key", publicKey)
                put("onion_key", onionKey)
                put("mode", mode.name)
                put("status", ContactStatus.ACTIVE.name)
                put("created_at", System.currentTimeMillis())
                putNull("invite_token")
            }, "id = ?", arrayOf(id))
            notifyChanged()
            requestWork() // messaggi scritti nell'attesa: partono subito
            return@io id
        }

        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", label ?: peerName)
            put("phone", invitePhone)
            put("public_key", publicKey)
            put("onion_key", onionKey)
            put("mode", mode.name)
            put("verification", VerificationMethod.NONE.name)
            put("auto_accept", 0)
            put("status", ContactStatus.ACTIVE.name)
            put("created_at", System.currentTimeMillis())
        })
        notifyChanged()
        id
    }

    /** Riga dell'invito con questo token (cercata con una query: vedi nota in [authorizePeer]). */
    private fun inviteRowId(token: ByteArray): Long? =
        db.query("SELECT rowid FROM invites WHERE token = ?", arrayOf(token))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    /** Chat "in attesa" creata per l'invito con questo token. */
    private fun invitedContactId(token: ByteArray): Long? =
        db.query("SELECT id FROM contacts WHERE status = ? AND invite_token = ?", arrayOf(ContactStatus.INVITED.name, token))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    /** Collegamento cifrato riuscito: contatto attivo, token consumato, indirizzi diretti aggiornati. */
    suspend fun onHandshake(contactId: Long, directEndpoints: List<String>?) = io {
        // Un membro di gruppo resta tale: collegarsi per il gruppo non lo rende un contatto.
        val groupPeer = loadContact(contactId)?.isGroupPeer == true
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            if (!groupPeer) put("status", ContactStatus.ACTIVE.name)
            putNull("invite_token")
            putNull("refused_at")
            put("last_seen", System.currentTimeMillis())
            if (directEndpoints != null) put("direct_endpoints", directEndpoints.joinToString(","))
        }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /** Il telefono del contatto è raggiungibile ma rifiuta la connessione (ci ha eliminato?). */
    suspend fun markRefused(contactId: Long) = io {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("refused_at", System.currentTimeMillis())
        }, "id = ? AND refused_at IS NULL", arrayOf(contactId))
        notifyChanged()
    }

    private fun oldestQueued(contactId: Long): Long? =
        db.query(
            "SELECT MIN(timestamp) FROM messages WHERE contact_id = ? AND outgoing = 1 AND state = ?",
            arrayOf<Any>(contactId, MessageState.QUEUED.name)
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    suspend fun markSent(messageId: Long) = io {
        setState(messageId, MessageState.SENT)
        // Prima partenza (un messaggio rimesso in coda e rispedito tiene l'ora della prima).
        db.execSQL("UPDATE messages SET sent_at = COALESCE(sent_at, ?) WHERE id = ?", arrayOf<Any>(System.currentTimeMillis(), messageId))
        notifyChanged()
    }

    /**
     * La sessione con il contatto si è chiusa: i messaggi scritti ma mai confermati (una spunta)
     * tornano in coda e ripartono alla prossima sessione. Senza conferma non si sa se sono arrivati;
     * rispedirli è sicuro perché chi li riceve scarta i doppioni (e risponde comunque con la
     * conferma, così diventano "consegnati").
     */
    suspend fun requeueUnconfirmed(contactId: Long?) = io {
        // null = tutte le chat singole (all'avvio del processo); lo stato dei messaggi dei gruppi
        // dipende dalle consegne ai membri, gestite da Groups.requeueUnconfirmed.
        val n = if (contactId != null) {
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.QUEUED.name) },
                "contact_id = ? AND outgoing = 1 AND state = ?", arrayOf<Any>(contactId, MessageState.SENT.name))
        } else {
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.QUEUED.name) },
                "outgoing = 1 AND state = ? AND contact_id NOT IN (SELECT contact_id FROM chat_groups)",
                arrayOf<Any>(MessageState.SENT.name))
        }
        if (n > 0) notifyChanged()
    }

    suspend fun markDelivered(contactId: Long, uuid: String) = io {
        // Mai "retrocedere" un messaggio già letto.
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.DELIVERED.name)
        }, "contact_id = ? AND uuid = ? AND outgoing = 1 AND state != ?", arrayOf<Any>(contactId, uuid, MessageState.READ.name))
        // Ora della prima conferma di consegna (per "Info").
        db.execSQL(
            "UPDATE messages SET delivered_at = COALESCE(delivered_at, ?) WHERE contact_id = ? AND uuid = ? AND outgoing = 1",
            arrayOf<Any>(System.currentTimeMillis(), contactId, uuid),
        )
        notifyChanged()
    }

    /** Orari di un mio messaggio (null = non ancora / non noto). */
    class MessageTimes(val created: Long, val sent: Long?, val delivered: Long?, val read: Long?)

    suspend fun messageTimes(messageId: Long): MessageTimes? = io {
        db.query("SELECT timestamp, sent_at, delivered_at, read_at FROM messages WHERE id = ? AND outgoing = 1", arrayOf(messageId)).use { c ->
            if (!c.moveToFirst()) null
            else MessageTimes(
                c.getLong(0),
                if (c.isNull(1)) null else c.getLong(1),
                if (c.isNull(2)) null else c.getLong(2),
                if (c.isNull(3)) null else c.getLong(3),
            )
        }
    }

    // ================================================================ Inoltro

    /** Destinatari possibili di un inoltro: tutti tranne i bloccati e la chat di partenza. */
    suspend fun forwardTargets(excluding: Long): List<Contact> = io {
        db.query(
            """
            SELECT * FROM contacts WHERE blocked = 0 AND id != ? AND status != ?
              AND (status != ? OR id IN (SELECT contact_id FROM chat_groups WHERE state = ?))
            """.trimIndent(),
            arrayOf<Any>(excluding, ContactStatus.GROUP_PEER.name, ContactStatus.GROUP.name, GroupState.ACTIVE.name)
        )
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
            .sortedWith(compareBy<Contact>({ !it.isVault }, { it.pinnedAt == null }, { it.name.lowercase() }))
    }

    /**
     * Inoltra messaggi (testi e file già presenti sul telefono) a un'altra chat, anche dalla o
     * verso la Cassaforte. I file vengono ricopiati cifrati con un nuovo id: la copia inoltrata è
     * indipendente dall'originale. Restituisce quanti messaggi sono stati inoltrati.
     *
     * [newCaption] ("Da Kumo", più foto scelte insieme): le copie perdono le didascalie originali e
     * la nuova va sull'ultima, nell'ordine di scelta (in chat sta sotto il gruppo di foto).
     */
    suspend fun forwardMessages(
        messageIds: Collection<Long>,
        targetContactId: Long,
        newCaption: String? = null,
    ): Int = io {
        var count = 0
        val ordered = if (newCaption != null) messageIds.toList() else messageIds.sorted()
        val caption = newCaption?.let { cleanCaption(it) }
        for ((index, id) in ordered.withIndex()) {
            val m = loadMessage(id) ?: continue
            if (!isReusable(m)) continue
            when (m.kind) {
                MessageKind.TEXT -> if (m.body.isNotBlank()) {
                    // Da un gruppo: le menzioni diventano i nomi (fuori dal gruppo i riferimenti non hanno senso).
                    // Un sondaggio inoltrato diventa testo normale (si vota solo nel suo gruppo).
                    val body = Polls.plain(if (groups.isGroup(m.contactId)) groups.plainMentions(m.contactId, m.body) else m.body)
                    insertOutgoing(targetContactId, UUID.randomUUID().toString(), MessageKind.TEXT, body, null, 0, null)
                    count++
                }
                MessageKind.FILE -> {
                    val (uuid, sha) = copyAttachment(m) ?: continue
                    val cap = when {
                        newCaption == null -> m.caption
                        index == ordered.lastIndex -> caption
                        else -> null
                    }
                    insertOutgoing(targetContactId, uuid, MessageKind.FILE, m.body, m.fileMime, m.fileSize, sha, caption = cap)
                    count++
                }
                MessageKind.EVENT -> Unit // avvisi del gruppo: non si inoltrano
            }
        }
        count
    }

    /**
     * Un file già in Kumo si può riusare (inoltrare, "Da Kumo", foto profilo) solo se è "normale":
     * mai "visualizza una volta" né a tempo (mio o ricevuto), che sono fatti per sparire, né in
     * attesa di approvazione o non scaricato.
     */
    private fun isReusable(m: Message): Boolean =
        m.state !in NOT_FORWARDABLE && !m.isViewOnce && m.expireMs == null

    /** Copia cifrata (nuovo id) dell'allegato di [m]; null = non c'è o la copia non è riuscita. */
    private fun copyAttachment(m: Message): Pair<String, ByteArray>? {
        if (!attachments.exists(m.storageKey)) return null
        val sha = shaOf(m.id) ?: return null
        val uuid = UUID.randomUUID().toString()
        val copied = runCatching {
            attachments.openInput(m.storageKey).use { input ->
                attachments.openOutput(uuid).use { input.copyTo(it, 256 * 1024) }
            }
        }.isSuccess
        if (!copied) { attachments.delete(uuid); return null }
        return uuid to sha
    }

    /**
     * Un file già in Kumo inviato come "visualizza una volta" o come messaggio a tempo (dalla
     * graffetta, "Da Kumo"). La copia inviata è indipendente: quando sparisce, l'originale resta
     * dov'era. Restituisce false se il file non si può usare.
     */
    suspend fun sendExistingFile(
        messageId: Long, targetContactId: Long, viewOnce: Boolean = false, expireMs: Long? = null, caption: String? = null,
        timedGroup: String? = null,
    ): Boolean = io {
        val m = loadMessage(messageId) ?: return@io false
        if (m.kind != MessageKind.FILE || !isReusable(m)) return@io false
        val media = m.isImage || m.isVideo
        // "Una volta" solo per foto e video, e mai nella Cassaforte (come per i file dal telefono).
        val once = viewOnce && media && !isVault(targetContactId)
        if (viewOnce && !once) return@io false
        if (expireMs != null && !media) return@io false
        val (uuid, sha) = copyAttachment(m) ?: return@io false
        insertOutgoing(
            targetContactId, uuid, MessageKind.FILE, m.body, m.fileMime, m.fileSize, sha, viewOnce = once,
            expireMs = expireMs, caption = if (once) null else cleanCaption(caption), timedGroup = timedGroup,
        )
        true
    }

    private fun shaOf(messageId: Long): ByteArray? =
        db.query("SELECT file_sha256 FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }

    // ================================================================ Foto e info dei contatti (solo locali)

    /** Tutte le immagini presenti in Kumo (chat e Cassaforte), per scegliere la foto di un contatto. */
    suspend fun allImages(): List<Message> = io {
        reusableFiles("file_mime LIKE 'image/%'")
    }

    /** Foto e video presenti in Kumo (chat e Cassaforte), per "Da Kumo" in chat. */
    suspend fun allMedia(): List<Message> = io {
        reusableFiles("(file_mime LIKE 'image/%' OR file_mime LIKE 'video/%')")
    }

    /** Documenti e video presenti in Kumo (chat e Cassaforte), per inviarli di nuovo da "Allega". */
    suspend fun allDocuments(): List<Message> = io {
        reusableFiles("(file_mime IS NULL OR (file_mime NOT LIKE 'image/%' AND file_mime NOT LIKE 'audio/%'))")
    }

    /**
     * File riutilizzabili ([isReusable], ancora presenti), dal più recente. Lo stesso contenuto
     * (ricevuto, inoltrato, reinviato: stessa impronta SHA-256) compare UNA volta sola, nella copia
     * più recente. [where] è un filtro fisso scritto qui nel codice, mai input dell'utente.
     */
    private fun reusableFiles(where: String): List<Message> {
        val seen = HashSet<java.nio.ByteBuffer>()
        return db.query(
            "SELECT * FROM messages WHERE kind = 'FILE' AND $where AND view_once = 0 AND expire_ms IS NULL " +
                "ORDER BY timestamp DESC LIMIT 600",
            emptyArray()
        ).use { c ->
            val shaCol = c.getColumnIndex("file_sha256")
            buildList {
                while (c.moveToNext()) {
                    val m = c.toMessage()
                    if (!isReusable(m) || !attachments.exists(m.storageKey)) continue
                    val sha = if (shaCol >= 0 && !c.isNull(shaCol)) c.getBlob(shaCol) else null
                    // ByteBuffer: confronta il contenuto dell'impronta, non il riferimento all'array.
                    if (sha == null || sha.isEmpty() || seen.add(java.nio.ByteBuffer.wrap(sha))) add(m)
                }
            }
        }
    }

    /**
     * Immagine già in Kumo da usare come foto (contatto o gruppo), ridotta e decifrata solo in
     * memoria, da ritagliare (vedi AvatarCropDialog). null = non leggibile.
     */
    suspend fun loadAvatarSourceFromMessage(messageId: Long): android.graphics.Bitmap? = io {
        val m = loadMessage(messageId) ?: return@io null
        // Mai da "una volta" o a tempo: la foto profilo renderebbe permanente ciò che deve sparire.
        if (m.kind != MessageKind.FILE || !isReusable(m)) return@io null
        attachments.thumbnail(m.storageKey, AVATAR_SOURCE_PX)
    }

    /** Immagine scelta dal telefono (o appena scattata) da ritagliare; l'originale non viene toccato. */
    suspend fun loadAvatarSourceFromUri(uri: Uri): android.graphics.Bitmap? = io {
        attachments.decodeUri(uri, AVATAR_SOURCE_PX)
    }

    /** Foto ritagliata: salvata cifrata come foto del contatto o del gruppo. */
    suspend fun setAvatarBitmap(contactId: Long, bmp: android.graphics.Bitmap): Boolean = io {
        replaceAvatar(contactId, bmp)
    }

    suspend fun removeAvatar(contactId: Long) = io {
        val old = loadContact(contactId)?.avatarKey ?: return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { putNull("avatar_key") }, "id = ?", arrayOf(contactId))
        attachments.delete(old)
        notifyChanged()
    }

    /**
     * Foto del gruppo da mandare ai membri: piccola (al massimo 256 px) e ricompressa finché sta
     * comodamente in un solo messaggio cifrato. null = nessuna foto.
     */
    internal fun groupPhotoJpeg(contactId: Long): ByteArray? {
        val key = loadContact(contactId)?.avatarKey ?: return null
        return compactJpeg(attachments.loadAvatar(key) ?: return null)
    }

    /** Foto ridotta (al massimo 256 px) e ricompressa finché sta comoda in un solo messaggio cifrato. */
    private fun compactJpeg(src: android.graphics.Bitmap): ByteArray? {
        val bmp = if (src.width > GROUP_PHOTO_PX) android.graphics.Bitmap.createScaledBitmap(src, GROUP_PHOTO_PX, GROUP_PHOTO_PX * src.height / src.width, true) else src
        var quality = 85
        while (true) {
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= MAX_GROUP_PHOTO_BYTES || quality <= 30) return out.toByteArray().takeIf { it.size <= MAX_GROUP_PHOTO_BYTES }
            quality -= 15
        }
    }

    // ================================================================ Foto profilo
    //
    // La mia foto (facoltativa) la scelgo solo io e, se voglio, arriva ai miei contatti; quella di
    // un contatto la sceglie solo lui. Si confronta la "versione" (ora di modifica): ogni telefono
    // tiene la più recente, così anche chi era offline la riceve al primo collegamento.

    /** Cambia a ogni modifica della mia foto o della scelta di condividerla (la UI si aggiorna). */
    val myProfileRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** La mia foto da mostrare (null = nessuna). È mia: decodificarla qui è sicuro. */
    fun myPhotoBitmap(): android.graphics.Bitmap? =
        identity.profilePhoto?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }

    val shareMyPhoto: Boolean get() = identity.shareProfilePhoto

    /** Nuova foto (già ritagliata nel cerchio): ridotta, salvata cifrata e mandata ai contatti se condivisa. */
    suspend fun setMyPhoto(bmp: android.graphics.Bitmap): Boolean = io {
        val side = minOf(bmp.width, bmp.height)
        if (side <= 0) return@io false
        val square = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        val px = MY_PHOTO_PX
        val scaled = if (side > px) android.graphics.Bitmap.createScaledBitmap(square, px, px, true) else square
        val bytes = java.io.ByteArrayOutputStream().also { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
        identity.profilePhoto = bytes
        myProfileChanged()
        true
    }

    suspend fun removeMyPhoto() = io {
        identity.profilePhoto = null
        myProfileChanged()
    }

    /** Condividere (o no) la mia foto con i contatti: spegnendo, gliela si toglie dal telefono. */
    suspend fun setShareMyPhoto(on: Boolean) = io {
        if (identity.shareProfilePhoto == on) return@io
        identity.shareProfilePhoto = on
        myProfileChanged()
    }

    private fun myProfileChanged() {
        identity.profilePhotoTs = System.currentTimeMillis()
        // Tutti i miei contatti veri devono avere la versione nuova (anche "tolta" o "non condivisa").
        db.execSQL("UPDATE contacts SET profile_push = 1 WHERE status = ? AND blocked = 0", arrayOf<Any>(ContactStatus.ACTIVE.name))
        myProfileRevision.value++
        notifyChanged()
        requestWork()
    }

    /**
     * La mia foto da mandare ai contatti: versione e JPEG piccolo. Senza foto o non condivisa: la
     * versione con null ("toglila"). Versione 0 = mai impostata: non si manda nulla.
     */
    internal fun myPhotoForSending(): Pair<Long, ByteArray?> {
        val ts = identity.profilePhotoTs
        if (ts == 0L || !identity.shareProfilePhoto) return ts to null
        val src = myPhotoBitmap() ?: return ts to null
        return ts to compactJpeg(src)
    }

    /** Il contatto si è collegato: la mia foto la confrontiamo lì, non serve più cercarlo apposta. */
    internal suspend fun profilePushDone(contactId: Long) = io {
        db.execSQL("UPDATE contacts SET profile_push = 0 WHERE id = ?", arrayOf<Any>(contactId))
    }

    /**
     * Foto profilo condivisa da un contatto ([bytes] null = tolta o non più condivisa). Si applica
     * solo se più recente di quella che ho, e solo da contatti veri (non membri di gruppo sconosciuti).
     */
    suspend fun incomingProfilePhoto(contactId: Long, ts: Long, bytes: ByteArray?) = io {
        val c = loadContact(contactId) ?: return@io
        if (c.blocked || c.status != ContactStatus.ACTIVE) return@io
        val t = ts.coerceAtMost(System.currentTimeMillis())
        if (t <= c.peerPhotoTs) return@io
        val ok = if (bytes == null) { clearAvatar(c.id); true } else setAvatarFromBytes(c.id, bytes)
        if (!ok) return@io
        db.execSQL("UPDATE contacts SET peer_photo_ts = ? WHERE id = ?", arrayOf<Any>(t, c.id))
        notifyChanged()
    }

    /** Foto del gruppo ricevuta da un admin: decodificata e salvata cifrata (ricodificata da noi). */
    internal fun setAvatarFromBytes(contactId: Long, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_GROUP_PHOTO_BYTES) return false
        // Decodificata nel processo isolato: arriva da un altro telefono senza che l'utente tocchi nulla.
        val bmp = attachments.decodeReceived(bytes, GROUP_PHOTO_PX * 2) ?: return false
        return replaceAvatar(contactId, bmp)
    }

    /** Toglie la foto (senza notificare: chi chiama decide cosa fare). */
    internal fun clearAvatar(contactId: Long) {
        val old = loadContact(contactId)?.avatarKey ?: return
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { putNull("avatar_key") }, "id = ?", arrayOf(contactId))
        attachments.delete(old)
    }

    private fun replaceAvatar(contactId: Long, bmp: android.graphics.Bitmap): Boolean {
        // Chiave nuova a ogni cambio: le schermate non mostrano mai la foto vecchia dalla cache.
        val key = "avatar_${contactId}_" + UUID.randomUUID().toString().replace("-", "").take(12)
        if (runCatching { attachments.saveAvatar(key, bmp) }.isFailure) return false
        val old = loadContact(contactId)?.avatarKey
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("avatar_key", key) }, "id = ?", arrayOf(contactId))
        old?.let(attachments::delete)
        notifyChanged()
        return true
    }

    /** Info personali sul contatto (solo mie, mai inviate). Campi vuoti eliminati. */
    suspend fun setExtraInfo(contactId: Long, fields: List<ContactField>) = updateContact(contactId) {
        val clean = fields.map { ContactField(it.label.trim().take(40), it.value.trim().take(1000)) }
            .filter { it.label.isNotBlank() || it.value.isNotBlank() }
            .take(MAX_EXTRA_FIELDS)
        if (clean.isEmpty()) putNull("extra_info") else put("extra_info", encodeFields(clean))
    }

    private fun encodeFields(list: List<ContactField>): String = org.json.JSONArray().apply {
        list.forEach { put(org.json.JSONObject().put("l", it.label).put("v", it.value)) }
    }.toString()

    private fun decodeFields(json: String?): List<ContactField> = runCatching {
        if (json.isNullOrBlank()) return emptyList()
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).map { arr.getJSONObject(it).let { o -> ContactField(o.optString("l"), o.optString("v")) } }
    }.getOrDefault(emptyList())

    // ================================================================ Messaggi modificati

    /**
     * Modifica un mio messaggio di testo. Se non era ancora partito si sostituisce e basta;
     * altrimenti il testo precedente resta nella cronologia (visibile su entrambi i telefoni) e la
     * modifica viene inviata al contatto appena raggiungibile.
     */
    suspend fun editMyMessage(messageId: Long, newText: String) = io {
        val text = newText.trim()
        require(text.isNotEmpty() && text.length <= MAX_TEXT_CHARS) { "Testo non valido" }
        val m = loadMessage(messageId) ?: return@io
        if (!m.outgoing || m.kind != MessageKind.TEXT || m.body == text) return@io
        if (groups.isGroup(m.contactId)) {
            if (!groups.isActiveGroup(m.contactId)) return@io
            val now = System.currentTimeMillis()
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("body", text)
                put("edited_at", now)
                put("edit_history", encodeHistory(m.editHistory + EditedVersion(m.body, now)))
            }, "id = ?", arrayOf(messageId))
            groups.broadcastEdit(m, text)
            notifyChanged()
            requestWork()
            return@io
        }
        if (m.state == MessageState.QUEUED || isVault(m.contactId)) {
            // Non ricevuto da nessuno (in coda, o nota della Cassaforte): niente da tracciare.
            // Il contatto non l'ha mai ricevuto: niente da tracciare.
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("body", text) },
                "id = ? AND state = ?", arrayOf<Any>(messageId, MessageState.QUEUED.name))
        } else {
            val now = System.currentTimeMillis()
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("body", text)
                put("edited_at", now)
                put("edit_history", encodeHistory(m.editHistory + EditedVersion(m.body, now)))
                put("edit_sync", 1)
            }, "id = ?", arrayOf(messageId))
            requestWork()
        }
        notifyChanged()
    }

    class PendingEdit(val messageId: Long, val uuid: String, val text: String, val editedAt: Long)

    /** Mie modifiche ancora da inviare a questo contatto. */
    suspend fun pendingEdits(contactId: Long): List<PendingEdit> = io {
        db.query(
            "SELECT id, uuid, body, edited_at FROM messages WHERE contact_id = ? AND outgoing = 1 AND edit_sync = 1 LIMIT 200",
            arrayOf(contactId)
        ).use { c -> buildList { while (c.moveToNext()) add(PendingEdit(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))) } }
    }

    /** Modifica inviata. Se nel frattempo il testo è cambiato di nuovo, resta da inviare. */
    suspend fun markEditSent(e: PendingEdit) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("edit_sync", 0) },
            "id = ? AND body = ?", arrayOf<Any>(e.messageId, e.text))
    }

    /**
     * Il contatto ha modificato un suo messaggio: nuovo testo, e il precedente resta nella
     * cronologia (così nessuno può cambiare quello che ha scritto senza lasciare traccia).
     */
    suspend fun incomingEdit(contact: Contact, uuid: String, text: String) = io {
        if (contact.blocked) return@io
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = ?",
            arrayOf<Any>(contact.id, uuid, MessageKind.TEXT.name)
        ).use { if (it.moveToFirst()) it.toMessage() else null } ?: return@io
        if (m.state == MessageState.REJECTED || m.body == text) return@io
        val now = System.currentTimeMillis()
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("body", text)
            put("edited_at", now)
            put("edit_history", encodeHistory(m.editHistory + EditedVersion(m.body, now)))
        }, "id = ?", arrayOf(m.id))
        notifyChanged()
    }

    internal fun encodeHistory(list: List<EditedVersion>): String = org.json.JSONArray().apply {
        list.takeLast(MAX_EDIT_HISTORY).forEach { put(org.json.JSONObject().put("b", it.text).put("t", it.replacedAt)) }
    }.toString()

    private fun decodeHistory(json: String?): List<EditedVersion> = runCatching {
        if (json.isNullOrBlank()) return emptyList()
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).map { arr.getJSONObject(it).let { o -> EditedVersion(o.getString("b"), o.getLong("t")) } }
    }.getOrDefault(emptyList())

    // ================================================================ Reazioni

    /**
     * La mia reazione a un messaggio ([emoji] = null la toglie). Viene inviata al contatto appena
     * raggiungibile (reaction_sync = 1).
     */
    suspend fun setMyReaction(messageId: Long, emoji: String?) = io {
        val m = loadMessage(messageId) ?: return@io
        if (groups.isGroup(m.contactId)) {
            // Gruppo: la reazione va subito in coda per tutti i membri.
            if (!groups.isActiveGroup(m.contactId)) return@io
            val clean = emoji?.takeIf { it.isNotBlank() }
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("my_reaction", clean) }, "id = ?", arrayOf(messageId))
            groups.broadcastReaction(m, clean)
            notifyChanged()
            requestWork()
            return@io
        }
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("my_reaction", emoji?.takeIf { it.isNotBlank() })
            put("reaction_sync", 1)
        }, "id = ? AND state NOT IN (?, ?)", arrayOf<Any>(messageId, MessageState.PENDING_APPROVAL.name, MessageState.REJECTED.name))
        notifyChanged()
        requestWork()
    }

    class PendingReaction(val messageId: Long, val uuid: String, val emoji: String?)

    /** Mie reazioni ancora da inviare a questo contatto. */
    suspend fun pendingReactions(contactId: Long): List<PendingReaction> = io {
        db.query(
            "SELECT id, uuid, my_reaction FROM messages WHERE contact_id = ? AND reaction_sync = 1 LIMIT 200",
            arrayOf(contactId)
        ).use { c -> buildList { while (c.moveToNext()) add(PendingReaction(c.getLong(0), c.getString(1), if (c.isNull(2)) null else c.getString(2))) } }
    }

    /** Reazione inviata. Se nel frattempo l'utente l'ha cambiata, resta da inviare. */
    suspend fun markReactionSent(r: PendingReaction) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("reaction_sync", 0) },
            "id = ? AND COALESCE(my_reaction, '') = ?", arrayOf<Any>(r.messageId, r.emoji.orEmpty()))
    }

    /** Una reazione e chi l'ha messa ([name] null = io). */
    class ReactionEntry(val name: String?, val emoji: String)

    /** Chi ha reagito a un messaggio e con cosa (la mia per prima). */
    suspend fun reactionDetails(messageId: Long): List<ReactionEntry> = io {
        val m = loadMessage(messageId) ?: return@io emptyList()
        val mine = listOfNotNull(m.myReaction?.let { ReactionEntry(null, it) })
        val others = if (groups.isGroup(m.contactId)) {
            db.query(
                "SELECT c.name, r.emoji FROM group_reactions r JOIN contacts c ON c.id = r.peer_id WHERE r.message_id = ? ORDER BY c.name COLLATE NOCASE",
                arrayOf(messageId)
            ).use { c -> buildList { while (c.moveToNext()) add(ReactionEntry(c.getString(0), c.getString(1))) } }
        } else {
            val name = loadContact(m.contactId)?.name
            listOfNotNull(m.theirReaction?.let { ReactionEntry(name ?: "?", it) })
        }
        mine + others
    }

    /** Il contatto ha reagito (o tolto la reazione) a un messaggio della chat. */
    suspend fun incomingReaction(contact: Contact, uuid: String, emoji: String?) = io {
        if (contact.blocked) return@io
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("their_reaction", emoji)
        }, "contact_id = ? AND uuid = ? AND state NOT IN (?, ?)",
            arrayOf<Any>(contact.id, uuid, MessageState.PENDING_APPROVAL.name, MessageState.REJECTED.name))
        notifyChanged()
    }

    // ================================================================ Conferme di lettura

    /** Messaggi ricevuti da un contatto e non ancora visti (inclusi quelli da accettare). */
    suspend fun unreadCount(contactId: Long): Int = io { countUnread(contactId) }

    private fun countUnread(contactId: Long): Int =
        db.query(
            "SELECT COUNT(*) FROM messages WHERE contact_id = ? AND outgoing = 0 AND seen = 0 AND hidden = 0 AND state IN (?, ?, ?, ?, ?, ?)",
            arrayOf<Any>(
                contactId, MessageState.RECEIVED.name, MessageState.PENDING_APPROVAL.name,
                MessageState.OFFERED.name, MessageState.REQUESTED.name, MessageState.RECEIVING.name,
                MessageState.NO_SPACE.name,
            )
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /**
     * La chat è aperta sullo schermo: i messaggi ricevuti (e accettati) diventano "visti".
     * Con [sendReceipts] la conferma viene messa in coda per il mittente (seen = 1), altrimenti
     * vengono solo segnati come gestiti (seen = 2) e il mittente non saprà nulla.
     */
    suspend fun markChatSeen(contactId: Long, receiptsEnabled: Boolean) = io {
        // Nei gruppi la conferma va a ciascun autore (coda dei gruppi): qui i messaggi sono solo gestiti.
        val group = groups.isGroup(contactId)
        if (group && receiptsEnabled) groups.queueReadReceipts(contactId)
        val sendReceipts = receiptsEnabled && !group
        val rows = db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("seen", if (sendReceipts) 1 else 2)
        }, "contact_id = ? AND outgoing = 0 AND seen = 0 AND hidden = 0 AND state IN (?, ?, ?, ?, ?)", arrayOf<Any>(
            contactId, MessageState.RECEIVED.name, MessageState.OFFERED.name, MessageState.REQUESTED.name,
            MessageState.RECEIVING.name, MessageState.NO_SPACE.name,
        ))
        val timers = startReadTimers(contactId)
        if (rows > 0 || timers > 0) {
            // Senza questo la lista chat continuerebbe a mostrare la pallina dei non letti
            // tornando indietro (si aggiornava solo al cambiamento successivo).
            notifyChanged()
            if (rows > 0 && receiptsEnabled) requestWork()
        }
    }

    /**
     * Miei messaggi a tempo appena letti (conferma di lettura): anche la mia copia comincia il conto
     * alla rovescia, così sparisce da tutti i telefoni più o meno insieme.
     */
    internal fun startSenderTimers(where: String, args: Array<Any>, now: Long) {
        db.execSQL(
            "UPDATE messages SET expires_at = ? + expire_ms WHERE outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL AND $where",
            arrayOf<Any>(now, *args),
        )
        shareGroupTimers()
    }

    /**
     * Foto/video a tempo inviati insieme ([Message.timedGroup]): appena uno ha il suo timer, tutti
     * gli altri dello stesso gruppo (stessa chat, stessa direzione e, nei gruppi, stesso autore)
     * prendono la STESSA scadenza: spariscono insieme, contati dalla lettura del primo. Vale anche
     * per un elemento arrivato dopo (ancora in scaricamento quando il primo è stato visto).
     */
    internal fun shareGroupTimers() {
        db.execSQL(
            """
            UPDATE messages SET expires_at = (
                SELECT MIN(s.expires_at) FROM messages s
                WHERE s.contact_id = messages.contact_id AND s.outgoing = messages.outgoing
                  AND s.timed_group = messages.timed_group
                  AND COALESCE(s.sender_id, 0) = COALESCE(messages.sender_id, 0)
                  AND s.expires_at IS NOT NULL
            )
            WHERE timed_group IS NOT NULL AND expire_ms IS NOT NULL AND expires_at IS NULL AND EXISTS (
                SELECT 1 FROM messages s
                WHERE s.contact_id = messages.contact_id AND s.outgoing = messages.outgoing
                  AND s.timed_group = messages.timed_group
                  AND COALESCE(s.sender_id, 0) = COALESCE(messages.sender_id, 0)
                  AND s.expires_at IS NOT NULL
            )
            """.trimIndent(),
            emptyArray<Any>(),
        )
    }

    /**
     * Messaggi a tempo ricevuti: il conto alla rovescia parte quando li ho visti, cioè con la chat
     * aperta. Un file conta come visto solo quando è arrivato del tutto (prima non c'è nulla da
     * vedere); un "visualizza una volta" ancora da aprire aspetta. Restituisce quanti ne ha avviati.
     */
    internal fun startReadTimers(contactId: Long): Int {
        val now = System.currentTimeMillis()
        val pending = db.query(
            "SELECT id, expire_ms FROM messages WHERE contact_id = ? AND outgoing = 0 AND expire_ms IS NOT NULL " +
                "AND expires_at IS NULL AND hidden = 0 AND view_once != 1 AND state = ?",
            arrayOf<Any>(contactId, MessageState.RECEIVED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) } }
        pending.forEach { (id, ms) ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("expires_at", now + ms) }, "id = ?", arrayOf(id))
        }
        // Foto/video inviati insieme: il primo visto fa partire il timer di tutti.
        if (pending.isNotEmpty()) shareGroupTimers()
        return pending.size
    }


    /** Id dei messaggi visti la cui conferma di lettura non è ancora stata inviata. */
    suspend fun pendingReadReceipts(contactId: Long): List<String> = io {
        db.query(
            "SELECT uuid FROM messages WHERE contact_id = ? AND outgoing = 0 AND seen = 1 LIMIT 500", arrayOf(contactId)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    suspend fun markReceiptsSent(contactId: Long, uuids: List<String>) = io {
        uuids.chunked(200).forEach { chunk ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("seen", 2) },
                "contact_id = ? AND outgoing = 0 AND uuid IN (${chunk.joinToString(",") { "?" }})",
                arrayOf<Any>(contactId, *chunk.toTypedArray()))
        }
    }

    /** Il contatto ha letto questi messaggi: doppia spunta. */
    suspend fun markRead(contactId: Long, uuids: List<String>) = io {
        val now = System.currentTimeMillis()
        uuids.chunked(200).forEach { chunk ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.READ.name)
            }, "contact_id = ? AND outgoing = 1 AND uuid IN (${chunk.joinToString(",") { "?" }})",
                arrayOf<Any>(contactId, *chunk.toTypedArray()))
            // Letto implica consegnato: se la conferma di consegna non era arrivata, stessa ora.
            db.execSQL(
                "UPDATE messages SET read_at = COALESCE(read_at, ?), delivered_at = COALESCE(delivered_at, ?) " +
                    "WHERE contact_id = ? AND outgoing = 1 AND uuid IN (${chunk.joinToString(",") { "?" }})",
                arrayOf<Any>(now, now, contactId, *chunk.toTypedArray()),
            )
            startSenderTimers("contact_id = ? AND uuid IN (${chunk.joinToString(",") { "?" }})", arrayOf<Any>(contactId, *chunk.toTypedArray()), now)
        }
        notifyChanged()
    }

    suspend fun setTransferred(messageId: Long, bytes: Long) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("transferred", bytes) },
            "id = ?", arrayOf(messageId))
        notifyChanged()
    }

    /** Salva un testo in arrivo. Restituisce null se era un duplicato (già ricevuto). */
    suspend fun incomingText(contact: Contact, uuid: String, body: String, replyTo: String? = null, expireMs: Long? = null): Message? = io {
        // Già ricevuto, oppure eliminato "per tutti" dall'autore prima che arrivasse.
        if (contact.blocked || messageExists(contact.id, uuid) || isTombstoned(contact.id, uuid)) return@io null
        unarchive(contact.id)
        val id = db.insert("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            putExpiry(expireMs)
            put("uuid", uuid)
            put("contact_id", contact.id)
            put("outgoing", 0)
            put("kind", MessageKind.TEXT.name)
            put("body", body)
            put("timestamp", System.currentTimeMillis())
            put("state", incomingState(contact).name)
            put("reply_to", replyTo?.takeIf(Sanitize::isValidId))
        })
        notifyChanged()
        loadMessage(id)
    }

    /**
     * Annuncio di un file (senza contenuto). Restituisce il messaggio creato, oppure null se era
     * un duplicato. Stato iniziale:
     * - contatto non fidato → PENDING_APPROVAL (il download parte solo dopo l'accettazione)
     * - download automatico attivo per quel tipo → REQUESTED (verrà chiesto subito)
     * - altrimenti → OFFERED (bottone "Scarica")
     */
    suspend fun incomingFileOffer(
        contact: Contact, uuid: String, name: String, mime: String, size: Long, sha256: ByteArray, autoDownload: Boolean,
        replyTo: String? = null, expireMs: Long? = null, viewOnce: Boolean = false, caption: String? = null,
        timedGroup: String? = null,
    ): Message? = io {
        if (contact.blocked || messageExists(contact.id, uuid) || isTombstoned(contact.id, uuid)) return@io null
        unarchive(contact.id)
        val state = when {
            !contact.autoAccept -> MessageState.PENDING_APPROVAL
            // "Visualizza una volta": si scarica sempre (si apre una volta sola, dentro Kumo).
            autoDownload || viewOnce -> MessageState.REQUESTED
            else -> MessageState.OFFERED
        }
        val id = db.insert("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            putExpiry(expireMs)
            putTimedGroup(expireMs, timedGroup)
            cleanCaption(caption)?.let { put("caption", it) }
            // "Visualizza una volta" vale qualunque sia il tipo dedotto: non deve mai finire tra i file normali.
            if (viewOnce) put("view_once", 1)
            // Scaricamento automatico: il messaggio compare (e si notifica) solo quando il file è arrivato.
            if (state == MessageState.REQUESTED) put("hidden", 1)
            put("uuid", uuid)
            put("contact_id", contact.id)
            put("outgoing", 0)
            put("kind", MessageKind.FILE.name)
            put("body", name.take(120))
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha256)
            put("timestamp", System.currentTimeMillis())
            put("state", state.name)
            put("reply_to", replyTo?.takeIf(Sanitize::isValidId))
        })
        // Arrivato dopo che il primo del suo gruppo è stato visto: stessa scadenza degli altri.
        if (timedGroup != null) shareGroupTimers()
        notifyChanged()
        loadMessage(id)
    }

    /** [gid] = id del gruppo se il file è stato inviato in un gruppo. */
    class DownloadRequest(val messageId: Long, val uuid: String, val size: Long, val gid: ByteArray? = null)

    /** File da chiedere al mittente (download richiesto, non ancora arrivato). */
    suspend fun downloadRequests(contactId: Long): List<DownloadRequest> = io {
        db.query(
            "SELECT id, uuid, file_size FROM messages WHERE contact_id = ? AND outgoing = 0 AND state = ?",
            arrayOf<Any>(contactId, MessageState.REQUESTED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(DownloadRequest(c.getLong(0), c.getString(1), c.getLong(2))) } }
    }

    /** Non c'è spazio per questo file: resta da scaricare e non viene più chiesto in automatico. */
    suspend fun markNoSpace(messageId: Long) = io {
        fileUuids("id = ?", arrayOf(messageId)).forEach(attachments::delete)
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.NO_SPACE.name)
            put("transferred", 0)
            put("hidden", 0) // l'utente deve vederlo per liberare spazio e riprovare
        }, "id = ?", arrayOf(messageId))
        notifyChanged()
    }

    // ================================================================ Spazio occupato

    /** Spazio usato da Kumo: allegati realmente presenti su disco, per chat e per categoria. */
    suspend fun storageStats(): StorageStats = io {
        val names = db.query("SELECT id, name FROM contacts", emptyArray())
            .use { c -> buildMap { while (c.moveToNext()) put(c.getLong(0), c.getString(1)) } }
        val perChat = mutableMapOf<Long, MutableMap<MediaCategory, Long>>()
        db.query("SELECT uuid, contact_id, outgoing, file_mime FROM messages WHERE kind = 'FILE'", emptyArray()).use { c ->
            while (c.moveToNext()) {
                val size = attachments.sizeOf(storageKey(c.getString(0), c.getLong(1), c.getLong(2) == 1L))
                if (size <= 0) continue
                val bucket = perChat.getOrPut(c.getLong(1)) { mutableMapOf() }
                val cat = MediaCategory.of(if (c.isNull(3)) null else c.getString(3))
                bucket[cat] = (bucket[cat] ?: 0L) + size
            }
        }
        val chats = perChat.map { (id, bytes) -> ChatStorage(id, names[id], bytes) }
            .sortedByDescending { it.total }
        val perCategory = MediaCategory.entries.associateWith { cat -> chats.sumOf { it.bytes[cat] ?: 0L } }
        StorageStats(
            mediaBytes = perCategory.values.sum(),
            databaseBytes = database.sizeOnDisk(),
            freeBytes = attachments.freeSpace(),
            totalBytes = attachments.totalSpace(),
            perCategory = perCategory,
            perChat = chats,
        )
    }

    /**
     * Elimina gli allegati che corrispondono ai filtri (null = nessun filtro) e i relativi messaggi.
     * Restituisce quanti messaggi sono stati eliminati e i byte liberati.
     */
    suspend fun deleteMedia(contactId: Long?, category: MediaCategory?, olderThan: Long?): Pair<Int, Long> = io {
        val rows = db.query(
            "SELECT id, uuid, contact_id, outgoing, file_mime, timestamp FROM messages WHERE kind = 'FILE' AND state != ?",
            arrayOf<Any>(MessageState.RECEIVING.name)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (contactId != null && c.getLong(2) != contactId) continue
                    if (category != null && MediaCategory.of(if (c.isNull(4)) null else c.getString(4)) != category) continue
                    if (olderThan != null && c.getLong(5) >= olderThan) continue
                    add(c.getLong(0) to storageKey(c.getString(1), c.getLong(2), c.getLong(3) == 1L))
                }
            }
        }
        var freed = 0L
        rows.forEach { (id, key) ->
            freed += attachments.sizeOf(key)
            attachments.delete(key)
            db.delete("messages", "id = ?", arrayOf(id))
        }
        notifyChanged()
        rows.size to freed
    }

    /** Un nostro file inviato a [contactId], per servire una sua richiesta di download. */
    suspend fun outgoingFile(contactId: Long, uuid: String): Message? = io {
        db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND kind = 'FILE'",
            arrayOf<Any>(contactId, uuid)
        ).use { if (it.moveToFirst()) it.toMessage() else null }
    }

    /** Esito di [beginIncomingFile]: id del messaggio e se il file era stato annunciato prima. */
    class IncomingFileSlot(val messageId: Long, val fromOffer: Boolean)

    /**
     * Prepara la ricezione del contenuto di un file. Restituisce null se i dati vanno scartati
     * (già ricevuto, non richiesto o non ancora accettato dall'utente).
     */
    suspend fun beginIncomingFile(
        contact: Contact, uuid: String, name: String, mime: String, size: Long, sha256: ByteArray,
    ): IncomingFileSlot? = io {
        if (contact.blocked) return@io null
        val existing = db.query(
            "SELECT id, state, file_size, file_sha256 FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0",
            arrayOf<Any>(contact.id, uuid)
        ).use { if (it.moveToFirst()) arrayOf<Any?>(it.getLong(0), it.getString(1), it.getLong(2), it.getBlob(3)) else null }
        if (existing != null) {
            val id = existing[0] as Long
            val state = existing[1] as String
            // Solo file annunciati E richiesti (o un trasferimento interrotto) possono arrivare.
            if (state != MessageState.REQUESTED.name && state != MessageState.RECEIVING.name) return@io null
            // Il contenuto deve corrispondere esattamente all'annuncio.
            if (existing[2] as Long != size || !(existing[3] as ByteArray?).contentEquals(sha256)) return@io null
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.RECEIVING.name)
                put("transferred", 0)
            }, "id = ?", arrayOf(id))
            notifyChanged()
            return@io IncomingFileSlot(id, fromOffer = true)
        }
        if (isTombstoned(contact.id, uuid)) return@io null // eliminato "per tutti" dall'autore
        val id = db.insert("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("uuid", uuid)
            put("contact_id", contact.id)
            put("outgoing", 0)
            put("kind", MessageKind.FILE.name)
            put("body", name.take(120))
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha256)
            put("timestamp", System.currentTimeMillis())
            put("state", MessageState.RECEIVING.name)
        })
        notifyChanged()
        IncomingFileSlot(id, fromOffer = false)
    }

    /** Messaggio ancora nascosto (file in scaricamento automatico non ancora arrivato)? */
    suspend fun isHidden(messageId: Long): Boolean = io {
        db.query("SELECT hidden FROM messages WHERE id = ?", arrayOf(messageId))
            .use { it.moveToFirst() && it.getLong(0) == 1L }
    }

    /** File arrivato e verificato. Se era stato annunciato, l'utente l'aveva già accettato. */
    suspend fun completeIncomingFile(contact: Contact, slot: IncomingFileSlot): Message? = io {
        val wasHidden = loadMessage(slot.messageId)?.takeIf { it.hidden }
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("hidden", 0) // ora si può aprire: compare nella chat
            if (wasHidden != null) {
                // Compare ora: in fondo alla chat (non in mezzo a messaggi già letti) e, se è a tempo,
                // il conto alla rovescia parte da adesso, non da quando era solo annunciato.
                // (Se è a tempo, il conto alla rovescia parte quando lo vedo: vedi startReadTimers.)
                put("timestamp", System.currentTimeMillis())
            }
            put("state", (if (slot.fromOffer) MessageState.RECEIVED else incomingState(contact)).name)
        }, "id = ?", arrayOf(slot.messageId))
        notifyChanged()
        loadMessage(slot.messageId)
    }

    /**
     * Trasferimento interrotto o file non valido: dati parziali cancellati. Un file annunciato
     * torna "richiesto" e verrà chiesto di nuovo alla prossima connessione.
     */
    suspend fun abortIncomingFile(slot: IncomingFileSlot) = io {
        // Solo un trasferimento ancora in corso: un file già arrivato e verificato non si tocca mai.
        val receiving = db.query("SELECT state FROM messages WHERE id = ?", arrayOf(slot.messageId))
            .use { it.moveToFirst() && it.getString(0) == MessageState.RECEIVING.name }
        if (!receiving) return@io
        fileUuids("id = ?", arrayOf(slot.messageId)).forEach(attachments::delete)
        if (slot.fromOffer) {
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.REQUESTED.name)
                put("transferred", 0)
            }, "id = ?", arrayOf(slot.messageId))
        } else {
            db.delete("messages", "id = ?", arrayOf(slot.messageId))
        }
        notifyChanged()
    }

    // ================================================================ Dati demo (solo debug)

    /**
     * SOLO BUILD DI DEBUG: aggiunge chat di fantasia (vedi [DemoData]) per gli screenshot di
     * Google Play. In release non fa nulla (e R8 elimina il codice). I contatti demo hanno chiavi
     * casuali e nessun messaggio in coda: non vengono mai contattati.
     */
    suspend fun seedDemoData(italian: Boolean) = io {
        if (!com.example.tuio.BuildConfig.DEBUG) return@io
        val now = System.currentTimeMillis()
        val minute = 60_000L
        for (chat in DemoData.chats(italian)) {
            val oldest = chat.messages.maxOfOrNull { it.minutesAgo } ?: 30
            val contactId = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("name", chat.name)
                put("public_key", ByteArray(32).also(random::nextBytes))
                put("onion_key", ByteArray(32).also(random::nextBytes))
                put("mode", chat.mode.name)
                put("verification", chat.verification.name)
                put("auto_accept", if (chat.status == ContactStatus.ACTIVE) 1 else 0)
                put("status", chat.status.name)
                put("created_at", now - (oldest + 60) * minute)
                if (chat.status == ContactStatus.INVITED) put("invite_token", ByteArray(Invite.TOKEN_LEN).also(random::nextBytes))
                chat.lastSeenMinutesAgo?.let { put("last_seen", now - it * minute) }
            })
            for (m in chat.messages) {
                val uuid = UUID.randomUUID().toString()
                val file: Triple<String, String, ByteArray>? = when {
                    m.photo != null -> Triple("IMG_${m.photo + 1024}.jpg", "image/jpeg", DemoData.photo(m.photo))
                    m.fileName != null -> Triple(m.fileName, "application/pdf", DemoData.document())
                    else -> null
                }
                file?.let { (_, _, bytes) ->
                    attachments.openOutput(storageKey(uuid, contactId, m.outgoing)).use { it.write(bytes) }
                }
                db.insert("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                    put("uuid", uuid)
                    put("contact_id", contactId)
                    put("outgoing", if (m.outgoing) 1 else 0)
                    put("kind", (if (file != null) MessageKind.FILE else MessageKind.TEXT).name)
                    put("body", file?.first ?: m.text.orEmpty())
                    if (file != null) {
                        put("file_mime", file.second)
                        put("file_size", file.third.size.toLong())
                        put("transferred", file.third.size.toLong())
                        put("file_sha256", java.security.MessageDigest.getInstance("SHA-256").digest(file.third))
                    }
                    put("timestamp", now - m.minutesAgo * minute)
                    put("state", m.state.name)
                    put("seen", if (m.unread) 0 else 2)
                    put("my_reaction", m.myReaction)
                    put("their_reaction", m.theirReaction)
                })
            }
        }
        notifyChanged()
    }

    // ================================================================ Interni

    /**
     * Un nuovo messaggio riporta la chat nell'elenco principale, per non perderlo.
     * MAI per un contatto bloccato: la sua chat archiviata resta nascosta (controllo ripetuto qui
     * nel database, anche se un blocco arrivasse proprio mentre il messaggio è in elaborazione).
     */
    internal fun unarchive(contactId: Long) {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("archived", 0) },
            "id = ? AND archived = 1 AND blocked = 0", arrayOf(contactId))
    }

    private fun incomingState(contact: Contact) =
        if (contact.autoAccept) MessageState.RECEIVED else MessageState.PENDING_APPROVAL

    private fun insertOutgoing(
        contactId: Long, uuid: String, kind: MessageKind, body: String, mime: String?, size: Long, sha: ByteArray?,
        replyTo: String? = null, viewOnce: Boolean = false, expireMs: Long? = null, caption: String? = null,
        timedGroup: String? = null,
    ) {
        // Nella Cassaforte non si invia nulla: la nota è subito "salvata", niente coda.
        val vault = isVault(contactId)
        val group = groups.isGroup(contactId)
        // Gruppo lasciato (o da cui sono stato rimosso): non si scrive più.
        check(!group || groups.isActiveGroup(contactId)) { "Gruppo non attivo" }
        // Messaggio a tempo (scelto per QUESTO messaggio): sparirà da tutti i telefoni. Il conto alla
        // rovescia parte quando è letto (anche qui: alla conferma di lettura, vedi markRead).
        val timer = if (vault) null else expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS }
        val messageId = db.insert("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            timer?.let { put("expire_ms", it) }
            putTimedGroup(timer, timedGroup)
            caption?.let { put("caption", it) }
            if (viewOnce) put("view_once", 1)
            put("uuid", uuid)
            put("contact_id", contactId)
            put("outgoing", 1)
            put("kind", kind.name)
            put("body", body)
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha)
            put("timestamp", System.currentTimeMillis())
            put("state", (if (vault) MessageState.SENT else MessageState.QUEUED).name)
            put("reply_to", replyTo?.takeIf(Sanitize::isValidId))
        })
        if (group) groups.fanOut(contactId, messageId)
        notifyChanged()
        if (!vault) requestWork(if (group) null else contactId)
    }

    /** Hash SHA-256 di un file in uscita (per l'header di trasferimento). */
    suspend fun fileSha256(messageId: Long): ByteArray? = io {
        db.query("SELECT file_sha256 FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }
    }

    /** SHA-256 atteso di un file in arrivo. */
    suspend fun expectedSha256(messageId: Long): ByteArray? = fileSha256(messageId)

    /** Chiavi d'archivio degli allegati che corrispondono al filtro (per cancellarli dal disco). */
    private fun fileUuids(where: String, args: Array<Any>): List<String> =
        db.query("SELECT uuid, contact_id, outgoing FROM messages WHERE kind = 'FILE' AND $where", args)
            .use { c -> buildList { while (c.moveToNext()) add(storageKey(c.getString(0), c.getLong(1), c.getLong(2) == 1L)) } }

    /**
     * File in arrivo in scaricamento automatico, ancora nascosto: per chi l'ha mandato non è
     * "consegnato" finché non è completo (qui non si vede ancora nulla).
     */
    internal fun isAwaitingFile(chatId: Long, uuid: String): Boolean =
        db.query(
            "SELECT 1 FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'FILE' AND hidden = 1",
            arrayOf<Any>(chatId, uuid)
        ).use { it.moveToFirst() }

    suspend fun awaitingFile(contactId: Long, uuid: String): Boolean = io { isAwaitingFile(contactId, uuid) }

    /**
     * Avviso di sistema nella chat di un gruppo (vedi [GroupEvent]): solo su questo telefono, già
     * "visto" (niente pallina dei non letti né conferme di lettura). [actor] null = io.
     */
    /** Avviso di una chiamata nella chat (vedi [GroupEvent.CALL_DONE]). */
    suspend fun addCallEvent(contactId: Long, type: String, extra: String?) = io {
        insertGroupEvent(contactId, type, null, extra)
        notifyChanged()
    }

    internal fun insertGroupEvent(groupId: Long, type: String, actor: String?, extra: String? = null, timestamp: Long? = null) {
        db.insert("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("uuid", UUID.randomUUID().toString())
            put("contact_id", groupId)
            put("outgoing", 0)
            put("kind", MessageKind.EVENT.name)
            put("body", GroupEvent.encode(type, actor, extra))
            // [timestamp] = al posto del messaggio eliminato, non in fondo alla chat.
            put("timestamp", timestamp ?: System.currentTimeMillis())
            put("state", MessageState.RECEIVED.name)
            put("seen", 2)
        })
    }

    internal fun messageExists(contactId: Long, uuid: String) =
        db.query("SELECT 1 FROM messages WHERE contact_id = ? AND uuid = ?", arrayOf<Any>(contactId, uuid))
            .use { it.moveToFirst() }

    private fun setState(id: Long, state: MessageState) {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", state.name)
        }, "id = ?", arrayOf(id))
    }

    private suspend fun updateContact(id: Long, block: ContentValues.() -> Unit) = io {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply(block), "id = ?", arrayOf(id))
        notifyChanged()
    }

    internal fun findContactIdByKey(key: ByteArray): Long? =
        db.query("SELECT id FROM contacts WHERE public_key = ?", arrayOf(key))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    internal fun loadContact(id: Long): Contact? =
        db.query("SELECT * FROM contacts WHERE id = ?", arrayOf(id))
            .use { if (it.moveToFirst()) it.toContact() else null }

    internal fun loadMessage(id: Long): Message? =
        db.query("SELECT * FROM messages WHERE id = ?", arrayOf(id))
            .use { if (it.moveToFirst()) it.toMessage() else null }

    private fun loadMessages(contactId: Long): List<Message> {
        // Sempre in ordine di ora (quella mostrata nella bolla): la conversazione si legge di seguito.
        // A parità di ora, nei gruppi decide la catena (contatore, poi id: uguale su tutti i telefoni).
        val order = if (groups.isGroup(contactId)) "timestamp, COALESCE(lamport, 0), uuid" else "timestamp, id"
        // I messaggi a tempo scaduti spariscono subito dalla chat (la pulizia vera li cancella poco dopo).
        val list = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND state != ? AND hidden = 0 AND (expires_at IS NULL OR expires_at > ?) ORDER BY $order",
            arrayOf<Any>(contactId, MessageState.REJECTED.name, System.currentTimeMillis())
        ).use { c -> buildList { while (c.moveToNext()) add(c.toMessage()) } }
        if (list.none { it.replyTo != null }) return list
        // Risposte: il messaggio citato si cerca nella stessa chat (stesso id su entrambi i telefoni).
        // Uno ancora da accettare non si mostra nella citazione (il contenuto resta nascosto).
        val byUuid = list.associateBy { it.uuid }
        return list.map { m ->
            val q = m.replyTo?.let(byUuid::get)?.takeIf { it.state != MessageState.PENDING_APPROVAL } ?: return@map m
            m.copy(quoted = q)
        }
    }

    private fun loadChats(archived: Boolean): List<ChatSummary> {
        // La Cassaforte non è una chat: si apre dal suo pulsante, mai dalla lista. I membri dei
        // gruppi che non sono miei contatti non hanno una chat.
        val contacts = db.query(
            "SELECT * FROM contacts WHERE archived = ? AND status NOT IN (?, ?) ORDER BY name COLLATE NOCASE",
            arrayOf<Any>(if (archived) 1 else 0, ContactStatus.VAULT.name, ContactStatus.GROUP_PEER.name)
        )
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
        return contacts.map { contact ->
            val last = db.query(
                "SELECT * FROM messages WHERE contact_id = ? AND state != ? AND hidden = 0 AND (expires_at IS NULL OR expires_at > ?) ORDER BY timestamp DESC, id DESC LIMIT 1",
                arrayOf<Any>(contact.id, MessageState.REJECTED.name, System.currentTimeMillis())
            ).use { if (it.moveToFirst()) it.toMessage() else null }
                // Gruppi: le menzioni nell'anteprima con i nomi scelti da me.
                ?.let { m -> if (contact.isGroup && m.kind == MessageKind.TEXT) m.copy(body = groups.plainMentions(contact.id, m.body)) else m }
            val pending = db.query(
                "SELECT COUNT(*) FROM messages WHERE contact_id = ? AND state = ?",
                arrayOf<Any>(contact.id, MessageState.PENDING_APPROVAL.name)
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            ChatSummary(contact, last, pending, countUnread(contact.id), oldestQueued(contact.id))
        }.sortedWith(
            // Prima le fissate (nell'ordine in cui sono state fissate), poi le altre dalla più recente.
            compareBy<ChatSummary> { it.contact.pinnedAt == null }
                .thenBy { it.contact.pinnedAt ?: 0L }
                .thenByDescending { it.lastMessage?.timestamp ?: it.contact.createdAt }
        )
    }

    internal fun notifyChanged() {
        changes.value++
    }

    internal suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun Cursor.idx(col: String) = getColumnIndexOrThrow(col)
    private fun Cursor.str(col: String) = getString(idx(col))
    private fun Cursor.strOrNull(col: String) = idx(col).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.long(col: String) = getLong(idx(col))
    private fun Cursor.longOrNull(col: String) = idx(col).let { if (isNull(it)) null else getLong(it) }
    private fun Cursor.blobOrNull(col: String) = idx(col).let { if (isNull(it)) null else getBlob(it) }

    internal fun Cursor.toContact() = Contact(
        id = long("id"),
        name = str("name"),
        phone = strOrNull("phone"),
        publicKey = getBlob(idx("public_key")),
        onionKey = getBlob(idx("onion_key")),
        mode = ConnectionMode.valueOf(str("mode")),
        verification = VerificationMethod.valueOf(str("verification")),
        autoAccept = long("auto_accept") == 1L,
        status = ContactStatus.valueOf(str("status")),
        createdAt = long("created_at"),
        inviteToken = blobOrNull("invite_token"),
        directEndpoints = strOrNull("direct_endpoints")?.split(',')?.filter { it.isNotBlank() }.orEmpty(),
        lastSeen = idx("last_seen").let { if (isNull(it)) null else getLong(it) },
        refusedAt = idx("refused_at").let { if (isNull(it)) null else getLong(it) },
        blocked = long("blocked") == 1L,
        archived = long("archived") == 1L,
        pinnedAt = idx("pinned_at").let { if (isNull(it)) null else getLong(it) },
        avatarKey = strOrNull("avatar_key"),
        extraInfo = decodeFields(strOrNull("extra_info")),
        disappearMs = longOrNull("disappear_ms")?.takeIf { it > 0 },
        disappearBy = strOrNull("disappear_by"),
        mutedUntil = longOrNull("muted_until"),
        pinnedMessage = strOrNull("pinned_msg"),
        callsDisabled = longOrNull("calls_disabled") == 1L,
        peerPhotoTs = longOrNull("peer_photo_ts") ?: 0L,
        twinId = longOrNull("twin_id"),
        twinOffer = strOrNull("twin_offer"),
    )

    internal fun Cursor.toMessage() = Message(
        id = long("id"),
        uuid = str("uuid"),
        contactId = long("contact_id"),
        outgoing = long("outgoing") == 1L,
        kind = MessageKind.valueOf(str("kind")),
        body = str("body"),
        fileMime = strOrNull("file_mime"),
        fileSize = long("file_size"),
        transferred = long("transferred"),
        timestamp = long("timestamp"),
        state = MessageState.valueOf(str("state")),
        myReaction = strOrNull("my_reaction"),
        theirReaction = strOrNull("their_reaction"),
        editedAt = idx("edited_at").let { if (isNull(it)) null else getLong(it) },
        editHistory = decodeHistory(strOrNull("edit_history")),
        senderId = idx("sender_id").let { if (isNull(it)) null else getLong(it) },
        senderName = strOrNull("sender_name"),
        replyTo = strOrNull("reply_to"),
        unread = long("outgoing") == 0L && long("seen") == 0L,
        expireMs = longOrNull("expire_ms"),
        expiresAt = longOrNull("expires_at"),
        viewOnce = long("view_once").toInt(),
        starred = long("starred") == 1L,
        hidden = getColumnIndex("hidden").let { it >= 0 && getLong(it) == 1L },
        caption = strOrNull("caption")?.takeIf { it.isNotBlank() },
        timedGroup = getColumnIndex("timed_group").let { if (it < 0 || isNull(it)) null else getString(it) },
    )

    companion object {
        /** Didascalia di una foto/video/file: al massimo tanti caratteri. */
        const val MAX_CAPTION_CHARS = 1024

        /**
         * Didascalia ripulita (anche quelle in arrivo): niente caratteri di controllo (a capo sì),
         * lunghezza limitata, null se vuota.
         */
        fun cleanCaption(raw: String?): String? =
            raw?.filter { !it.isISOControl() || it == '\n' }?.trim()?.take(MAX_CAPTION_CHARS)?.takeIf { it.isNotBlank() }

        /** Il mittente non ha saputo che il messaggio a tempo è stato letto: la sua copia sparisce comunque dopo tanto. */
        const val TIMED_SENDER_MAX_MS = 30L * 24 * 60 * 60 * 1000

        const val INVITE_VALIDITY_HOURS = 48L
        /** Invito della chat sicura mandato dentro la chat Veloce: l'altro lo riceve appena è raggiungibile. */
        const val TWIN_INVITE_VALIDITY_MS = 30L * 24 * 60 * 60 * 1000
        const val QR_VALIDITY_MINUTES = 15L
        const val MAX_FILE_SIZE = 100L * 1024 * 1024 // 100 MB
        /** Testo massimo per messaggio: sta sempre in un singolo frame cifrato (64 KB). */
        /**
         * Lunghezza massima di un testo che scrivo: con emoji e caratteri speciali (fino a 6 byte
         * l'uno una volta codificati) resta comunque sotto i 64 KB di un pacchetto cifrato. Con 16.000
         * caratteri un testo pieno di simboli poteva superarlo: il collegamento cadeva e il messaggio
         * veniva ritentato all'infinito.
         */
        const val MAX_TEXT_CHARS = 10_000
        /** In arrivo si accettano ancora testi fino a 16.000 caratteri (versioni precedenti). */
        const val MAX_INCOMING_TEXT_CHARS = 16_000
        /** Dopo 24 ore un file in scaricamento automatico non ancora arrivato si mostra comunque. */
        const val HIDDEN_MAX_MS = 24 * 60 * 60_000L
        /** Versioni precedenti conservate per ogni messaggio (le più recenti). */
        const val MAX_EDIT_HISTORY = 20
        /** Chat fissabili in cima alla lista. */
        const val MAX_PINNED = 4
        const val MAX_EXTRA_FIELDS = 30
        private const val AVATAR_SOURCE_PX = 1024
        /** Foto del gruppo inviata ai membri: lato massimo e peso (sta in un solo messaggio cifrato). */
        private const val GROUP_PHOTO_PX = 256
        /** La mia foto profilo come la conservo (nitida anche ingrandita); ai contatti va a 256 px. */
        private const val MY_PHOTO_PX = 512
        internal const val MAX_GROUP_PHOTO_BYTES = 36 * 1024
        /** "Visualizza una volta" inviati: la mia copia resta al massimo 14 giorni (per chi deve ancora scaricarla). */
        private const val VIEW_ONCE_KEEP_MS = 14L * 24 * 60 * 60 * 1000
        /** Id dei messaggi di gruppo eliminati: bastano 60 giorni (la sincronizzazione guarda solo gli ultimi). */
        private const val TOMBSTONE_KEEP_MS = 60L * 24 * 60 * 60 * 1000
        /** "Elimina per tutti" per messaggi non ancora arrivati: al massimo tanti per chat (o per membro). */
        private const val MAX_EARLY_DELETES = 500

        /** Messaggi non ancora (o mai) sul telefono: non si possono inoltrare né usare come foto. */
        private val NOT_FORWARDABLE = setOf(
            MessageState.PENDING_APPROVAL, MessageState.REJECTED, MessageState.OFFERED,
            MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
        )
    }
}
