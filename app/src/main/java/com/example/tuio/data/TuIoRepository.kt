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

/** Single access point to the data: contacts, messages, invites, attachments. All encrypted at rest. */
class TuIoRepository(
    private val database: SecureDatabase,
    private val identity: IdentityManager,
    private val attachments: AttachmentStore,
) {
    /** Incremented on every write: the Flows observed by the UI refresh. */
    internal val changes = MutableStateFlow(0L)
    internal val db get() = database.db
    private val random = SecureRandom()

    /** Groups (see [GroupManager]). */
    val groups: GroupManager by lazy { GroupManager(this, identity) }

    /** Tells the connection manager there is something to send. */
    private val _workSignal = Channel<Unit>(Channel.CONFLATED)
    val workSignal: ReceiveChannel<Unit> get() = _workSignal

    fun requestWork() {
        _workSignal.trySend(Unit)
    }

    /** Contacts the user just did something with: connect right away (see [takeUrgent]). */
    private val urgent: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Like [requestWork], but the connection to [contactId] starts right away even after failed attempts. */
    fun requestWork(contactId: Long?) {
        contactId?.let(urgent::add)
        requestWork()
    }

    /** Urgent contacts (and clears the list). */
    fun takeUrgent(): List<Long> = urgent.toList().also { urgent.removeAll(it.toSet()) }

    /** Scheduled messages added, moved or removed: the connection manager recomputes its wake-up. */
    private val _scheduleSignal = Channel<Unit>(Channel.CONFLATED)
    val scheduleSignal: ReceiveChannel<Unit> get() = _scheduleSignal

    private fun scheduleChanged() {
        _scheduleSignal.trySend(Unit)
    }

    // ================================================================ Scheduled messages

    /** Time of the next scheduled message (null = none). */
    suspend fun nextScheduledAt(): Long? = io {
        db.query("SELECT MIN(scheduled_at) FROM messages WHERE state = ? AND scheduled_at IS NOT NULL", arrayOf<Any>(MessageState.SCHEDULED.name))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
    }

    /**
     * Scheduled messages whose time has come become normal queued messages: dated now (so they
     * appear in the chat at the moment they are really sent), fanned out in groups, then sent.
     * Returns how many were released.
     */
    suspend fun releaseDueScheduled(now: Long = System.currentTimeMillis()): Int = io {
        val due = db.query(
            "SELECT id FROM messages WHERE state = ? AND scheduled_at IS NOT NULL AND scheduled_at <= ? ORDER BY scheduled_at, id",
            arrayOf<Any>(MessageState.SCHEDULED.name, now)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        due.count { releaseScheduled(it, now) }.also { if (it > 0) { notifyChanged(); requestWork(); scheduleChanged() } }
    }

    /** "Send now" on a scheduled message. */
    suspend fun sendScheduledNow(messageId: Long) = io {
        if (releaseScheduled(messageId, System.currentTimeMillis())) {
            notifyChanged()
            requestWork()
            scheduleChanged()
        }
    }

    /** Moves a scheduled message to another time (in the future). */
    suspend fun reschedule(messageId: Long, at: Long) = io {
        val now = System.currentTimeMillis()
        require(at > now && at <= now + MAX_SCHEDULE_AHEAD_MS) { "Orario non valido" }
        val n = db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("scheduled_at", at)
            put("timestamp", at)
        }, "id = ? AND state = ?", arrayOf<Any>(messageId, MessageState.SCHEDULED.name))
        if (n > 0) { notifyChanged(); scheduleChanged() }
    }

    private fun releaseScheduled(messageId: Long, now: Long): Boolean {
        val m = loadMessage(messageId)?.takeIf { it.state == MessageState.SCHEDULED } ?: return false
        val group = groups.isGroup(m.contactId)
        db.beginTransaction()
        try {
            val n = db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.QUEUED.name)
                putNull("scheduled_at")
                put("timestamp", now)
            }, "id = ? AND state = ?", arrayOf<Any>(messageId, MessageState.SCHEDULED.name))
            if (n == 0) return false
            // Group left meanwhile: it can no longer go out, marked as sent like the other queued ones.
            if (group) {
                if (groups.isActiveGroup(m.contactId)) groups.fanOut(m.contactId, messageId)
                else db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("state", MessageState.SENT.name) },
                    "id = ?", arrayOf(messageId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (!group) urgent.add(m.contactId)
        return true
    }

    // ================================================================ Observation (UI)

    /** Chats of the main list ([archived] = false) or of the archive ([archived] = true). */
    fun observeChats(archived: Boolean = false): Flow<List<ChatSummary>> =
        changes.map { loadChats(archived) }.flowOn(Dispatchers.IO)

    /** Blocked contacts, for the Settings → Blocked users screen. */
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


    // ================================================================ Invites

    /**
     * Creates a one-time invite for the chosen mode. The QR shown in person expires after
     * [QR_VALIDITY_MINUTES] (it is used right away); the remote invite after [INVITE_VALIDITY_HOURS]
     * (the other person needs time to install the app). A used invite is no longer valid.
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
     * Attaches the recipient's name/number to the invite (e.g. picked from the address book): when
     * they connect, the contact will appear with this name instead of the one they gave themselves.
     * If the "pending" chat already exists (invite already sent), its name is updated too.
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
     * The invite was sent (SMS or another app): the chat appears right away, with the name we chose,
     * "pending" until the other person accepts it (see [authorizePeer]). Only one chat per invite,
     * even if it is sent several times. Returns the contact id.
     */
    suspend fun createInvitedContact(
        token: ByteArray, mode: ConnectionMode, label: String?, phone: String?, fallbackName: String,
    ): Long? = io {
        if (inviteRowId(token) == null) return@io null
        val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }?.take(40)
        val cleanPhone = phone?.takeIf { it.isNotBlank() }
        invitedContactId(token)?.let { return@io it }
        // The other person's keys arrive only when they accept: random placeholders for now (the
        // public_key column is UNIQUE and NOT NULL). An INVITED contact is never contacted.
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

    /** Invites created, not yet used and not expired: whoever holds one can still connect to us. */
    fun observePendingInvites(): Flow<Int> = changes.map {
        db.query("SELECT COUNT(*) FROM invites WHERE used = 0 AND expires_at > ?", arrayOf(System.currentTimeMillis()))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }.flowOn(Dispatchers.IO)

    /**
     * Revokes all unused invites: nobody will be able to use them to connect anymore. The "pending"
     * chats of those invites would no longer make sense and are deleted.
     */
    suspend fun revokePendingInvites() = io {
        db.delete("invites", "used = 0", emptyArray())
        fileUuids("contact_id IN (SELECT id FROM contacts WHERE status = ?)", arrayOf(ContactStatus.INVITED.name))
            .forEach(attachments::delete)
        db.delete("contacts", "status = ?", arrayOf(ContactStatus.INVITED.name))
        notifyChanged()
    }

    /** Expired invites are useless: delete them. */
    private fun purgeExpiredInvites() {
        db.delete("invites", "used = 0 AND expires_at <= ?", arrayOf(System.currentTimeMillis()))
    }

    /** true if the invite is ours (the user scanned/opened their own code). */
    fun isOwnInvite(invite: Invite): Boolean =
        ConnectionMode.entries.any { identity.identity(it).publicKey.contentEquals(invite.publicKey) }

    /**
     * Adds (or updates) a contact from a received invite. The mode is the invite's.
     * [mergeWith] = the "pending" chat I had created by inviting the same person (crossed
     * invites): it is merged into this one, so only one chat with that user remains.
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
                // They were just a member of one of my groups: now they become a real contact.
                if (wasGroupPeer) {
                    put("status", ContactStatus.PENDING_HANDSHAKE.name)
                    put("mode", invite.mode.name)
                    put("auto_accept", 0)
                    phone?.takeIf { it.isNotBlank() }?.let { put("phone", it) }
                }
                if (verification != VerificationMethod.NONE) put("verification", verification.name)
                // Presented at the next connection: if the other side has a "pending" chat created
                // with this invite, it is merged into ours (no duplicates).
                put("invite_token", invite.token)
                // Their Kumo supports the post-quantum handshake: used from the first connection.
                if (invite.postQuantum) put("pq", 1)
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
                if (invite.postQuantum) put("pq", 1)
            })
        }
        if (mergeWith != null && mergeWith != id) {
            // The invite I had sent is no longer needed: revoked, so nobody can use it.
            loadContact(mergeWith)?.takeIf { it.isInvited }?.inviteToken?.let(::inviteRowId)?.let { rowId ->
                db.delete("invites", "rowid = ? AND used = 0", arrayOf(rowId))
            }
            mergeContactInto(mergeWith, id)
        }
        notifyChanged()
        requestWork(id)
        id
    }

    // ================================================================ Secure chat from the Fast chat

    /**
     * From the Fast chat with a person, creates the secure chat (Invisible, Tor only) with the same
     * person, without SMS: the one-time Invisible invite travels INSIDE the Fast chat's encrypted
     * and authenticated connection, and the other phone accepts it on its own. Whoever presents the
     * token can only be them, so the new chat inherits the code verification and auto-accept.
     * Returns the id of the secure chat (the existing one, if there is already one).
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
     * The Fast contact offers me the secure chat (through our encrypted chat). It is NOT accepted
     * automatically: by accepting, they will also learn my Invisible identity and be able to link it
     * to the Fast one. I decide, with a tap ([acceptSecureTwinOffer]). Invisible invites only, only
     * from an active, non-blocked Fast contact.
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

    /** I decline (or ignore) the secure-chat offer: no reply, they will know nothing. */
    suspend fun declineSecureTwinOffer(contactId: Long) = io {
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { putNull("twin_offer") }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /** I accept the offer: create the secure chat with them and the phone connects over Tor. Returns the id. */
    suspend fun acceptSecureTwinOffer(contactId: Long): Long? {
        val contact = getContact(contactId) ?: return null
        val encoded = contact.twinOffer ?: return null
        declineSecureTwinOffer(contactId) // the offer can be used only once
        if (contact.blocked || contact.mode != ConnectionMode.FAST || contact.status != ContactStatus.ACTIVE) return null
        val invite = Invite.parse(Invite.SCHEME_PREFIX + encoded)?.takeIf { it.mode == ConnectionMode.HIDDEN } ?: return null
        // Only one secure chat per contact.
        contact.twinId?.let { id -> if (getContact(id) != null) return id }
        // Never an already-known key: a contact must not be able to "hook" their Fast chat to
        // someone else's secure chat (you would write to her believing you were writing to him).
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

    /** "Pending" chats (invites I sent that nobody has accepted yet). */
    suspend fun invitedContacts(): List<Contact> = io {
        db.query("SELECT * FROM contacts WHERE status = ? ORDER BY created_at DESC", arrayOf(ContactStatus.INVITED.name))
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
    }

    /**
     * Merges a "pending" chat ([fromId]) into the real chat with the same person ([intoId]):
     * messages written while waiting move to the real chat (and get sent), photo and personal info
     * are kept, the pending chat disappears. Only one chat with the same user.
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
     * An already-known contact connects presenting one of my invites (crossed invites: we had
     * invited each other). The invite is consumed and the "pending" chat created with it is merged
     * into the existing chat.
     */
    private fun consumeInviteFor(contactId: Long, token: ByteArray, mode: ConnectionMode) {
        val rowId = db.query("SELECT rowid FROM invites WHERE token = ? AND mode = ? AND used = 0", arrayOf(token, mode.name))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return
        db.update("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("used", 1) }, "rowid = ?", arrayOf(rowId))
        val placeholder = invitedContactId(token)
        // A member of one of my groups (not a contact yet) uses one of my invites: they become a
        // real contact, with the name I had chosen for the invite.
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

    // ================================================================ Contacts (UI)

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
     * Blocks/unblocks a contact. While blocked we no longer connect to them and their connections
     * are refused (see [authorizePeer]); when unblocked, queued messages are sent again.
     */
    suspend fun setBlocked(contactId: Long, blocked: Boolean) {
        updateContact(contactId) { put("blocked", if (blocked) 1 else 0) }
        if (!blocked) requestWork(contactId)
    }

    suspend fun setArchived(contactId: Long, archived: Boolean) = updateContact(contactId) {
        put("archived", if (archived) 1 else 0)
    }

    /** Hidden chat (needs the Kumo PIN): out of the list, search and notification names. Unpinned. */
    suspend fun setHidden(contactId: Long, hidden: Boolean) = updateContact(contactId) {
        put("hidden_chat", if (hidden) 1 else 0)
        if (hidden) putNull("pinned_at")
    }

    /** All hidden chats back in the list (Kumo PIN removed, or missing after a restore). */
    suspend fun unhideAllChats() = io {
        val n = db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("hidden_chat", 0) },
            "hidden_chat = 1", emptyArray<Any>())
        if (n > 0) notifyChanged()
    }

    /** Hidden chats (shown only after the Kumo PIN). */
    fun observeHiddenChats(): Flow<List<ChatSummary>> =
        changes.map { loadChats(archived = null, hidden = true) }.flowOn(Dispatchers.IO)

    /** Text left in the chat's input field (encrypted database only, never sent). */
    suspend fun draft(contactId: Long): String? = io {
        db.query("SELECT draft FROM contacts WHERE id = ?", arrayOf<Any>(contactId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }
    }

    /** Saves (blank = removes) the draft; the chat list is refreshed only if it changed. */
    suspend fun saveDraft(contactId: Long, text: String) = io {
        val value = text.takeIf { it.isNotBlank() }?.take(MAX_TEXT_CHARS)
        val old = db.query("SELECT draft FROM contacts WHERE id = ?", arrayOf<Any>(contactId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }
        if (old == value) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("draft", value) }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /**
     * Text of a voice note transcribed on this phone (never sent to anyone). Blank = removed.
     * Only for voice notes that are still there and not "view once".
     */
    suspend fun saveTranscript(messageId: Long, text: String) = io {
        val value = text.trim().takeIf { it.isNotEmpty() }?.take(MAX_TEXT_CHARS)
        val n = db.update(
            "messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("transcript", value) },
            "id = ? AND kind = ? AND file_mime LIKE 'audio/%' AND COALESCE(view_once, 0) = 0",
            arrayOf<Any>(messageId, MessageKind.FILE.name),
        )
        if (n > 0) notifyChanged()
    }

    /**
     * Waveform computed on this phone for an audio message that came without one (local only:
     * the one received with the message, if any, is never replaced).
     */
    suspend fun saveWaveform(messageId: Long, waveform: String) = io {
        val value = Waveform.clean(waveform) ?: return@io
        val n = db.update(
            "messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("waveform", value) },
            "id = ? AND kind = ? AND file_mime LIKE 'audio/%' AND waveform IS NULL",
            arrayOf<Any>(messageId, MessageKind.FILE.name),
        )
        if (n > 0) notifyChanged()
    }

    /** Disables/re-enables calls with this contact (on this phone only). */
    suspend fun setCallsDisabled(contactId: Long, disabled: Boolean) = updateContact(contactId) {
        put("calls_disabled", if (disabled) 1 else 0)
    }

    /**
     * Pins (or unpins) a chat at the top of the list. Returns false if [MAX_PINNED] are already
     * pinned: the user must unpin one first.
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

    // ================================================================ Vault

    /**
     * The Vault: a "chat" with yourself for private notes, photos, videos and files. Created on
     * first use; [name] is just a label (e.g. for the Storage usage screen).
     */
    suspend fun ensureVault(name: String): Long = io {
        db.query("SELECT id FROM contacts WHERE status = ? LIMIT 1", arrayOf(ContactStatus.VAULT.name))
            .use { if (it.moveToFirst()) it.getLong(0) else null }
            ?.let { return@io it }
        val id = db.insert("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("name", name)
            // Placeholder keys: the Vault never connects to anyone.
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
        // Group: leave first (the others are told), then delete the chat.
        if (contact?.isGroup == true) groups.leaveNow(contactId)
        // "Pending" chat: revoke the invite too, so nobody can use it anymore.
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

    // ================================================================ Messages (UI)

    /**
     * [replyTo] = id of the message being replied to (quoted above the reply).
     * [expireMs] = timed message: disappears from all phones this long after it is read.
     */
    suspend fun sendText(
        contactId: Long, text: String, replyTo: String? = null, expireMs: Long? = null, scheduledAt: Long? = null,
    ) = io {
        require(text.length <= MAX_TEXT_CHARS) { "Messaggio troppo lungo" }
        insertOutgoing(
            contactId, UUID.randomUUID().toString(), MessageKind.TEXT, text, null, 0, null, replyTo, expireMs = expireMs,
            scheduledAt = scheduledAt,
        )
    }

    /**
     * Imports (encrypting) the chosen file and queues it. Metadata (GPS location, phone model...)
     * is stripped from photos and videos: see [MediaMetadata].
     * [viewOnce] = "view once" photo/video.
     */
    suspend fun sendFile(
        contactId: Long, uri: Uri, replyTo: String? = null, viewOnce: Boolean = false, hd: Boolean = true,
        caption: String? = null, expireMs: Long? = null, timedGroup: String? = null,
    ) = io {
        val uuid = UUID.randomUUID().toString()
        // Normal quality: downscaled photos and videos (much faster over Tor); otherwise the original.
        val f = (if (hd) null else attachments.importShrunk(uri, uuid, MAX_FILE_SIZE))
            ?: attachments.import(uri, uuid, MAX_FILE_SIZE)
        val media = f.mime.startsWith("image/") || f.mime.startsWith("video/")
        // Timed: photos and videos only (a file is opened with other apps, which might keep a copy).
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

    /**
     * A file sent from a linked computer, already encrypted in the store under [staged]: imported
     * as a normal attachment (type from the name, metadata stripped) and queued. [staged] is deleted.
     * [expireMs] (timed) and [viewOnce] as in [sendFile]: photos and videos only.
     */
    suspend fun sendStaged(
        contactId: Long, staged: String, name: String, caption: String?, expireMs: Long? = null, viewOnce: Boolean = false,
    ) = io {
        try {
            val uuid = UUID.randomUUID().toString()
            val f = attachments.importStaged(staged, uuid, Sanitize.fileName(name), Sanitize.mimeFor(name), MAX_FILE_SIZE)
            try {
                val media = f.mime.startsWith("image/") || f.mime.startsWith("video/")
                require(media || (expireMs == null && !viewOnce)) { "Solo foto e video a tempo" }
                insertOutgoing(
                    contactId, uuid, MessageKind.FILE, f.name, f.mime, f.size, f.sha256, caption = cleanCaption(caption),
                    viewOnce = viewOnce && !isVault(contactId), expireMs = expireMs,
                )
            } catch (e: Exception) {
                attachments.delete(uuid)
                throw e
            }
        } finally {
            attachments.delete(staged)
        }
    }

    /** Freshly recorded voice message: encrypted into storage, queued, plaintext file deleted. */
    suspend fun sendVoice(contactId: Long, recording: java.io.File, replyTo: String? = null, waveform: String? = null) = io {
        try {
            val uuid = UUID.randomUUID().toString()
            val f = attachments.importFile(recording, uuid, "audio/mp4", MAX_FILE_SIZE)
            insertOutgoing(contactId, uuid, MessageKind.FILE, f.name, f.mime, f.size, f.sha256, replyTo, waveform = Waveform.clean(waveform))
        } finally {
            recording.delete()
        }
    }

    /**
     * Accepts a pending message. For accepted files the download starts if auto-download is
     * enabled for that type ([autoDownload]), otherwise it stays "to download".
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

    /** The user taps "Download": the file will be requested from the sender as soon as reachable. */
    suspend fun requestDownload(messageId: Long) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.REQUESTED.name)
        }, "id = ? AND state IN (?, ?)", arrayOf<Any>(messageId, MessageState.OFFERED.name, MessageState.NO_SPACE.name))
        notifyChanged()
        requestWork(loadMessage(messageId)?.let { it.senderId ?: it.contactId })
    }

    /** Deletes the chosen messages from THIS phone (text overwritten, attachments deleted). */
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
     * Only MY messages can be deleted "for everyone", in a chat with others (not the
     * Vault) that I can still write to.
     */
    suspend fun canDeleteForEveryone(contactId: Long, ids: Collection<Long>): Boolean = io {
        val c = loadContact(contactId) ?: return@io false
        if (ids.isEmpty() || c.isVault || c.isGroupPeer || c.blocked || c.isInvited) return@io false
        if (c.isGroup && !groups.isActiveGroup(contactId)) return@io false
        ids.all { id -> loadMessage(id)?.let { it.contactId == contactId && it.outgoing && it.kind != MessageKind.EVENT } == true }
    }

    /**
     * Deletes my chosen messages "for everyone": they disappear from here and, once reachable, from
     * the others' phones (where a "message deleted" notice remains). A message still queued was
     * never sent: it is simply deleted.
     */
    suspend fun deleteForEveryone(contactId: Long, ids: Collection<Long>) = io {
        val c = loadContact(contactId) ?: return@io
        if (!canDeleteForEveryone(contactId, ids)) return@io
        ids.mapNotNull(::loadMessage).forEach { m ->
            // Queued (1:1) or scheduled: never left this phone, simply deleted.
            val reached = m.state != MessageState.SCHEDULED && (m.state != MessageState.QUEUED || c.isGroup)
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
     * A contact deleted one of THEIR messages in our 1:1 chat "for everyone": remove it and leave
     * the notice. If it had not arrived yet, remember its id so it does not show up later.
     */
    suspend fun incomingDelete(contact: Contact, uuid: String) = io {
        if (contact.blocked || contact.isGroupPeer || !Sanitize.isValidId(uuid)) return@io
        removeDeletedByAuthor(contact.id, uuid, "outgoing = 0", emptyArray(), actor = contact.name, pendingSender = null)
    }

    /**
     * Removes message [uuid] (only if it matches [authorWhere], i.e. it really belongs to the
     * requesting author) and puts the notice in its place. Also used by groups.
     */
    internal fun removeDeletedByAuthor(chatId: Long, uuid: String, authorWhere: String, authorArgs: Array<Any>, actor: String, pendingSender: Long?) {
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND kind != 'EVENT' AND $authorWhere",
            arrayOf<Any>(chatId, uuid, *authorArgs)
        ).use { if (it.moveToFirst()) it.toMessage() else null }
        if (m == null) {
            // Not arrived yet: if it arrives later, it must not appear. With a limit, so nobody
            // can fill the database with requests for nonexistent messages.
            if (messageExists(chatId, uuid)) return // it exists, but is not theirs: ignore
            val now = System.currentTimeMillis()
            if (pendingSender == null) {
                // 1:1 chat: in our chat only they write the incoming messages.
                val recent = db.query("SELECT COUNT(*) FROM msg_tombstones WHERE contact_id = ? AND created_at > ?", arrayOf<Any>(chatId, now - TOMBSTONE_KEEP_MS))
                    .use { if (it.moveToFirst()) it.getInt(0) else 0 }
                if (recent >= MAX_EARLY_DELETES) return
                db.insert("msg_tombstones", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
                    put("contact_id", chatId); put("uuid", uuid); put("created_at", now)
                })
            } else {
                // Groups: the id is NOT discarded for everyone (a member could then censor others'
                // messages): it applies only if the message, when it arrives, is from [pendingSender].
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
        // A rejected or never-seen message (awaiting approval) disappears without a notice.
        if (m.state != MessageState.REJECTED) insertGroupEvent(chatId, GroupEvent.DELETED, actor, timestamp = m.timestamp)
        notifyChanged()
    }

    /** Clears the whole chat with a contact (the contact stays). */
    suspend fun clearChat(contactId: Long) = io {
        fileUuids("contact_id = ?", arrayOf(contactId)).forEach(attachments::delete)
        tombstone("contact_id = ?", arrayOf(contactId))
        db.delete("messages", "contact_id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /**
     * Groups: remember the ids of deleted messages (manually or by timer), so syncing with the
     * other members does not bring them back. Only the id, no content.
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
     * Groups: had author [senderId] already deleted this message "for everyone" before it reached
     * me? If so it is not saved, and from now on the id stays among the deleted ones.
     */
    internal fun consumePendingDelete(chatId: Long, uuid: String, senderId: Long): Boolean {
        val n = db.delete("pending_deletes", "chat_id = ? AND uuid = ? AND sender_id = ?", arrayOf<Any>(chatId, uuid, senderId))
        if (n > 0) db.insert("msg_tombstones", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("contact_id", chatId); put("uuid", uuid); put("created_at", System.currentTimeMillis())
        })
        return n > 0
    }

    /**
     * Periodic cleanup:
     * - expired timed messages: deleted with their attachments (text overwritten: secure_delete);
     * - "view once" sent by me: my copy is needed only until the others download it;
     * - ids of deleted group messages, no longer needed after a while.
     */
    suspend fun purgeExpired() = io {
        val now = System.currentTimeMillis()
        // Hidden files waiting too long (the sender does not come back online): shown anyway,
        // so the user knows there is something to download.
        val shown = db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("hidden", 0) },
            "hidden = 1 AND timestamp < ?", arrayOf<Any>(now - HIDDEN_MAX_MS))
        if (shown > 0) notifyChanged()
        // My timed messages whose read receipt never arrived (the other person turned them off,
        // or has an old version): my copy disappears anyway, after [TIMED_SENDER_MAX_MS].
        db.execSQL(
            "UPDATE messages SET expires_at = ? WHERE outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL AND timestamp < ?",
            arrayOf<Any>(now, now - TIMED_SENDER_MAX_MS),
        )
        val where = "expires_at IS NOT NULL AND expires_at <= ? AND state != ?"
        val args = arrayOf<Any>(now, MessageState.RECEIVING.name)
        val keys = fileUuids(where, args)
        // Received messages that disappear: a small notice in their place (one per chat and per
        // cleanup, with how many), so it is clear something was there and got deleted.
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

    // ================================================================ View once, starred, pinned

    /**
     * I opened (and closed) a "view once" photo/video: the file is deleted and the bubble stays
     * as "viewed". With read receipts on I tell the sender, so they remove it from their chat
     * too.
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
     * The contact opened my "view once": my encrypted copy in Kumo is no longer needed (the
     * original on the phone, if any, is not touched). The chat shows it as "viewed".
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

    /** Stars (or unstars): kept on this phone only. */
    suspend fun setStarred(ids: Collection<Long>, starred: Boolean) = io {
        ids.chunked(200).forEach { chunk ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("starred", if (starred) 1 else 0) },
                "id IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray<Any>())
        }
        notifyChanged()
    }

    /** A found message (starred, search), with the chat it belongs to. */
    class FoundMessage(val message: Message, val chatName: String, val isGroup: Boolean, val isVault: Boolean, val text: String)

    fun observeStarred(): Flow<List<FoundMessage>> = changes.map {
        findMessages("m.starred = 1", emptyArray(), limit = 500)
    }.flowOn(Dispatchers.IO)

    /** Searches the messages of all chats (texts and file names), on the phone only. */
    suspend fun searchMessages(query: String): List<FoundMessage> = io {
        val q = query.trim()
        if (q.length < 2) return@io emptyList()
        val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        findMessages("m.body LIKE ? ESCAPE '\\' AND m.view_once = 0", arrayOf(like), limit = 100)
            // LIKE is case-insensitive only for unaccented letters: final check here.
            .filter { it.text.contains(q, ignoreCase = true) }
    }

    private fun findMessages(where: String, args: Array<Any>, limit: Int): List<FoundMessage> =
        db.query(
            """
            SELECT m.*, c.name AS chat_name, c.status AS chat_status FROM messages m JOIN contacts c ON c.id = m.contact_id
            WHERE $where AND m.state NOT IN (?, ?) AND m.hidden = 0 AND m.kind != 'EVENT' AND c.status != ? AND c.blocked = 0 AND c.hidden_chat = 0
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

    /** Message pinned at the top of the chat ([uuid] null = removed). In chats with others they see it too. */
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

    /** The contact pinned (or unpinned) a message in our chat. */
    suspend fun incomingPin(contact: Contact, uuid: String?) = io {
        if (contact.blocked || contact.isGroupPeer) return@io
        if (uuid != null && !messageExists(contact.id, uuid)) return@io
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("pinned_msg", uuid) }, "id = ?", arrayOf(contact.id))
        notifyChanged()
    }

    // ================================================================ Notifications
    //
    // (Since 1.12 timed messages are chosen per message, from the paperclip: there is no longer a
    // chat timer. Chat settings sent by older versions, CHAT_TIMER, are ignored: their timed
    // messages carry the duration anyway, and it is honored.)

    /** Notifications muted until [until] (null = unmuted, [Long.MAX_VALUE] = forever). */
    suspend fun setMuted(contactId: Long, until: Long?) = updateContact(contactId) { put("muted_until", until) }

    /** A rejected message is erased: text wiped (secure_delete) and file deleted. */
    suspend fun rejectMessage(messageId: Long) = io {
        fileUuids("id = ?", arrayOf(messageId)).forEach(attachments::delete)
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.REJECTED.name)
            put("body", "")
        }, "id = ?", arrayOf(messageId))
        notifyChanged()
    }

    /** Accepts all pending messages of a contact and enables auto-accept. */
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

    // ================================================================ Network (ConnectionManager)

    suspend fun getContact(id: Long): Contact? = io { loadContact(id) }

    suspend fun findContactByKey(key: ByteArray): Contact? = io { findContactIdByKey(key)?.let(::loadContact) }

    /**
     * Contacts to connect to now: queued messages or a first connection to complete.
     * Never blocked contacts: they must not even know when we are online.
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
            // Never "pending" chats (INVITED, the other person's keys still unknown), the
            // Vault (VAULT) or a group chat (GROUP): they are not people to connect to.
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
     * Decides whether to accept an incoming connection. Returns the contact id or null.
     * - Known contact, not blocked, same mode → accepted.
     * - Unknown peer with a valid, unused, unexpired invite token of the same mode
     *   → new contact created (token consumed).
     * - Everything else (blocked contacts included) → refused.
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
            // Crossed invites: they present one of MY invites while already being a known contact.
            if (ok && token != null) consumeInviteFor(id, token, mode)
            return@io id.takeIf { ok }
        }
        if (token == null || onionKey == null || onionKey.size != 32) return@io null
        // The token is looked up with a query (which binds BLOBs correctly) and updated by rowid:
        // SQLCipher's update/delete convert arguments to text and a BLOB would never match the
        // row (the invite would not be marked as used).
        val invite = db.query(
            "SELECT rowid, label, phone FROM invites WHERE token = ? AND mode = ? AND used = 0 AND expires_at > ?",
            arrayOf(token, mode.name, System.currentTimeMillis())
        ).use { c -> if (c.moveToFirst()) Triple(c.getLong(0), c.getString(1), c.getString(2)) else null } ?: return@io null
        val (rowId, label, invitePhone) = invite
        db.update("invites", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("used", 1) },
            "rowid = ?", arrayOf(rowId))
        val peerName = Sanitize.displayText(name, 40).ifBlank { "Kumo" }

        // Chat already created when the invite was sent: complete it with the real keys, keeping
        // the name we chose (theirs only if we had not chosen one).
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
            requestWork() // messages written while waiting: send them right away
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

    /** Row of the invite with this token (looked up with a query: see note in [authorizePeer]). */
    private fun inviteRowId(token: ByteArray): Long? =
        db.query("SELECT rowid FROM invites WHERE token = ?", arrayOf(token))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    /** "Pending" chat created for the invite with this token. */
    private fun invitedContactId(token: ByteArray): Long? =
        db.query("SELECT id FROM contacts WHERE status = ? AND invite_token = ?", arrayOf(ContactStatus.INVITED.name, token))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    /**
     * Encrypted connection succeeded: contact active, token consumed, direct addresses updated.
     * [postQuantum]: their Kumo supports the hybrid post-quantum handshake. Remembered for good
     * (never reset by a later classic connection: that would let someone force a downgrade).
     */
    suspend fun onHandshake(contactId: Long, directEndpoints: List<String>?, postQuantum: Boolean = false) = io {
        // A group member stays one: connecting for the group does not make them a contact.
        val groupPeer = loadContact(contactId)?.isGroupPeer == true
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            if (!groupPeer) put("status", ContactStatus.ACTIVE.name)
            putNull("invite_token")
            putNull("refused_at")
            put("last_seen", System.currentTimeMillis())
            if (directEndpoints != null) put("direct_endpoints", directEndpoints.joinToString(","))
            if (postQuantum) put("pq", 1)
        }, "id = ?", arrayOf(contactId))
        notifyChanged()
    }

    /** The contact's phone is reachable but refuses the connection (did they delete us?). */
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
        // First send (a message requeued and resent keeps the time of the first).
        db.execSQL("UPDATE messages SET sent_at = COALESCE(sent_at, ?) WHERE id = ?", arrayOf<Any>(System.currentTimeMillis(), messageId))
        notifyChanged()
    }

    /**
     * The session with the contact closed: messages written but never confirmed (one tick) go back
     * to the queue and are resent in the next session. Without confirmation we don't know whether
     * they arrived; resending is safe because the receiver drops duplicates (and replies with the
     * confirmation anyway, so they become "delivered").
     */
    suspend fun requeueUnconfirmed(contactId: Long?) = io {
        // null = all 1:1 chats (at process start); the state of group messages depends on the
        // deliveries to members, handled by Groups.requeueUnconfirmed.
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
        // Never "downgrade" an already-read message.
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.DELIVERED.name)
        }, "contact_id = ? AND uuid = ? AND outgoing = 1 AND state != ?", arrayOf<Any>(contactId, uuid, MessageState.READ.name))
        // Time of the first delivery confirmation (for "Info").
        db.execSQL(
            "UPDATE messages SET delivered_at = COALESCE(delivered_at, ?) WHERE contact_id = ? AND uuid = ? AND outgoing = 1",
            arrayOf<Any>(System.currentTimeMillis(), contactId, uuid),
        )
        notifyChanged()
    }

    /** Timestamps of one of my messages (null = not yet / unknown). */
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

    // ================================================================ Forwarding

    /** Possible forward recipients: everyone except blocked contacts and the source chat. */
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
     * Forwards messages (texts and files already on the phone) to another chat, also from or to
     * the Vault. Files are re-copied encrypted with a new id: the forwarded copy is independent
     * of the original. Returns how many messages were forwarded.
     *
     * [newCaption] ("From Kumo", several photos picked together): the copies lose their original
     * captions and the new one goes on the last, in pick order (in the chat it sits under the photo group).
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
                    // From a group: mentions become names (outside the group the references make no sense).
                    // A forwarded poll becomes plain text (you vote only in its own group); a shared
                    // location stays a location.
                    val body = if (Locations.parse(m.body) != null) m.body
                    else Polls.plain(if (groups.isGroup(m.contactId)) groups.plainMentions(m.contactId, m.body) else m.body)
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
                MessageKind.EVENT -> Unit // group notices: not forwarded
            }
        }
        count
    }

    /**
     * A file already in Kumo can be reused (forward, "From Kumo", profile photo) only if it is "normal":
     * never "view once" or timed (mine or received), which are meant to disappear, nor awaiting
     * approval or not downloaded.
     */
    private fun isReusable(m: Message): Boolean =
        m.state !in NOT_FORWARDABLE && !m.isViewOnce && m.expireMs == null

    /** Encrypted copy (new id) of [m]'s attachment; null = missing or the copy failed. */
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
     * A file already in Kumo sent as "view once" or as a timed message (from the paperclip,
     * "From Kumo"). The sent copy is independent: when it disappears, the original stays where
     * it was. Returns false if the file cannot be used.
     */
    suspend fun sendExistingFile(
        messageId: Long, targetContactId: Long, viewOnce: Boolean = false, expireMs: Long? = null, caption: String? = null,
        timedGroup: String? = null,
    ): Boolean = io {
        val m = loadMessage(messageId) ?: return@io false
        if (m.kind != MessageKind.FILE || !isReusable(m)) return@io false
        val media = m.isImage || m.isVideo
        // "Once" only for photos and videos, and never in the Vault (as for files from the phone).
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

    // ================================================================ Contact photos and info (local only)

    /** All images in Kumo (chats and Vault), to pick a contact's photo. */
    suspend fun allImages(): List<Message> = io {
        reusableFiles("file_mime LIKE 'image/%'")
    }

    /** Photos and videos in Kumo (chats and Vault), for "From Kumo" in a chat. */
    suspend fun allMedia(): List<Message> = io {
        reusableFiles("(file_mime LIKE 'image/%' OR file_mime LIKE 'video/%')")
    }

    /** Documents and videos in Kumo (chats and Vault), to send them again from "Attach". */
    suspend fun allDocuments(): List<Message> = io {
        reusableFiles("(file_mime IS NULL OR (file_mime NOT LIKE 'image/%' AND file_mime NOT LIKE 'audio/%'))")
    }

    /**
     * Reusable files ([isReusable], still present), newest first. The same content (received,
     * forwarded, resent: same SHA-256 fingerprint) appears only ONCE, as the newest copy.
     * [where] is a fixed filter written here in the code, never user input.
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
                    // ByteBuffer: compares the fingerprint content, not the array reference.
                    if (sha == null || sha.isEmpty() || seen.add(java.nio.ByteBuffer.wrap(sha))) add(m)
                }
            }
        }
    }

    /**
     * Image already in Kumo to use as a photo (contact or group), downscaled and decrypted only in
     * memory, to be cropped (see AvatarCropDialog). null = unreadable.
     */
    suspend fun loadAvatarSourceFromMessage(messageId: Long): android.graphics.Bitmap? = io {
        val m = loadMessage(messageId) ?: return@io null
        // Never from "once" or timed: the profile photo would make permanent what must disappear.
        if (m.kind != MessageKind.FILE || !isReusable(m)) return@io null
        attachments.thumbnail(m.storageKey, AVATAR_SOURCE_PX)
    }

    /** Image picked from the phone (or just taken) to crop; the original is not touched. */
    suspend fun loadAvatarSourceFromUri(uri: Uri): android.graphics.Bitmap? = io {
        attachments.decodeUri(uri, AVATAR_SOURCE_PX)
    }

    /** Cropped photo: saved encrypted as the contact's or group's photo. */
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
     * Group photo to send to members: small (at most 256 px) and recompressed until it fits
     * comfortably in a single encrypted message. null = no photo.
     */
    internal fun groupPhotoJpeg(contactId: Long): ByteArray? {
        val key = loadContact(contactId)?.avatarKey ?: return null
        return compactJpeg(attachments.loadAvatar(key) ?: return null)
    }

    /** Photo downscaled (at most 256 px) and recompressed until it fits comfortably in one encrypted message. */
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

    // ================================================================ Profile photo
    //
    // My (optional) photo is chosen only by me and, if I want, reaches my contacts; a contact's
    // photo is chosen only by them. The "version" (modification time) is compared: every phone
    // keeps the newest, so even whoever was offline gets it at the first connection.

    /** Changes on every change of my photo or of the choice to share it (the UI refreshes). */
    val myProfileRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** My photo to display (null = none). It is mine: decoding it here is safe. */
    fun myPhotoBitmap(): android.graphics.Bitmap? =
        identity.profilePhoto?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }

    val shareMyPhoto: Boolean get() = identity.shareProfilePhoto

    /** New photo (already cropped to the circle): downscaled, saved encrypted and sent to contacts if shared. */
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

    /** Share (or not) my photo with contacts: turning it off removes it from their phones. */
    suspend fun setShareMyPhoto(on: Boolean) = io {
        if (identity.shareProfilePhoto == on) return@io
        identity.shareProfilePhoto = on
        myProfileChanged()
    }

    private fun myProfileChanged() {
        identity.profilePhotoTs = System.currentTimeMillis()
        // All my real contacts must get the new version (even "removed" or "not shared").
        db.execSQL("UPDATE contacts SET profile_push = 1 WHERE status = ? AND blocked = 0", arrayOf<Any>(ContactStatus.ACTIVE.name))
        myProfileRevision.value++
        notifyChanged()
        requestWork()
    }

    /**
     * My photo to send to contacts: version and small JPEG. No photo or not shared: the version
     * with null ("remove it"). Version 0 = never set: nothing is sent.
     */
    internal fun myPhotoForSending(): Pair<Long, ByteArray?> {
        val ts = identity.profilePhotoTs
        if (ts == 0L || !identity.shareProfilePhoto) return ts to null
        val src = myPhotoBitmap() ?: return ts to null
        return ts to compactJpeg(src)
    }

    /** The contact connected: my photo is compared there, no need to reach them specifically anymore. */
    internal suspend fun profilePushDone(contactId: Long) = io {
        db.execSQL("UPDATE contacts SET profile_push = 0 WHERE id = ?", arrayOf<Any>(contactId))
    }

    /**
     * Profile photo shared by a contact ([bytes] null = removed or no longer shared). Applied only
     * if newer than the one I have, and only from real contacts (not unknown group members).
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

    /** Group photo received from an admin: decoded and saved encrypted (re-encoded by us). */
    internal fun setAvatarFromBytes(contactId: Long, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_GROUP_PHOTO_BYTES) return false
        // Decoded in the isolated process: it comes from another phone without the user touching anything.
        val bmp = attachments.decodeReceived(bytes, GROUP_PHOTO_PX * 2) ?: return false
        return replaceAvatar(contactId, bmp)
    }

    /** Removes the photo (without notifying: the caller decides what to do). */
    internal fun clearAvatar(contactId: Long) {
        val old = loadContact(contactId)?.avatarKey ?: return
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { putNull("avatar_key") }, "id = ?", arrayOf(contactId))
        attachments.delete(old)
    }

    private fun replaceAvatar(contactId: Long, bmp: android.graphics.Bitmap): Boolean {
        // New key on every change: screens never show the old photo from the cache.
        val key = "avatar_${contactId}_" + UUID.randomUUID().toString().replace("-", "").take(12)
        if (runCatching { attachments.saveAvatar(key, bmp) }.isFailure) return false
        val old = loadContact(contactId)?.avatarKey
        db.update("contacts", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("avatar_key", key) }, "id = ?", arrayOf(contactId))
        old?.let(attachments::delete)
        notifyChanged()
        return true
    }

    /** Personal info about the contact (mine only, never sent). Empty fields removed. */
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

    // ================================================================ Edited messages

    /**
     * Edits one of my text messages, or the caption of one of my photos/videos/files. If it had
     * not been sent yet it is simply replaced; otherwise the previous version stays in the history
     * (visible on both phones) and the edit is sent to the contact as soon as reachable.
     * A caption can be changed but not added or removed (older versions only accept non-empty
     * edits, and only for texts: they simply ignore caption edits).
     */
    suspend fun editMyMessage(messageId: Long, newText: String) = io {
        val m = loadMessage(messageId) ?: return@io
        if (!m.outgoing) return@io
        val isCaption = m.kind == MessageKind.FILE
        val old = if (isCaption) m.caption ?: return@io else m.body
        if (!isCaption && m.kind != MessageKind.TEXT) return@io
        if (isCaption && m.isViewOnce) return@io
        val text = if (isCaption) cleanCaption(newText) else newText.trim()
        require(!text.isNullOrEmpty() && text.length <= MAX_TEXT_CHARS) { "Testo non valido" }
        if (old == text) return@io
        val field = if (isCaption) "caption" else "body"
        // Scheduled (1:1 or group): nobody has it yet, simply replaced (if it was not released meanwhile).
        if (m.state == MessageState.SCHEDULED && db.update("messages", SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply { put(field, text) }, "id = ? AND state = ?",
                arrayOf<Any>(messageId, MessageState.SCHEDULED.name)) > 0) {
            notifyChanged()
            return@io
        }
        if (groups.isGroup(m.contactId)) {
            if (!groups.isActiveGroup(m.contactId)) return@io
            var resigned = false
            db.beginTransaction()
            try {
                if (groups.neverSent(messageId)) {
                    // Nobody has it yet: it goes out already edited, re-signed (no history).
                    db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put(field, text) },
                        "id = ?", arrayOf(messageId))
                    groups.resignEdited(messageId)
                    resigned = true
                } else {
                    groups.keepSignedBody(m)
                    val now = System.currentTimeMillis()
                    db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                        put(field, text)
                        put("edited_at", now)
                        put("edit_history", encodeHistory(m.editHistory + EditedVersion(old, now)))
                    }, "id = ?", arrayOf(messageId))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            groups.broadcastEdit(m, text, everyone = resigned)
            notifyChanged()
            requestWork()
            return@io
        }
        // Not received by anyone (a Vault note, or still queued): simply replaced, nothing to
        // track. Vault notes are saved as SENT, hence no state check for them; in chats the send
        // may start meanwhile, so if it is no longer queued the edit is tracked and sent instead.
        val replaced = when {
            isVault(m.contactId) -> db.update("messages", SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply { put(field, text) }, "id = ?", arrayOf<Any>(messageId)) > 0
            m.state == MessageState.QUEUED || m.state == MessageState.SCHEDULED -> db.update("messages", SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply { put(field, text) }, "id = ? AND state = ?", arrayOf<Any>(messageId, m.state.name)) > 0
            else -> false
        }
        if (!replaced) {
            val now = System.currentTimeMillis()
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put(field, text)
                put("edited_at", now)
                put("edit_history", encodeHistory(m.editHistory + EditedVersion(old, now)))
                put("edit_sync", 1)
            }, "id = ?", arrayOf(messageId))
            requestWork()
        }
        notifyChanged()
    }

    class PendingEdit(val messageId: Long, val uuid: String, val text: String, val editedAt: Long)

    /** My edits still to send to this contact (for files: the new caption). */
    suspend fun pendingEdits(contactId: Long): List<PendingEdit> = io {
        db.query(
            "SELECT id, uuid, $EDITED_TEXT, edited_at FROM messages WHERE contact_id = ? AND outgoing = 1 AND edit_sync = 1 LIMIT 200",
            arrayOf(contactId)
        ).use { c -> buildList { while (c.moveToNext()) add(PendingEdit(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))) } }
    }

    /** Edit sent. If the text changed again in the meantime, it stays to be sent. */
    suspend fun markEditSent(e: PendingEdit) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("edit_sync", 0) },
            "id = ? AND $EDITED_TEXT = ?", arrayOf<Any>(e.messageId, e.text))
    }

    /**
     * The contact edited one of their messages (or a caption): new text, and the previous one
     * stays in the history (so nobody can change what they wrote without leaving a trace).
     */
    suspend fun incomingEdit(contact: Contact, uuid: String, text: String) = io {
        if (contact.blocked) return@io
        val m = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind IN (?, ?)",
            arrayOf<Any>(contact.id, uuid, MessageKind.TEXT.name, MessageKind.FILE.name)
        ).use { if (it.moveToFirst()) it.toMessage() else null } ?: return@io
        if (m.state == MessageState.REJECTED) return@io
        applyIncomingEdit(m, text)
    }

    /**
     * Applies a received edit (1:1 or group): texts change the body, files the caption (only if
     * they already had one, never on "view once"). Caller has already checked the author.
     */
    internal fun applyIncomingEdit(m: Message, raw: String) {
        val isCaption = m.kind == MessageKind.FILE
        val old = if (isCaption) m.caption ?: return else m.body
        if (isCaption && m.isViewOnce) return
        val text = if (isCaption) cleanCaption(raw) ?: return else raw
        if (old == text) return
        val now = System.currentTimeMillis()
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put(if (isCaption) "caption" else "body", text)
            put("edited_at", now)
            put("edit_history", encodeHistory(m.editHistory + EditedVersion(old, now)))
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

    // ================================================================ Reactions

    /**
     * My reaction to a message ([emoji] = null removes it). It is sent to the contact as soon as
     * reachable (reaction_sync = 1).
     */
    suspend fun setMyReaction(messageId: Long, emoji: String?) = io {
        val m = loadMessage(messageId) ?: return@io
        if (groups.isGroup(m.contactId)) {
            // Group: the reaction is queued right away for all members.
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

    /** My reactions still to send to this contact. */
    suspend fun pendingReactions(contactId: Long): List<PendingReaction> = io {
        db.query(
            "SELECT id, uuid, my_reaction FROM messages WHERE contact_id = ? AND reaction_sync = 1 LIMIT 200",
            arrayOf(contactId)
        ).use { c -> buildList { while (c.moveToNext()) add(PendingReaction(c.getLong(0), c.getString(1), if (c.isNull(2)) null else c.getString(2))) } }
    }

    /** Reaction sent. If the user changed it in the meantime, it stays to be sent. */
    suspend fun markReactionSent(r: PendingReaction) = io {
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply { put("reaction_sync", 0) },
            "id = ? AND COALESCE(my_reaction, '') = ?", arrayOf<Any>(r.messageId, r.emoji.orEmpty()))
    }

    /** A reaction and who added it ([name] null = me). */
    class ReactionEntry(val name: String?, val emoji: String)

    /** Who reacted to a message and with what (mine first). */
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

    /** The contact reacted (or removed their reaction) to a message in the chat. */
    suspend fun incomingReaction(contact: Contact, uuid: String, emoji: String?) = io {
        if (contact.blocked) return@io
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("their_reaction", emoji)
        }, "contact_id = ? AND uuid = ? AND state NOT IN (?, ?)",
            arrayOf<Any>(contact.id, uuid, MessageState.PENDING_APPROVAL.name, MessageState.REJECTED.name))
        notifyChanged()
    }

    // ================================================================ Read receipts

    /** Messages received from a contact and not yet seen (including those to accept). */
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
     * The chat is open on screen: received (and accepted) messages become "seen".
     * With [sendReceipts] the receipt is queued for the sender (seen = 1), otherwise they are
     * only marked as handled (seen = 2) and the sender will know nothing.
     */
    suspend fun markChatSeen(contactId: Long, receiptsEnabled: Boolean) = io {
        // In groups the receipt goes to each author (group queue): here messages are only handled.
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
            // Without this the chat list would keep showing the unread dot when going back
            // (it only refreshed at the next change).
            notifyChanged()
            if (rows > 0 && receiptsEnabled) requestWork()
        }
    }

    /**
     * My timed messages just read (read receipt): my copy starts the countdown too, so it
     * disappears from all phones at roughly the same time.
     */
    internal fun startSenderTimers(where: String, args: Array<Any>, now: Long) {
        db.execSQL(
            "UPDATE messages SET expires_at = ? + expire_ms WHERE outgoing = 1 AND expire_ms IS NOT NULL AND expires_at IS NULL AND $where",
            arrayOf<Any>(now, *args),
        )
        shareGroupTimers()
    }

    /**
     * Timed photos/videos sent together ([Message.timedGroup]): as soon as one has its timer, all
     * the others of the same batch (same chat, same direction and, in groups, same author) get the
     * SAME expiry: they disappear together, counted from the reading of the first. This also
     * applies to an item that arrived later (still downloading when the first was seen).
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
     * Received timed messages: the countdown starts when I have seen them, i.e. with the chat
     * open. A file counts as seen only once it has fully arrived (before that there is nothing to
     * see); a "view once" not yet opened waits. Returns how many timers were started.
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
        // Photos/videos sent together: the first one seen starts everyone's timer.
        if (pending.isNotEmpty()) shareGroupTimers()
        return pending.size
    }


    /** Ids of seen messages whose read receipt has not been sent yet. */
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

    /** The contact read these messages: double tick. */
    suspend fun markRead(contactId: Long, uuids: List<String>) = io {
        val now = System.currentTimeMillis()
        uuids.chunked(200).forEach { chunk ->
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.READ.name)
            }, "contact_id = ? AND outgoing = 1 AND uuid IN (${chunk.joinToString(",") { "?" }})",
                arrayOf<Any>(contactId, *chunk.toTypedArray()))
            // Read implies delivered: if the delivery receipt had not arrived, same time.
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

    /** Saves an incoming text. Returns null if it was a duplicate (already received). */
    suspend fun incomingText(contact: Contact, uuid: String, body: String, replyTo: String? = null, expireMs: Long? = null): Message? = io {
        // Already received, or deleted "for everyone" by the author before it arrived.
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
     * Announcement of a file (without content). Returns the created message, or null if it was
     * a duplicate. Initial state:
     * - untrusted contact → PENDING_APPROVAL (the download starts only after acceptance)
     * - auto-download enabled for that type → REQUESTED (requested right away)
     * - otherwise → OFFERED ("Download" button)
     */
    suspend fun incomingFileOffer(
        contact: Contact, uuid: String, name: String, mime: String, size: Long, sha256: ByteArray, autoDownload: Boolean,
        replyTo: String? = null, expireMs: Long? = null, viewOnce: Boolean = false, caption: String? = null,
        timedGroup: String? = null, waveform: String? = null,
    ): Message? = io {
        if (contact.blocked || messageExists(contact.id, uuid) || isTombstoned(contact.id, uuid)) return@io null
        unarchive(contact.id)
        val state = when {
            !contact.autoAccept -> MessageState.PENDING_APPROVAL
            // "View once": always downloaded (it is opened only once, inside Kumo).
            autoDownload || viewOnce -> MessageState.REQUESTED
            else -> MessageState.OFFERED
        }
        val id = db.insert("messages", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            putExpiry(expireMs)
            putTimedGroup(expireMs, timedGroup)
            cleanCaption(caption)?.let { put("caption", it) }
            if (mime.startsWith("audio/")) Waveform.clean(waveform)?.let { put("waveform", it) }
            // "View once" applies whatever the inferred type: it must never end up among normal files.
            if (viewOnce) put("view_once", 1)
            // Auto-download: the message appears (and is notified) only when the file has arrived.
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
        // Arrived after the first of its batch was seen: same expiry as the others.
        if (timedGroup != null) shareGroupTimers()
        notifyChanged()
        loadMessage(id)
    }

    /** [gid] = group id if the file was sent in a group. */
    class DownloadRequest(val messageId: Long, val uuid: String, val size: Long, val gid: ByteArray? = null)

    /** Files to request from the sender (download requested, not yet arrived). */
    suspend fun downloadRequests(contactId: Long): List<DownloadRequest> = io {
        db.query(
            "SELECT id, uuid, file_size FROM messages WHERE contact_id = ? AND outgoing = 0 AND state = ?",
            arrayOf<Any>(contactId, MessageState.REQUESTED.name)
        ).use { c -> buildList { while (c.moveToNext()) add(DownloadRequest(c.getLong(0), c.getString(1), c.getLong(2))) } }
    }

    /** No space for this file: it stays to download and is no longer requested automatically. */
    suspend fun markNoSpace(messageId: Long) = io {
        fileUuids("id = ?", arrayOf(messageId)).forEach(attachments::delete)
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("state", MessageState.NO_SPACE.name)
            put("transferred", 0)
            put("hidden", 0) // the user must see it to free space and retry
        }, "id = ?", arrayOf(messageId))
        notifyChanged()
    }

    // ================================================================ Storage usage

    /** Space used by Kumo: attachments actually present on disk, per chat and per category. */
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
     * Deletes the attachments matching the filters (null = no filter) and their messages.
     * Returns how many messages were deleted and the bytes freed.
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

    /** One of our files sent to [contactId], to serve their download request. */
    suspend fun outgoingFile(contactId: Long, uuid: String): Message? = io {
        db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 1 AND kind = 'FILE'",
            arrayOf<Any>(contactId, uuid)
        ).use { if (it.moveToFirst()) it.toMessage() else null }
    }

    /** Result of [beginIncomingFile]: message id and whether the file had been announced before. */
    class IncomingFileSlot(val messageId: Long, val fromOffer: Boolean)

    /**
     * Prepares to receive a file's content. Returns null if the data must be discarded
     * (already received, not requested or not yet accepted by the user).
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
            // Only files announced AND requested (or an interrupted transfer) may arrive.
            if (state != MessageState.REQUESTED.name && state != MessageState.RECEIVING.name) return@io null
            // The content must match the announcement exactly.
            if (existing[2] as Long != size || !(existing[3] as ByteArray?).contentEquals(sha256)) return@io null
            db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                put("state", MessageState.RECEIVING.name)
                put("transferred", 0)
            }, "id = ?", arrayOf(id))
            notifyChanged()
            return@io IncomingFileSlot(id, fromOffer = true)
        }
        if (isTombstoned(contact.id, uuid)) return@io null // deleted "for everyone" by the author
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

    /** Is the message still hidden (auto-downloading file not yet arrived)? */
    suspend fun isHidden(messageId: Long): Boolean = io {
        db.query("SELECT hidden FROM messages WHERE id = ?", arrayOf(messageId))
            .use { it.moveToFirst() && it.getLong(0) == 1L }
    }

    /** File arrived and verified. If it had been announced, the user had already accepted it. */
    suspend fun completeIncomingFile(contact: Contact, slot: IncomingFileSlot): Message? = io {
        val wasHidden = loadMessage(slot.messageId)?.takeIf { it.hidden }
        db.update("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            put("hidden", 0) // now it can be opened: it appears in the chat
            if (wasHidden != null) {
                // It appears now: at the bottom of the chat (not among already-read messages) and, if timed,
                // the countdown starts from now, not from when it was only announced.
                // (If timed, the countdown starts when I see it: see startReadTimers.)
                put("timestamp", System.currentTimeMillis())
            }
            put("state", (if (slot.fromOffer) MessageState.RECEIVED else incomingState(contact)).name)
        }, "id = ?", arrayOf(slot.messageId))
        notifyChanged()
        loadMessage(slot.messageId)
    }

    /**
     * Interrupted transfer or invalid file: partial data deleted. An announced file goes back to
     * "requested" and will be requested again at the next connection.
     */
    suspend fun abortIncomingFile(slot: IncomingFileSlot) = io {
        // Only a transfer still in progress: a file already arrived and verified is never touched.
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

    // ================================================================ Demo data (debug only)

    /**
     * DEBUG BUILDS ONLY: adds made-up chats (see [DemoData]) for the Google Play screenshots.
     * In release it does nothing (and R8 removes the code). Demo contacts have random keys and
     * no queued messages: they are never contacted.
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

    // ================================================================ Internals

    /**
     * A new message brings the chat back to the main list, so it is not missed.
     * NEVER for a blocked contact: their archived chat stays hidden (check repeated here in the
     * database, even if a block arrived right while the message was being processed).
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
        timedGroup: String? = null, waveform: String? = null, scheduledAt: Long? = null,
    ) {
        // Nothing is sent in the Vault: the note is "saved" immediately, no queue.
        val vault = isVault(contactId)
        val group = groups.isGroup(contactId)
        // Scheduled: stays on this phone only (no queue, no group fan-out) until [releaseDueScheduled].
        val schedule = if (vault) null else scheduledAt?.takeIf { it > System.currentTimeMillis() }
        require(schedule == null || schedule <= System.currentTimeMillis() + MAX_SCHEDULE_AHEAD_MS) { "Troppo avanti" }
        // Group left (or I was removed from it): no more writing.
        check(!group || groups.isActiveGroup(contactId)) { "Gruppo non attivo" }
        // Timed message (chosen for THIS message): it will disappear from all phones. The countdown
        // starts when it is read (here too: at the read receipt, see markRead).
        val timer = if (vault) null else expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS }
        val messageId = db.insert("messages", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
            timer?.let { put("expire_ms", it) }
            putTimedGroup(timer, timedGroup)
            caption?.let { put("caption", it) }
            waveform?.let { put("waveform", it) }
            if (viewOnce) put("view_once", 1)
            put("uuid", uuid)
            put("contact_id", contactId)
            put("outgoing", 1)
            put("kind", kind.name)
            put("body", body)
            put("file_mime", mime)
            put("file_size", size)
            put("file_sha256", sha)
            // A scheduled message sits at its time in the chat (after everything else until then).
            put("timestamp", schedule ?: System.currentTimeMillis())
            schedule?.let { put("scheduled_at", it) }
            put("state", (when { vault -> MessageState.SENT; schedule != null -> MessageState.SCHEDULED; else -> MessageState.QUEUED }).name)
            put("reply_to", replyTo?.takeIf(Sanitize::isValidId))
        })
        if (schedule != null) {
            notifyChanged()
            scheduleChanged()
            return
        }
        if (group) groups.fanOut(contactId, messageId)
        notifyChanged()
        if (!vault) requestWork(if (group) null else contactId)
    }

    /** SHA-256 hash of an outgoing file (for the transfer header). */
    suspend fun fileSha256(messageId: Long): ByteArray? = io {
        db.query("SELECT file_sha256 FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }
    }

    /** Expected SHA-256 of an incoming file. */
    suspend fun expectedSha256(messageId: Long): ByteArray? = fileSha256(messageId)

    /** Storage keys of the attachments matching the filter (to delete them from disk). */
    private fun fileUuids(where: String, args: Array<Any>): List<String> =
        db.query("SELECT uuid, contact_id, outgoing FROM messages WHERE kind = 'FILE' AND $where", args)
            .use { c -> buildList { while (c.moveToNext()) add(storageKey(c.getString(0), c.getLong(1), c.getLong(2) == 1L)) } }

    /**
     * Incoming auto-downloading file, still hidden: for the sender it is not "delivered" until
     * it is complete (nothing is visible here yet).
     */
    internal fun isAwaitingFile(chatId: Long, uuid: String): Boolean =
        db.query(
            "SELECT 1 FROM messages WHERE contact_id = ? AND uuid = ? AND outgoing = 0 AND kind = 'FILE' AND hidden = 1",
            arrayOf<Any>(chatId, uuid)
        ).use { it.moveToFirst() }

    suspend fun awaitingFile(contactId: Long, uuid: String): Boolean = io { isAwaitingFile(contactId, uuid) }

    /**
     * System notice in a group chat (see [GroupEvent]): on this phone only, already "seen"
     * (no unread dot nor read receipts). [actor] null = me.
     */
    /** Call notice in the chat (see [GroupEvent.CALL_DONE]). */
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
            // [timestamp] = in place of the deleted message, not at the bottom of the chat.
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
        // Always in time order (the one shown in the bubble): the conversation reads in sequence.
        // On equal times, in groups the chain decides (counter, then id: the same on all phones).
        val order = if (groups.isGroup(contactId)) "timestamp, COALESCE(lamport, 0), uuid" else "timestamp, id"
        // Expired timed messages disappear from the chat right away (the real cleanup deletes them shortly after).
        val list = db.query(
            "SELECT * FROM messages WHERE contact_id = ? AND state != ? AND hidden = 0 AND (expires_at IS NULL OR expires_at > ?) ORDER BY $order",
            arrayOf<Any>(contactId, MessageState.REJECTED.name, System.currentTimeMillis())
        ).use { c -> buildList { while (c.moveToNext()) add(c.toMessage()) } }
        if (list.none { it.replyTo != null }) return list
        // Replies: the quoted message is looked up in the same chat (same id on both phones).
        // One still to be accepted is not shown in the quote (the content stays hidden).
        val byUuid = list.associateBy { it.uuid }
        return list.map { m ->
            val q = m.replyTo?.let(byUuid::get)?.takeIf { it.state != MessageState.PENDING_APPROVAL } ?: return@map m
            m.copy(quoted = q)
        }
    }

    private fun loadChats(archived: Boolean?, hidden: Boolean = false): List<ChatSummary> {
        // The Vault is not a chat: it opens from its button, never from the list. Group members
        // who are not my contacts have no chat. Hidden chats only in their own list (any archive state).
        val archivedClause = if (archived == null) "" else "archived = ${if (archived) 1 else 0} AND "
        val contacts = db.query(
            "SELECT * FROM contacts WHERE $archivedClause hidden_chat = ? AND status NOT IN (?, ?) ORDER BY name COLLATE NOCASE",
            arrayOf<Any>(if (hidden) 1 else 0, ContactStatus.VAULT.name, ContactStatus.GROUP_PEER.name)
        )
            .use { c -> buildList { while (c.moveToNext()) add(c.toContact()) } }
        val drafts = db.query("SELECT id, draft FROM contacts WHERE draft IS NOT NULL")
            .use { c -> buildMap { while (c.moveToNext()) put(c.getLong(0), c.getString(1)) } }
        return contacts.map { contact ->
            val last = db.query(
                // Scheduled messages (dated in the future) are not the last message yet.
                "SELECT * FROM messages WHERE contact_id = ? AND state NOT IN (?, ?) AND hidden = 0 AND (expires_at IS NULL OR expires_at > ?) ORDER BY timestamp DESC, id DESC LIMIT 1",
                arrayOf<Any>(contact.id, MessageState.REJECTED.name, MessageState.SCHEDULED.name, System.currentTimeMillis())
            ).use { if (it.moveToFirst()) it.toMessage() else null }
                // Groups: mentions in the preview with the names I chose.
                ?.let { m -> if (contact.isGroup && m.kind == MessageKind.TEXT) m.copy(body = groups.plainMentions(contact.id, m.body)) else m }
            val pending = db.query(
                "SELECT COUNT(*) FROM messages WHERE contact_id = ? AND state = ?",
                arrayOf<Any>(contact.id, MessageState.PENDING_APPROVAL.name)
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            ChatSummary(contact, last, pending, countUnread(contact.id), oldestQueued(contact.id), drafts[contact.id])
        }.sortedWith(
            // Pinned first (in the order they were pinned), then the others newest first.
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
        hiddenChat = getColumnIndex("hidden_chat").let { it >= 0 && getInt(it) == 1 },
        postQuantum = getColumnIndex("pq").let { it >= 0 && getInt(it) == 1 },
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
        waveform = getColumnIndex("waveform").let { if (it < 0 || isNull(it)) null else getString(it) },
        transcript = getColumnIndex("transcript").let { if (it < 0 || isNull(it)) null else getString(it) },
        scheduledAt = getColumnIndex("scheduled_at").let { if (it < 0 || isNull(it)) null else getLong(it) },
    )

    companion object {
        /** Caption of a photo/video/file: at most this many characters. */
        const val MAX_CAPTION_CHARS = 1024

        /**
         * Cleaned caption (incoming ones too): no control characters (newlines allowed),
         * limited length, null if empty.
         */
        fun cleanCaption(raw: String?): String? =
            raw?.filter { !it.isISOControl() || it == '\n' }?.trim()?.take(MAX_CAPTION_CHARS)?.takeIf { it.isNotBlank() }

        /** The sender never learned the timed message was read: their copy disappears anyway after this long. */
        const val TIMED_SENDER_MAX_MS = 30L * 24 * 60 * 60 * 1000

        const val INVITE_VALIDITY_HOURS = 48L
        /** Secure-chat invite sent inside the Fast chat: the other person receives it as soon as reachable. */
        const val TWIN_INVITE_VALIDITY_MS = 30L * 24 * 60 * 60 * 1000
        const val QR_VALIDITY_MINUTES = 15L
        const val MAX_FILE_SIZE = 100L * 1024 * 1024 // 100 MB
        /** Maximum text per message: always fits in a single encrypted frame (64 KB). */
        /**
         * Maximum length of a text I write: with emoji and special characters (up to 6 bytes each
         * once encoded) it still stays under the 64 KB of an encrypted packet. With 16,000
         * characters a text full of symbols could exceed it: the connection dropped and the message
         * was retried forever.
         */
        const val MAX_TEXT_CHARS = 10_000

        /** Scheduled messages: at most a year ahead. */
        const val MAX_SCHEDULE_AHEAD_MS = 366L * 24 * 60 * 60 * 1000
        /** Incoming texts up to 16,000 characters are still accepted (older versions). */
        const val MAX_INCOMING_TEXT_CHARS = 16_000
        /** SQL: the editable text of a message (body for texts, caption for files). */
        private const val EDITED_TEXT = "CASE WHEN kind = 'FILE' THEN caption ELSE body END"
        /** After 24 hours an auto-downloading file not yet arrived is shown anyway. */
        const val HIDDEN_MAX_MS = 24 * 60 * 60_000L
        /** Previous versions kept for each message (the most recent). */
        const val MAX_EDIT_HISTORY = 20
        /** Chats that can be pinned at the top of the list. */
        const val MAX_PINNED = 4
        const val MAX_EXTRA_FIELDS = 30
        private const val AVATAR_SOURCE_PX = 1024
        /** Group photo sent to members: max side and size (fits in a single encrypted message). */
        private const val GROUP_PHOTO_PX = 256
        /** My profile photo as I store it (sharp even enlarged); contacts get it at 256 px. */
        private const val MY_PHOTO_PX = 512
        internal const val MAX_GROUP_PHOTO_BYTES = 36 * 1024
        /** Sent "view once": my copy is kept at most 14 days (for whoever still has to download it). */
        private const val VIEW_ONCE_KEEP_MS = 14L * 24 * 60 * 60 * 1000
        /** Ids of deleted group messages: 60 days are enough (sync only looks at the latest ones). */
        private const val TOMBSTONE_KEEP_MS = 60L * 24 * 60 * 60 * 1000
        /** "Delete for everyone" for messages not yet arrived: at most this many per chat (or per member). */
        private const val MAX_EARLY_DELETES = 500

        /** Messages not yet (or never) on the phone: they cannot be forwarded or used as a photo. */
        private val NOT_FORWARDABLE = setOf(
            MessageState.PENDING_APPROVAL, MessageState.REJECTED, MessageState.OFFERED,
            MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
        )
    }
}
