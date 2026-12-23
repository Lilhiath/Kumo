package com.example.tuio.net

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.example.tuio.R
import com.example.tuio.crypto.SecureChannel
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.ChatSummary
import com.example.tuio.data.Locations
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.data.Polls
import com.example.tuio.data.TuIoRepository
import com.example.tuio.link.LinkProtocol
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The chats a linked computer sees, served over its session. What it can reach is exactly the main
 * chat list of the phone (and its archived chats, to computers that ask): never hidden chats or the
 * Vault, nor invites coming from them, and nothing at all while
 * the anti-coercion PIN's empty Kumo is open ([decoy]): then the computer sees an empty Kumo too.
 * Message contents are only ever sent inside the session (never logged).
 *
 * Attachments are fetched one message at a time, only for messages currently on the computer's
 * screen, never "view once" ones; originals only where the phone itself allows saving (not timed).
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
class LinkedChatServer(
    /** For texts the phone writes itself (calls, group notices, chat states), in its language. */
    private val context: android.content.Context,
    private val repo: TuIoRepository,
    private val attachments: AttachmentStore,
    private val decoy: StateFlow<Boolean>,
    private val readReceipts: () -> Boolean,
    /** Contacts connected to this phone right now. */
    private val online: StateFlow<Set<Long>>,
    private val channel: SecureChannel,
    private val scope: CoroutineScope,
    /** Closes a contact's session once blocked from the computer (as the phone's Block does). */
    private val disconnect: (Long) -> Unit = {},
    /** Files accepted from the computer start downloading by the phone's own settings. */
    private val autoDownload: (String?) -> Boolean = { false },
    /** Deletes a chat as the phone's "Delete chat" does (session closed, wallpaper forgotten). */
    private val deleteChat: (Long) -> Unit = {},
) {
    @Volatile private var visible: Set<Long> = emptySet()
    /** The contacts behind [visible], as last sent (pictures and cards are served only for these). */
    @Volatile private var visibleContacts: Map<Long, com.example.tuio.data.Contact> = emptyMap()
    /** Messages of the open chat as last sent to the computer: the only ones whose files it can get. */
    @Volatile private var served: Map<Long, Message> = emptyMap()
    @Volatile private var servedChat: Long? = null
    @Volatile private var broken = false
    private var chatsJob: Job? = null
    private var openJob: Job? = null

    /** Small transfers (thumbnails, photos, voice notes) don't wait behind a large file being saved. */
    private val small = Channel<Get>(SMALL_QUEUE)
    private val large = Channel<Get>(LARGE_QUEUE)
    private val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** [m] = a message of the open chat; for [LinkProtocol.W_PHOTO] null, with the [chat] instead. */
    private class Get(val req: String, val what: String, val m: Message?, val chat: Long = 0)

    /** A file arriving from the computer, written encrypted into the store as it comes ([staged]). */
    private class Upload(
        val chat: Long, val name: String, val caption: String?, val size: Long, val staged: String, val out: OutputStream,
        val expireMs: Long? = null, val viewOnce: Boolean = false,
    ) {
        var received = 0L
    }
    private val uploads = ConcurrentHashMap<String, Upload>()

    init {
        scope.launch { for (g in small) serve(g) }
        scope.launch { for (g in large) serve(g) }
        // Uploads cut by a crash or a kill (the session's own are removed in close()).
        scope.launch { runCatching { attachments.deleteStale(STAGED_PREFIX, STALE_STAGED_MS) } }
    }

    /** The session ended: unfinished uploads are discarded. */
    fun close() {
        for (req in uploads.keys.toList()) abortUpload(req, tell = false)
    }

    /** A request from the computer. */
    fun handle(msg: Map<String, String>) {
        when (msg["t"]) {
            LinkProtocol.T_SUB_CHATS -> subscribeChats(archived = msg["arch"] == "1")
            LinkProtocol.T_FIND -> find(msg)
            LinkProtocol.T_PEOPLE -> people(msg)
            LinkProtocol.T_OPEN -> open(
                msg["chat"]?.toLongOrNull(),
                (msg["limit"]?.toIntOrNull() ?: LinkProtocol.MSG_WINDOW).coerceIn(1, LinkProtocol.MSG_MAX),
                pend = msg["pend"] == "1",
            )
            LinkProtocol.T_SEND -> {
                val chat = msg["chat"]?.toLongOrNull()
                val text = msg["text"]?.trim().orEmpty()
                // A reply quotes a message the computer has on screen (by its id there).
                val replyTo = msg["reply"]?.let { id ->
                    id.toLongOrNull()?.let { servedMessage(chat, it) }?.takeIf { it.state != MessageState.PENDING_APPROVAL }?.uuid ?: ""
                }
                // Timed and scheduled (CAP_EXTRA): out of range is refused, never sent without them.
                val exp = msg["exp"]?.let { it.toLongOrNull()?.takeIf(::validTimer) ?: -1L }
                val at = msg["at"]?.let { phoneTime(msg, "at")?.takeIf(::validSchedule) ?: -1L }
                if (chat == null || chat !in visible || decoy.value || text.isEmpty() || text.length > TuIoRepository.MAX_TEXT_CHARS ||
                    replyTo == "" || exp == -1L || at == -1L || (exp != null && at != null)) {
                    send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_SEND))
                } else scope.launch {
                    runCatching { repo.sendText(chat, text, replyTo = replyTo, expireMs = exp, scheduledAt = at) }
                        .onFailure { send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_SEND)) }
                }
            }
            LinkProtocol.T_CHAT_ACT -> chatAction(msg)
            LinkProtocol.T_MSG_ACT -> messageAction(msg)
            LinkProtocol.T_MSG_INFO -> {
                val chat = msg["chat"]?.toLongOrNull()
                val m = msg["id"]?.toLongOrNull()?.let { servedMessage(chat, it) }
                if (chat == null || m == null || m.state == MessageState.PENDING_APPROVAL || m.kind == MessageKind.EVENT) {
                    send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_MSG_INFO))
                } else scope.launch {
                    runCatching { messageInfo(chat, m) }.onFailure { send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_MSG_INFO)) }
                }
            }
            LinkProtocol.T_SEEN -> {
                val chat = msg["chat"]?.toLongOrNull() ?: return
                if (chat in visible) scope.launch { runCatching { repo.markChatSeen(chat, readReceipts()) } }
            }
            LinkProtocol.T_GET -> get(msg)
            LinkProtocol.T_PUT -> putBegin(msg)
            LinkProtocol.T_PUT_DATA -> putData(msg)
            LinkProtocol.T_PUT_END -> msg["req"]?.let(::putEnd)
            LinkProtocol.T_SEND_POLL -> {
                val chat = msg["chat"]?.toLongOrNull()
                val options = (0 until LinkProtocol.POLL_MAX_OPTIONS).mapNotNull { msg["o$it"] }
                // Polls exist in groups only, as on the phone.
                val body = Polls.encode(msg["q"].orEmpty(), options, msg["multi"] == "1")
                sendBody(chat, body?.takeIf { chat != null && visibleContacts[chat]?.isGroup == true }, LinkProtocol.T_SEND_POLL)
            }
            LinkProtocol.T_SEND_LOCATION -> {
                val chat = msg["chat"]?.toLongOrNull()
                val lat = msg["lat"]?.toDoubleOrNull()
                val lon = msg["lon"]?.toDoubleOrNull()
                val body = if (lat != null && lon != null) Locations.encode(lat, lon, msg["label"].orEmpty()) else null
                sendBody(chat, body, LinkProtocol.T_SEND_LOCATION)
            }
            LinkProtocol.T_INFO -> {
                val chat = msg["chat"]?.toLongOrNull() ?: return
                if (chat in visible && !decoy.value) scope.launch { runCatching { info(chat) } }
            }
            LinkProtocol.T_CANCEL -> msg["req"]?.let {
                if (uploads.containsKey(it)) { abortUpload(it, tell = false); return }
                // Cancels of transfers that already ended would pile up: keep the set small.
                if (cancelled.size > MAX_CANCELLED) cancelled.clear()
                if (it.length <= MAX_REQ) cancelled += it
            }
        }
    }

    /** A poll or a place, already encoded as the phone sends it (null = invalid: refused). */
    private fun sendBody(chat: Long?, body: String?, what: String) {
        if (chat == null || chat !in visible || decoy.value || body == null || body.length > TuIoRepository.MAX_TEXT_CHARS) {
            send(mapOf("t" to LinkProtocol.T_ERROR, "what" to what))
            return
        }
        scope.launch {
            runCatching { repo.sendText(chat, body) }.onFailure { send(mapOf("t" to LinkProtocol.T_ERROR, "what" to what)) }
        }
    }

    // ------------------------------------------------------------ Actions from the computer

    /** A message of [chat] as last sent to the computer (the only ones it can act on). */
    private fun servedMessage(chat: Long?, id: Long): Message? =
        served[id]?.takeIf { chat != null && chat == servedChat && chat in visible && !decoy.value }

    /** I can still write in [c]: not blocked or still invited, and (groups) still a member. */
    private fun canAct(c: com.example.tuio.data.Contact): Boolean =
        !c.blocked && !c.isInvited && (!c.isGroup || repo.groups.isActiveGroup(c.id))

    /**
     * The same chat actions as the phone's long press, minus the irreversible ones (clear, delete)
     * and hiding (which needs the Kumo PIN on the phone itself).
     */
    private fun chatAction(msg: Map<String, String>) {
        val chat = msg["chat"]?.toLongOrNull()
        val a = msg["a"].orEmpty()
        val c = chat?.let { visibleContacts[it] }
        fun refuse() = send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_CHAT_ACT, "a" to a.take(MAX_REQ)))
        if (chat == null || c == null || chat !in visible || decoy.value) return refuse()
        if (a in GROUP_ACTIONS) return groupAction(chat, c, a, msg, ::refuse)
        val until = phoneTime(msg, "until")
        val name = msg["name"]?.trim().orEmpty()
        val valid = when (a) {
            LinkProtocol.A_PIN, LinkProtocol.A_UNPIN, LinkProtocol.A_ARCHIVE, LinkProtocol.A_UNMUTE -> true
            LinkProtocol.A_MUTE -> until != null && until > System.currentTimeMillis()
            // A group is left, not blocked; its name is the one its admins chose.
            LinkProtocol.A_BLOCK -> !c.isGroup && !c.blocked
            LinkProtocol.A_UNBLOCK -> !c.isGroup && c.blocked
            LinkProtocol.A_RENAME -> !c.isGroup && name.isNotEmpty() && name.length <= LinkProtocol.NAME_MAX
            LinkProtocol.A_ACCEPT_ALL -> !c.isGroup
            LinkProtocol.A_UNPIN_MSG -> c.pinnedMessage != null && canAct(c)
            LinkProtocol.A_UNARCHIVE -> c.archived
            LinkProtocol.A_CLEAR, LinkProtocol.A_DELETE_CHAT -> true
            LinkProtocol.A_AUTO_ON, LinkProtocol.A_AUTO_OFF, LinkProtocol.A_CALLS_OFF, LinkProtocol.A_CALLS_ON -> !c.isGroup
            LinkProtocol.A_NOTES -> !c.isGroup && notes(msg) != null
            LinkProtocol.A_DRAFT -> msg["text"].orEmpty().length <= TuIoRepository.MAX_TEXT_CHARS
            else -> false
        }
        if (!valid) return refuse()
        scope.launch {
            val ok = runCatching {
                when (a) {
                    LinkProtocol.A_PIN -> repo.setPinned(chat, true)
                    LinkProtocol.A_UNPIN -> repo.setPinned(chat, false)
                    LinkProtocol.A_ARCHIVE -> {
                        // An archived chat does not stay pinned at the top (as on the phone).
                        if (c.isPinned) repo.setPinned(chat, false)
                        repo.setArchived(chat, true)
                        true
                    }
                    LinkProtocol.A_MUTE -> { repo.setMuted(chat, until); true }
                    LinkProtocol.A_UNMUTE -> { repo.setMuted(chat, null); true }
                    LinkProtocol.A_BLOCK -> {
                        repo.setBlocked(chat, true)
                        // Any open session is closed right away: from now on nothing arrives.
                        disconnect(chat)
                        true
                    }
                    LinkProtocol.A_UNBLOCK -> { repo.setBlocked(chat, false); true }
                    LinkProtocol.A_RENAME -> { repo.renameContact(chat, name); true }
                    LinkProtocol.A_ACCEPT_ALL -> { repo.approveAllAndTrust(chat, autoDownload); true }
                    LinkProtocol.A_UNPIN_MSG -> { repo.setPinnedMessage(chat, null); true }
                    LinkProtocol.A_UNARCHIVE -> { repo.setArchived(chat, false); true }
                    LinkProtocol.A_CLEAR -> { repo.clearChat(chat); true }
                    LinkProtocol.A_DELETE_CHAT -> { deleteChat(chat); true }
                    LinkProtocol.A_AUTO_ON, LinkProtocol.A_AUTO_OFF -> { repo.setAutoAccept(chat, a == LinkProtocol.A_AUTO_ON); true }
                    LinkProtocol.A_CALLS_OFF, LinkProtocol.A_CALLS_ON -> { repo.setCallsDisabled(chat, a == LinkProtocol.A_CALLS_OFF); true }
                    LinkProtocol.A_NOTES -> { repo.setExtraInfo(chat, notes(msg)!!); true }
                    LinkProtocol.A_DRAFT -> { repo.saveDraft(chat, msg["text"].orEmpty()); true }
                    else -> false
                }
            }.getOrDefault(false)
            if (!ok) refuse()
        }
    }

    /** Chat ids the computer picked (n, c<i>): only 1:1 chats it sees; null = malformed. */
    private fun picked(msg: Map<String, String>): List<Long>? {
        val n = msg["n"]?.toIntOrNull()?.takeIf { it in 0..LinkProtocol.GROUP_PICK_MAX } ?: return null
        val ids = (0 until n).map { i -> msg["c$i"]?.toLongOrNull() ?: return null }
        return ids.distinct().takeIf { l -> l.all { visibleContacts[it]?.isGroup == false } }
    }

    /**
     * The group screen's actions, with the phone's rules: an admin renames, invites, makes admin,
     * removes; anyone leaves. Members are named by their key, as in the card ([info]).
     */
    private fun groupAction(chat: Long, c: com.example.tuio.data.Contact, a: String, msg: Map<String, String>, refuse: () -> Unit) {
        if (!c.isGroup) return refuse()
        val name = msg["name"]?.trim().orEmpty()
        val key = msg["k"]?.let { runCatching { LinkProtocol.unb64(it) }.getOrNull() }
        val ids = if (a == LinkProtocol.A_GROUP_INVITE) picked(msg)?.takeIf { it.isNotEmpty() } ?: return refuse() else emptyList()
        val cancel = msg["c"]?.toLongOrNull()
        scope.launch {
            val ok = runCatching {
                val g = repo.groups.group(chat) ?: return@runCatching false
                if (a != LinkProtocol.A_GROUP_LEAVE && !g.iAmAdmin) return@runCatching false
                val member = key?.let { k -> g.members.firstOrNull { it.key.contentEquals(k) } }
                when (a) {
                    LinkProtocol.A_GROUP_RENAME -> {
                        if (name.isEmpty() || name.length > LinkProtocol.NAME_MAX) return@runCatching false
                        repo.groups.rename(chat, name); true
                    }
                    LinkProtocol.A_GROUP_ADMIN -> {
                        if (member == null || member.admin) return@runCatching false
                        repo.groups.makeAdmin(chat, member.key); true
                    }
                    LinkProtocol.A_GROUP_REMOVE -> {
                        if (member == null || member.isMe) return@runCatching false
                        repo.groups.removeMember(chat, member.key); true
                    }
                    LinkProtocol.A_GROUP_INVITE -> repo.groups.invite(chat, ids) > 0
                    LinkProtocol.A_GROUP_CANCEL -> {
                        if (g.pending.none { it.id == cancel }) return@runCatching false
                        repo.groups.cancelInvite(chat, cancel!!); true
                    }
                    LinkProtocol.A_GROUP_LEAVE -> { if (!g.isActive) return@runCatching false; repo.groups.leave(chat); true }
                    else -> false
                }
            }.getOrDefault(false)
            if (!ok) refuse()
        }
    }

    /** Group invites last sent to the computer: the only ones it can accept or decline. */
    @Volatile private var invitesSent: Set<Long> = emptySet()

    /** New contacts and groups, and answers to group invites (see [LinkProtocol.T_PEOPLE]). */
    private fun people(msg: Map<String, String>) {
        val req = msg["req"]?.takeIf { it.isNotEmpty() && it.length <= MAX_REQ } ?: return
        fun refuse(reason: String? = null) = send(buildMap {
            put("t", LinkProtocol.T_ERROR); put("what", LinkProtocol.T_PEOPLE); put("req", req)
            reason?.let { put("reason", it) }
        })
        fun ok(vararg f: Pair<String, String>) = send(mapOf("t" to LinkProtocol.T_PEOPLE_OK, "req" to req) + f)
        if (decoy.value) return refuse()
        val name = msg["name"]?.trim().orEmpty()
        val nameOk = name.isNotEmpty() && name.length <= LinkProtocol.NAME_MAX
        when (msg["a"]) {
            LinkProtocol.P_INVITE_LINK -> {
                val mode = runCatching { com.example.tuio.data.ConnectionMode.valueOf(msg["mode"].orEmpty()) }.getOrNull()
                if (mode == null || !nameOk) return refuse()
                scope.launch {
                    runCatching {
                        val invite = repo.createInvite(mode, inPerson = false)
                        val fallback = context.getString(R.string.invited_default_name)
                        repo.labelInvite(invite.token, name, null, fallback)
                        repo.createInvitedContact(invite.token, mode, name, null, fallback)
                        val link = invite.toLink()
                        ok("link" to link, "text" to context.getString(R.string.share_message, link))
                    }.onFailure { refuse() }
                }
            }
            LinkProtocol.P_ADD_CONTACT -> {
                val invite = msg["link"]?.takeIf { it.length <= 1_000 }?.let(com.example.tuio.invite.Invite::parse)
                    ?: return refuse(LinkProtocol.R_BAD)
                if (!nameOk) return refuse()
                if (repo.isOwnInvite(invite)) return refuse(LinkProtocol.R_OWN)
                scope.launch {
                    runCatching { repo.addContactFromInvite(invite, name, null, com.example.tuio.data.VerificationMethod.NONE) }
                        .onSuccess { ok("chat" to it.toString()) }.onFailure { refuse() }
                }
            }
            LinkProtocol.P_NEW_GROUP -> {
                val ids = picked(msg)
                if (ids == null || !nameOk) return refuse()
                scope.launch {
                    runCatching { repo.groups.createGroup(name, ids) }.onSuccess { ok("chat" to it.toString()) }.onFailure { refuse() }
                }
            }
            LinkProtocol.P_INVITE_ACCEPT, LinkProtocol.P_INVITE_DECLINE -> {
                val id = msg["id"]?.toLongOrNull()?.takeIf { it in invitesSent } ?: return refuse()
                scope.launch {
                    runCatching {
                        if (msg["a"] == LinkProtocol.P_INVITE_ACCEPT) repo.groups.acceptInvite(id) else repo.groups.declineInvite(id)
                    }.onSuccess { ok() }.onFailure { refuse() }
                }
            }
            else -> refuse()
        }
    }

    /** Group invites from chats the computer sees (others would reveal hidden chats). */
    private fun sendInvites(all: List<com.example.tuio.data.GroupInvite>) {
        val list = all.filter { it.fromId in visible }.take(LinkProtocol.INVITES_MAX)
        invitesSent = list.map { it.id }.toSet()
        val f = LinkedHashMap<String, String>()
        f["t"] = LinkProtocol.T_GROUP_INVITES
        list.forEachIndexed { i, inv ->
            f["i${i}i"] = inv.id.toString()
            f["i${i}f"] = inv.fromName.take(NAME_CHARS)
            f["i${i}n"] = inv.groupName.take(NAME_CHARS)
            f["i${i}c"] = inv.memberCount.toString()
            if (inv.accepted) f["i${i}a"] = "1"
        }
        send(f)
    }

    /** Reactions, edits, deletions and poll votes on a message the computer has on screen. */
    private fun messageAction(msg: Map<String, String>) {
        val chat = msg["chat"]?.toLongOrNull()
        val a = msg["a"].orEmpty()
        fun refuse() = send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_MSG_ACT, "a" to a.take(MAX_REQ)))
        val m = msg["id"]?.toLongOrNull()?.let { servedMessage(chat, it) } ?: return refuse()
        val c = visibleContacts[m.contactId] ?: return refuse()
        // Still to approve: only accepted or rejected, as on the phone (its content isn't known here).
        if (m.state == MessageState.PENDING_APPROVAL || a == LinkProtocol.A_ACCEPT || a == LinkProtocol.A_REJECT) {
            if (m.state != MessageState.PENDING_APPROVAL || (a != LinkProtocol.A_ACCEPT && a != LinkProtocol.A_REJECT)) return refuse()
            scope.launch {
                val ok = runCatching {
                    if (a == LinkProtocol.A_ACCEPT) repo.approveMessage(m.id, autoDownload) else repo.rejectMessage(m.id)
                }.isSuccess
                if (!ok) refuse()
            }
            return
        }
        // Notices can only be deleted; scheduled messages deleted (their send cancelled), starred,
        // sent now or moved; "send now" and "reschedule" are only for them.
        if (m.kind == MessageKind.EVENT && a != LinkProtocol.A_DELETE_ME) return refuse()
        val forScheduled = setOf(LinkProtocol.A_DELETE_ME, LinkProtocol.A_STAR, LinkProtocol.A_UNSTAR, LinkProtocol.A_SEND_NOW, LinkProtocol.A_RESCHEDULE)
        if (m.isScheduled && a !in forScheduled) return refuse()
        if (!m.isScheduled && (a == LinkProtocol.A_SEND_NOW || a == LinkProtocol.A_RESCHEDULE)) return refuse()
        val at = phoneTime(msg, "at")
        val target = msg["to"]?.toLongOrNull()?.let { visibleContacts[it] }
        val emoji = msg["emoji"]?.trim().orEmpty()
        val text = msg["text"]?.trim().orEmpty()
        val choices = msg["c"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.distinct().take(LinkProtocol.POLL_MAX_OPTIONS)
        val valid = when (a) {
            LinkProtocol.A_REACT -> emoji.length <= LinkProtocol.REACTION_MAX
            // My texts and captions (not polls nor places: those are not edited on the phone either).
            LinkProtocol.A_EDIT -> m.outgoing && text.isNotEmpty() && text.length <= TuIoRepository.MAX_TEXT_CHARS &&
                ((m.kind == MessageKind.TEXT && Polls.parse(m.body) == null && Locations.parse(m.body) == null) ||
                    (m.kind == MessageKind.FILE && m.caption != null))
            LinkProtocol.A_DELETE_ME, LinkProtocol.A_DELETE_ALL -> true
            LinkProtocol.A_VOTE -> c.isGroup && Polls.parse(m.body) != null
            // A file the contact offered: fetched by the phone as soon as the sender is reachable.
            LinkProtocol.A_DOWNLOAD -> !m.outgoing && m.kind == MessageKind.FILE && m.state in DOWNLOADABLE
            LinkProtocol.A_STAR, LinkProtocol.A_UNSTAR -> true
            LinkProtocol.A_PIN_MSG -> m.state !in NOT_PINNABLE
            // Same rules as the phone's Forward: complete, never timed; to another chat I can write in.
            LinkProtocol.A_FORWARD -> forwardable(m) && target != null && target.id != c.id && target.id in visible && canAct(target)
            LinkProtocol.A_SEND_NOW -> true
            LinkProtocol.A_RESCHEDULE -> at != null && validSchedule(at)
            else -> false
        }
        // Delete for me, stars, downloads and forwarding work in read-only chats too, like on the phone.
        val readOnly = a in setOf(LinkProtocol.A_DELETE_ME, LinkProtocol.A_STAR, LinkProtocol.A_UNSTAR, LinkProtocol.A_DOWNLOAD, LinkProtocol.A_FORWARD)
        if (!valid || (!readOnly && !canAct(c))) return refuse()
        scope.launch {
            val ok = runCatching {
                when (a) {
                    LinkProtocol.A_REACT -> repo.setMyReaction(m.id, emoji.ifEmpty { null })
                    LinkProtocol.A_EDIT -> repo.editMyMessage(m.id, text)
                    LinkProtocol.A_DELETE_ME -> repo.deleteMessages(m.contactId, listOf(m.id))
                    LinkProtocol.A_DELETE_ALL -> {
                        if (!repo.canDeleteForEveryone(m.contactId, listOf(m.id))) error("not deletable")
                        repo.deleteForEveryone(m.contactId, listOf(m.id))
                    }
                    LinkProtocol.A_VOTE -> repo.groups.vote(m.id, choices)
                    LinkProtocol.A_DOWNLOAD -> repo.requestDownload(m.id)
                    LinkProtocol.A_STAR, LinkProtocol.A_UNSTAR -> repo.setStarred(listOf(m.id), a == LinkProtocol.A_STAR)
                    LinkProtocol.A_PIN_MSG -> repo.setPinnedMessage(m.contactId, m.uuid)
                    LinkProtocol.A_FORWARD -> if (repo.forwardMessages(listOf(m.id), target!!.id) != 1) error("not forwarded")
                    LinkProtocol.A_SEND_NOW -> repo.sendScheduledNow(m.id)
                    LinkProtocol.A_RESCHEDULE -> repo.reschedule(m.id, at!!)
                }
            }.isSuccess
            if (!ok) refuse()
        }
    }

    // ------------------------------------------------------------ Files from the computer

    private fun putBegin(msg: Map<String, String>) {
        val req = msg["req"]?.takeIf { it.isNotEmpty() && it.length <= MAX_REQ } ?: return
        val chat = msg["chat"]?.toLongOrNull()
        val size = msg["size"]?.toLongOrNull() ?: -1
        val name = msg["name"].orEmpty().trim().take(MAX_NAME)
        val caption = msg["caption"]?.trim()?.take(TuIoRepository.MAX_TEXT_CHARS)?.takeIf { it.isNotEmpty() }
        // Timed or "view once" (CAP_EXTRA): checked again when imported (photos and videos only).
        val exp = msg["exp"]?.let { it.toLongOrNull()?.takeIf(::validTimer) ?: return putError(req) }
        val once = msg["once"] == "1"
        if (exp != null && once) return putError(req)
        val ok = chat != null && chat in visible && !decoy.value && name.isNotEmpty() && !uploads.containsKey(req) &&
            size in 1..minOf(LinkProtocol.PUT_MAX_BYTES, TuIoRepository.MAX_FILE_SIZE) &&
            uploads.size < MAX_UPLOADS && attachments.hasRoomFor(size * 2) // staged copy + the attachment
        if (!ok) return putError(req)
        val staged = STAGED_PREFIX + java.util.UUID.randomUUID().toString().replace("-", "")
        val out = runCatching { attachments.openOutput(staged) }.getOrNull() ?: return putError(req)
        uploads[req] = Upload(chat, name, caption, size, staged, out, exp, once)
    }

    private fun putData(msg: Map<String, String>) {
        val req = msg["req"] ?: return
        val u = uploads[req] ?: return
        val bytes = runCatching { LinkProtocol.unb64(msg["data"].orEmpty()) }.getOrNull()
        if (bytes == null || bytes.size > LinkProtocol.DATA_CHUNK || u.received + bytes.size > u.size) return abortUpload(req, tell = true)
        if (runCatching { u.out.write(bytes) }.isFailure) return abortUpload(req, tell = true)
        u.received += bytes.size
    }

    private fun putEnd(req: String) {
        val u = uploads.remove(req) ?: return
        val closed = runCatching { u.out.close() }.isSuccess
        if (!closed || u.received != u.size || u.chat !in visible || decoy.value) {
            attachments.delete(u.staged)
            return putError(req)
        }
        scope.launch {
            runCatching { repo.sendStaged(u.chat, u.staged, u.name, u.caption, u.expireMs, u.viewOnce) }
                .onSuccess { send(mapOf("t" to LinkProtocol.T_PUT_OK, "req" to req)) }
                .onFailure { putError(req) }
        }
    }

    private fun abortUpload(req: String, tell: Boolean) {
        val u = uploads.remove(req) ?: return
        runCatching { u.out.close() }
        attachments.delete(u.staged)
        if (tell) putError(req)
    }

    private fun putError(req: String) = send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_PUT, "req" to req))

    /**
     * The main list, then (if the computer asked: a 1.20.5 computer) the archived chats, with the
     * group invites received.
     */
    private fun chats(archived: Boolean) = combine(
        repo.observeChats(),
        if (archived) repo.observeChats(archived = true) else kotlinx.coroutines.flow.flowOf(emptyList()),
        decoy, online,
        if (archived) repo.groups.observeInvites() else kotlinx.coroutines.flow.flowOf(null),
    ) { list, arch, d, on, inv ->
        if (d) emptyList<Pair<ChatSummary, Boolean>>() to inv?.let { emptyList() }
        else (list + arch).map { it to (it.contact.id in on) } to inv
    }

    /** My notes on a contact as the computer sent them (null = malformed). */
    private fun notes(msg: Map<String, String>): List<com.example.tuio.data.ContactField>? {
        val n = msg["n"]?.toIntOrNull()?.takeIf { it in 0..LinkProtocol.NOTES_MAX } ?: return null
        return (0 until n).map { i -> com.example.tuio.data.ContactField(msg["l$i"].orEmpty(), msg["v$i"].orEmpty()) }
    }

    /** Search or starred messages, only from the chats the computer sees (one frame, cut to fit). */
    private fun find(msg: Map<String, String>) {
        val req = msg["req"]?.takeIf { it.isNotEmpty() && it.length <= MAX_REQ } ?: return
        val what = msg["what"]
        val q = msg["q"]?.trim().orEmpty()
        if (decoy.value || (what != LinkProtocol.W_STARRED && (what != LinkProtocol.W_SEARCH || q.length !in 2..200))) {
            send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_FIND, "req" to req))
            return
        }
        scope.launch {
            val found = runCatching {
                if (what == LinkProtocol.W_STARRED) repo.observeStarred().first() else repo.searchMessages(q)
            }.getOrNull()
            if (found == null || decoy.value) return@launch send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_FIND, "req" to req))
            val f = LinkedHashMap<String, String>()
            f["t"] = LinkProtocol.T_FOUND
            f["req"] = req
            var i = 0
            for (x in found) {
                val m = x.message
                // Never hidden chats, the Vault, view once or messages still to approve.
                if (m.contactId !in visible || m.isViewOnce || m.state == MessageState.PENDING_APPROVAL) continue
                val c = content(m, preview = true)
                val item = buildMap {
                    put("f${i}c", m.contactId.toString()); put("f${i}i", m.id.toString()); put("f${i}a", m.timestamp.toString())
                    if (m.outgoing) put("f${i}o", "1")
                    m.senderName?.let { put("f${i}s", it.take(NAME_CHARS)) }
                    put("f${i}k", c.getValue("kind")); put("f${i}t", c.getValue("text"))
                }
                if (LinkProtocol.encode(f + item).size > INFO_MAX_BYTES) { f["cut"] = "1"; break }
                f.putAll(item)
                i++
            }
            send(f)
        }
    }

    /** The phone notified a message: the computer shows it too (only chats it can see). */
    fun notify(chat: Long, title: String, text: String) {
        if (chat !in visible || decoy.value || broken) return
        scope.launch {
            send(mapOf("t" to LinkProtocol.T_NOTIFY, "chat" to chat.toString(), "title" to title, "text" to text.take(PREVIEW_CHARS)))
        }
    }

    private fun subscribeChats(archived: Boolean) {
        if (chatsJob?.isActive == true) return
        chatsJob = scope.launch {
            chats(archived).debounce(DEBOUNCE_MS).conflate().collect { (list, invites) ->
                // Groups whose membership ended stay listed (read-only), like on the phone.
                visible = list.map { it.first.contact.id }.toSet()
                visibleContacts = list.associate { it.first.contact.id to it.first.contact }
                send(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
                for ((c, on) in list) send(chatFields(c, on))
                send(mapOf("t" to LinkProtocol.T_CHATS_END))
                invites?.let(::sendInvites)
            }
        }
    }

    /** [pend] = the computer shows messages still to approve (as placeholders without content). */
    private fun open(chat: Long?, limit: Int, pend: Boolean = false) {
        openJob?.cancel()
        served = emptyMap()
        servedChat = chat
        if (chat == null) return
        openJob = scope.launch {
            combine(repo.observeMessages(chat), decoy) { list, d -> if (d || chat !in visible) emptyList() else list }
                // Read with the messages: a pin, "always accept" or a block changes the contact, not them.
                .map { list -> list to runCatching { repo.getContact(chat) }.getOrNull() }
                .distinctUntilChanged { a, b -> a.first == b.first && sameChatState(a.second, b.second) }
                .debounce(DEBOUNCE_MS).conflate()
                .collect { (list, fresh) ->
                    val all = list.filter { (pend || it.state != MessageState.PENDING_APPROVAL) && it.viewOnce == 0 && !it.hidden }
                    val shown = all.takeLast(limit)
                    served = shown.associateBy { it.id }
                    send(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to chat.toString()))
                    for (m in shown) send(messageFields(chat, m))
                    // Read with the messages: the list's copy can be older ("always accept" just set).
                    val contact = fresh ?: visibleContacts[chat]
                    val act = contact?.let { runCatching { canAct(it) }.getOrDefault(false) } == true
                    val end = mutableMapOf(
                        "t" to LinkProtocol.T_MSGS_END, "chat" to chat.toString(),
                        "more" to if (all.size > shown.size) "1" else "0",
                        "act" to if (act) "1" else "0",
                        "auto" to if (contact?.autoAccept == true) "1" else "0",
                    )
                    // The message pinned at the top, as the phone's banner shows it.
                    contact?.pinnedMessage?.let { uuid -> all.lastOrNull { it.uuid == uuid } }?.let { p ->
                        if (p.id in served) end["pin"] = p.id.toString()
                        val pc = content(p, preview = true)
                        end["pk"] = pc.getValue("kind")
                        end["pt"] = pc.getValue("text")
                    }
                    send(end)
                }
        }
    }

    // ------------------------------------------------------------ Attachments

    private fun get(msg: Map<String, String>) {
        val req = msg["req"]?.takeIf { it.isNotEmpty() && it.length <= MAX_REQ } ?: return
        val what = msg["what"]
        if (what == LinkProtocol.W_PHOTO) {
            val chat = msg["chat"]?.toLongOrNull()
            val ok = chat != null && chat in visible && !decoy.value && visibleContacts[chat]?.avatarKey != null &&
                small.trySend(Get(req, what, null, chat)).isSuccess
            if (!ok) refuse(req)
            return
        }
        val m = msg["id"]?.toLongOrNull()?.let { served[it] }
        val ok = m != null && msg["chat"]?.toLongOrNull() == servedChat && servedChat in visible && !decoy.value &&
            onPhone(m) && when (what) {
                LinkProtocol.W_THUMB -> m.isImage || m.isVideo
                LinkProtocol.W_VIEW -> m.isImage
                LinkProtocol.W_AUDIO -> m.isAudio
                LinkProtocol.W_FILE -> canSave(m)
                else -> false
            }
        if (!ok) return refuse(req)
        val queued = (if (what == LinkProtocol.W_FILE) large else small).trySend(Get(req, what!!, m)).isSuccess
        if (!queued) refuse(req)
    }

    private fun refuse(req: String) = send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_GET, "req" to req))

    /** The file is complete on this phone (sent, or received and downloaded). */
    private fun onPhone(m: Message) = m.kind == MessageKind.FILE && !m.isViewOnce && m.state !in NOT_ON_DEVICE &&
        attachments.exists(m.storageKey)

    /** Same rule as "Save" on the phone: never "view once" or timed messages. */
    private fun canSave(m: Message) = !m.isViewOnce && m.expireMs == null

    private fun serve(g: Get) {
        if (cancelled.remove(g.req) || broken || !scope.isActive) return
        val active = { scope.isActive && !broken && g.req !in cancelled }
        val done = runCatching {
            if (g.what == LinkProtocol.W_PHOTO) {
                // Re-checked: the chat may have left the list (or the decoy opened) while queued.
                if (g.chat !in visible || decoy.value) error("not visible")
                val jpeg = repo.groupPhotoJpeg(g.chat)?.takeIf { it.size <= LinkProtocol.PHOTO_MAX_BYTES } ?: error("no photo")
                begin(g.req, jpeg.size.toLong(), "image/jpeg", "")
                DataOut(g.req, active).use { it.write(jpeg) }
                return@runCatching active()
            }
            val m = g.m ?: error("no message")
            when (g.what) {
                LinkProtocol.W_THUMB, LinkProtocol.W_VIEW -> {
                    val px = if (g.what == LinkProtocol.W_THUMB) THUMB_PX else VIEW_PX
                    val bmp = (if (m.isVideo) videoFrame(m, px) else attachments.thumbnail(m.storageKey, px))
                        ?: error("no image")
                    val jpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
                    begin(g.req, jpeg.size.toLong(), "image/jpeg", "")
                    DataOut(g.req, active).use { it.write(jpeg) }
                }
                LinkProtocol.W_AUDIO -> {
                    begin(g.req, -1, "audio/L16;rate=${LinkProtocol.PCM_RATE};channels=1", "")
                    DataOut(g.req, active).use { com.example.tuio.ui.chat.VoiceTranscriber.decodePcm(attachments, m.storageKey, it, active) }
                }
                LinkProtocol.W_FILE -> {
                    begin(g.req, m.fileSize, m.fileMime ?: "application/octet-stream", m.body)
                    DataOut(g.req, active).use { out ->
                        attachments.openInput(m.storageKey).use { input ->
                            val buf = ByteArray(LinkProtocol.DATA_CHUNK)
                            while (active()) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            active()
        }.getOrDefault(false)
        if (cancelled.remove(g.req)) return
        if (done) send(mapOf("t" to LinkProtocol.T_DATA_END, "req" to g.req)) else refuse(g.req)
    }

    private fun begin(req: String, size: Long, mime: String, name: String) = send(mapOf(
        "t" to LinkProtocol.T_DATA_BEGIN, "req" to req, "size" to size.toString(), "mime" to mime, "name" to name,
    ))

    private fun videoFrame(m: Message, px: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(com.example.tuio.ui.chat.EncryptedMediaDataSource(attachments, m.storageKey))
            r.getScaledFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, px, px)
        } finally {
            r.release()
        }
    }

    /** Cuts what is written into data frames of [LinkProtocol.DATA_CHUNK] bytes; stops when [active] turns false. */
    private inner class DataOut(private val req: String, private val active: () -> Boolean) : OutputStream() {
        private val buf = ByteArray(LinkProtocol.DATA_CHUNK)
        private var n = 0

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            val end = off + len
            while (o < end) {
                if (!active()) throw java.io.IOException("stopped")
                val k = minOf(buf.size - n, end - o)
                System.arraycopy(b, o, buf, n, k)
                n += k; o += k
                if (n == buf.size) flush()
            }
        }

        override fun flush() {
            if (n == 0) return
            send(mapOf("t" to LinkProtocol.T_DATA, "req" to req, "data" to LinkProtocol.b64(buf.copyOf(n))))
            n = 0
        }

        override fun close() = flush()
    }

    // ------------------------------------------------------------ Fields

    private fun chatFields(c: ChatSummary, online: Boolean): Map<String, String> = buildMap {
        put("t", LinkProtocol.T_CHAT)
        put("id", c.contact.id.toString())
        put("name", c.contact.name)
        put("group", if (c.contact.isGroup) "1" else "0")
        put("unread", c.unreadCount.toString())
        put("pinned", if (c.contact.isPinned) "1" else "0")
        if (c.contact.isMuted()) put("muted", "1")
        if (c.contact.archived) put("archived", "1")
        if (c.contact.blocked) put("blocked", "1")
        // The text left unsent (written here or on a computer), to go on writing it there.
        c.draft?.let { put("draft", it) }
        // A new photo always gets a new key: its hash tells the computer to fetch it again.
        c.contact.avatarKey?.let { put("photo", photoVersion(it)) }
        // As in the phone's chat header: groups have no "online", blocked contacts show none.
        if (!c.contact.isGroup && !c.contact.blocked) {
            put("online", if (online) "1" else "0")
            c.contact.lastSeen?.let { put("seen", it.toString()) }
        }
        val m = c.lastMessage
        val note = when {
            c.contact.isGroup && m == null -> R.string.home_preview_group_new
            c.contact.inviteExpired() -> R.string.home_preview_invite_expired
            c.contact.isInvited -> R.string.home_preview_invited
            c.pendingCount > 0 -> R.string.home_preview_pending
            m != null && m.isViewOnce -> if (m.isVideo) R.string.home_preview_video else R.string.home_preview_photo
            else -> null
        }
        if (note != null) {
            put("kind", LinkProtocol.K_NOTE)
            put("text", context.getString(note))
            put("at", (m?.timestamp ?: c.contact.createdAt).toString())
        } else if (m != null) {
            putAll(content(m, preview = true))
            put("at", m.timestamp.toString())
            put("out", if (m.outgoing) "1" else "0")
            put("state", m.state.name)
            m.senderName?.let { put("sender", it) }
        } else put("at", c.contact.createdAt.toString())
    }

    private fun messageFields(chat: Long, m: Message): Map<String, String> = buildMap {
        put("t", LinkProtocol.T_MSG)
        put("chat", chat.toString())
        put("id", m.id.toString())
        put("out", if (m.outgoing) "1" else "0")
        put("at", m.timestamp.toString())
        put("state", m.state.name)
        // Still to approve: nothing of its content leaves the phone (the phone doesn't show it either).
        if (m.state == MessageState.PENDING_APPROVAL) {
            put("kind", LinkProtocol.K_PENDING)
            put("text", "")
            m.senderName?.let { put("sender", it) }
            if (m.kind == MessageKind.FILE) {
                put("pf", "1")
                put("size", m.fileSize.toString())
            }
            return@buildMap
        }
        if (m.isEdited) put("edited", "1")
        m.senderName?.let { put("sender", it) }
        putAll(content(m, preview = false))
        if (m.kind == MessageKind.FILE) {
            put("size", m.fileSize.toString())
            m.fileMime?.let { put("mime", it) }
            if (onPhone(m)) put("media", "1")
            if (canSave(m)) put("save", "1")
            if (m.isAudio) m.transcript?.let { put("transcript", it.take(TRANSCRIPT_CHARS)) }
        }
        if (m.starred) put("star", "1")
        m.expireMs?.let { put("exp", it.toString()) }
        if (forwardable(m)) put("fw", "1")
        m.myReaction?.let { put("my", it) }
        m.theirReaction?.let { put("their", it) }
        m.groupReactions?.let { put("reacts", it) }
        if (m.isReply) {
            val q = m.quoted
            // Never a "view once" or still-to-approve message, even as a quote.
            if (q == null || q.isViewOnce || q.state == MessageState.PENDING_APPROVAL || q.hidden) put("qm", "1")
            else {
                if (q.outgoing) put("qo", "1")
                q.senderName?.let { put("qs", it.take(NAME_CHARS)) }
                val qc = content(q, preview = true)
                put("qk", qc.getValue("kind"))
                put("qt", qc.getValue("text"))
            }
        }
        m.poll?.let { p ->
            put("pm", if (p.poll.multi) "1" else "0")
            p.poll.options.forEachIndexed { i, o ->
                put("p$i", o)
                put("pn$i", p.voters.getOrNull(i)?.size?.toString() ?: "0")
            }
            put("pmine", p.mine.sorted().joinToString(","))
        }
    }

    /** Kind and text of a message; files are announced by name (their content is fetched with get). */
    private fun content(m: Message, preview: Boolean): Map<String, String> {
        val (kind, text) = when {
            m.kind == MessageKind.EVENT -> LinkProtocol.K_EVENT to com.example.tuio.ui.chat.groupEventText(context, m.body)
            m.isImage -> LinkProtocol.K_PHOTO to (m.caption ?: "")
            m.isVideo -> LinkProtocol.K_VIDEO to (m.caption ?: "")
            m.isAudio -> LinkProtocol.K_VOICE to ""
            m.kind == MessageKind.FILE -> LinkProtocol.K_FILE to m.body
            Polls.parse(m.body) != null -> LinkProtocol.K_POLL to Polls.parse(m.body)!!.question
            Locations.parse(m.body) != null -> LinkProtocol.K_LOCATION to Locations.plain(m.body).removePrefix("📍 ")
            else -> LinkProtocol.K_TEXT to m.body
        }
        return mapOf("kind" to kind, "text" to if (preview) text.take(PREVIEW_CHARS) else text)
    }

    /**
     * The card of a chat (what the phone's contact or group screen shows), structured: the computer
     * writes it in its own language. Contact: name, phone, mode (FAST/HIDDEN), status, seen,
     * expired, verification, code (safety emojis), auto, callsOff, blocked, archived, mutedUntil,
     * disappear (ms), x<i>l / x<i>v (my own notes on the contact, label and value). Group: state,
     * members (count), m<i>n name, m<i>a admin, m<i>me (1 = me), m<i>c (1 = among my contacts),
     * pending (invited, not yet joined).
     */
    private suspend fun info(chat: Long) {
        val c = repo.loadContact(chat) ?: return
        if (chat !in visible || decoy.value) return
        val f = LinkedHashMap<String, String>()
        f["t"] = LinkProtocol.T_INFO
        f["chat"] = chat.toString()
        f["name"] = c.name
        f["group"] = if (c.isGroup) "1" else "0"
        if (c.archived) f["archived"] = "1"
        c.mutedUntil?.takeIf { c.isMuted() }?.let { f["mutedUntil"] = it.toString() }
        c.disappearMs?.let { f["disappear"] = it.toString() }
        if (c.isGroup) {
            val g = repo.groups.group(chat) ?: return
            f["state"] = g.state.name
            f["members"] = g.members.size.toString()
            // What a 1.20.5 computer needs to manage the group: am I admin, room left, member keys
            // (public, to name a member in an action) and the invites still pending.
            if (g.iAmAdmin) f["admin"] = "1"
            f["free"] = g.freeSlots.coerceAtLeast(0).toString()
            g.members.take(LinkProtocol.INFO_MAX_MEMBERS).forEachIndexed { i, m ->
                f["m${i}n"] = m.name.take(NAME_CHARS)
                f["m${i}k"] = LinkProtocol.b64(m.key)
                if (m.admin) f["m${i}a"] = "1"
                if (m.isMe) f["m${i}me"] = "1"
                if (m.isContact) f["m${i}c"] = "1"
                // Their chat, if it is one the computer sees (not invited again from there).
                m.contactId?.takeIf { it in visible }?.let { f["m${i}i"] = it.toString() }
            }
            if (g.pending.isNotEmpty()) f["pending"] = g.pending.joinToString(", ") { it.name.take(NAME_CHARS) }.take(PREVIEW_CHARS * 4)
            g.pending.take(LinkProtocol.INFO_MAX_MEMBERS).forEachIndexed { i, p ->
                f["p${i}n"] = p.name.take(NAME_CHARS); f["p${i}c"] = p.id.toString()
            }
        } else {
            c.phone?.let { f["phone"] = it }
            f["mode"] = c.mode.name
            f["status"] = c.status.name
            if (c.inviteExpired()) f["expired"] = "1"
            c.lastSeen?.let { f["seen"] = it.toString() }
            f["verification"] = c.verification.name
            if (!c.isInvited) {
                val code = com.example.tuio.crypto.SafetyCode.compute(repo.myPublicKey(c.mode), c.publicKey)
                f["code"] = code.joinToString(" ") { it.emoji }
            }
            f["auto"] = if (c.autoAccept) "1" else "0"
            if (c.callsDisabled) f["callsOff"] = "1"
            if (c.blocked) f["blocked"] = "1"
            c.extraInfo.forEachIndexed { i, x -> f["x${i}l"] = x.label; f["x${i}v"] = x.value }
        }
        // One frame: drop the last members (or notes) until it fits; "cut" tells the computer.
        val prefix = if (c.isGroup) "m" else "x"
        var last = f.keys.mapNotNull { k -> if (k.startsWith(prefix)) k.drop(1).takeWhile(Char::isDigit).toIntOrNull() else null }.maxOrNull()
        while (last != null && LinkProtocol.encode(f).size > INFO_MAX_BYTES) {
            val p = "$prefix$last"
            f.keys.removeAll { it.startsWith(p) && it.drop(p.length).firstOrNull()?.isDigit() != true }
            f["cut"] = "1"
            last = (last - 1).takeIf { it >= 0 }
        }
        if (LinkProtocol.encode(f).size <= INFO_MAX_BYTES) send(f)
    }

    /** A timer the phone offers for timed messages. */
    private fun validTimer(ms: Long) = ms in com.example.tuio.data.MIN_DISAPPEAR_MS..com.example.tuio.data.MAX_DISAPPEAR_MS

    /** A send time the phone accepts: up to [TuIoRepository.MAX_SCHEDULE_AHEAD_MS] from now (a past one sends now). */
    /**
     * A time chosen on the computer ([key], ms), on this phone's clock: with "now" (the computer's
     * clock when it asked, since 1.20.5) a computer clock that is wrong moves nothing. Clocks more
     * than a year apart are not trusted (the value is used as sent).
     */
    private fun phoneTime(msg: Map<String, String>, key: String): Long? {
        val at = msg[key]?.toLongOrNull() ?: return null
        // "Always" (muted forever) is no time.
        if (at == Long.MAX_VALUE || at <= 0) return at
        val skew = msg["now"]?.toLongOrNull()?.let { System.currentTimeMillis() - it } ?: return at
        return if (kotlin.math.abs(skew) <= MAX_CLOCK_SKEW_MS) at + skew else at
    }

    private fun validSchedule(at: Long) = at > 0 && at <= System.currentTimeMillis() + TuIoRepository.MAX_SCHEDULE_AHEAD_MS

    /** What msgs-end tells about the open chat is the same (a new lastSeen alone doesn't resend the window). */
    private fun sameChatState(a: com.example.tuio.data.Contact?, b: com.example.tuio.data.Contact?) =
        a?.pinnedMessage == b?.pinnedMessage && a?.autoAccept == b?.autoAccept && a?.blocked == b?.blocked &&
            a?.isInvited == b?.isInvited && a?.status == b?.status

    /** Forward allowed as on the phone: complete messages, never timed or "view once", not notices. */
    private fun forwardable(m: Message) = m.kind != MessageKind.EVENT && m.state !in NOT_FORWARDABLE &&
        !m.isViewOnce && m.expireMs == null && !m.isScheduled &&
        (m.kind != MessageKind.FILE || attachments.exists(m.storageKey))

    /**
     * What the phone's message info, reactions list and edit history show, in one frame (see
     * [LinkProtocol.T_MSG_INFO]); the longest lists are cut to fit.
     */
    private suspend fun messageInfo(chat: Long, m: Message) {
        val group = visibleContacts[chat]?.isGroup == true
        val f = LinkedHashMap<String, String>()
        f["t"] = LinkProtocol.T_MSG_INFO
        f["chat"] = chat.toString()
        f["id"] = m.id.toString()
        if (m.outgoing && !m.isScheduled) {
            repo.messageTimes(m.id)?.let { t ->
                t.sent?.let { f["sent"] = it.toString() }
                if (!group) {
                    t.delivered?.let { f["delivered"] = it.toString() }
                    t.read?.let { f["read"] = it.toString() }
                }
            }
            if (group) repo.groups.deliveryInfo(m.id).take(LinkProtocol.INFO_MAX_MEMBERS).forEachIndexed { i, d ->
                f["m${i}n"] = d.name.take(NAME_CHARS)
                f["m${i}s"] = d.state.name
                d.deliveredAt?.let { f["m${i}d"] = it.toString() }
                d.readAt?.let { f["m${i}r"] = it.toString() }
            }
        }
        repo.reactionDetails(m.id).take(LinkProtocol.INFO_MAX_MEMBERS).forEachIndexed { i, r ->
            r.name?.let { f["r${i}n"] = it.take(NAME_CHARS) }
            f["r${i}e"] = r.emoji.take(LinkProtocol.REACTION_MAX)
        }
        m.editHistory.takeLast(MAX_HISTORY).forEachIndexed { i, v ->
            f["h${i}t"] = (if (group) repo.groups.plainMentions(chat, v.text) else v.text).take(TuIoRepository.MAX_TEXT_CHARS)
            f["h${i}a"] = v.replacedAt.toString()
        }
        if (chat != servedChat || chat !in visible || decoy.value) return
        // One frame: drop the oldest versions, then the last members, until it fits.
        for (prefix in listOf("h", "m", "r")) {
            while (LinkProtocol.encode(f).size > INFO_MAX_BYTES) {
                val last = f.keys.mapNotNull { k -> if (k.startsWith(prefix)) k.drop(1).takeWhile(Char::isDigit).toIntOrNull() else null }.maxOrNull() ?: break
                val p = "$prefix$last"
                f.keys.removeAll { it.startsWith(p) && it.drop(p.length).firstOrNull()?.isDigit() != true }
                f["cut"] = "1"
            }
        }
        if (LinkProtocol.encode(f).size <= INFO_MAX_BYTES) send(f)
    }

    private fun photoVersion(key: String): String =
        LinkProtocol.b64(java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).copyOf(9))

    private fun send(fields: Map<String, String>) {
        if (broken) return
        runCatching { channel.send(LinkProtocol.encode(fields)) }.onFailure { broken = true; channel.close() }
    }

    private companion object {
        const val MAX_CLOCK_SKEW_MS = 366L * 24 * 3_600_000
        val GROUP_ACTIONS = setOf(
            LinkProtocol.A_GROUP_RENAME, LinkProtocol.A_GROUP_ADMIN, LinkProtocol.A_GROUP_REMOVE,
            LinkProtocol.A_GROUP_INVITE, LinkProtocol.A_GROUP_CANCEL, LinkProtocol.A_GROUP_LEAVE,
        )
        const val DEBOUNCE_MS = 250L
        const val PREVIEW_CHARS = 200
        const val NAME_CHARS = 60
        const val MAX_NAME = 255
        /** Files arriving from the computer at the same time. */
        const val MAX_UPLOADS = 2
        const val STAGED_PREFIX = "link_"
        const val STALE_STAGED_MS = 24L * 60 * 60 * 1000
        /** A card stays well inside one session frame (SecureChannel.maxPlaintext). */
        const val INFO_MAX_BYTES = 60_000
        const val TRANSCRIPT_CHARS = 20_000
        const val MAX_REQ = 32
        const val MAX_CANCELLED = 256
        const val SMALL_QUEUE = 64
        const val LARGE_QUEUE = 4
        const val THUMB_PX = 480
        const val VIEW_PX = 1600
        const val JPEG_QUALITY = 85
        /** Earlier versions of an edited message sent with its info (the phone keeps them all). */
        const val MAX_HISTORY = 50
        val DOWNLOADABLE = setOf(MessageState.OFFERED, MessageState.NO_SPACE)
        /** As the phone's "Pin": not for messages still arriving, to approve, rejected or scheduled. */
        val NOT_PINNABLE = setOf(MessageState.PENDING_APPROVAL, MessageState.RECEIVING, MessageState.REJECTED, MessageState.SCHEDULED)
        val NOT_FORWARDABLE = setOf(
            MessageState.PENDING_APPROVAL, MessageState.REJECTED, MessageState.OFFERED,
            MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
        )
        val NOT_ON_DEVICE = setOf(
            MessageState.OFFERED, MessageState.REQUESTED, MessageState.RECEIVING, MessageState.NO_SPACE,
            MessageState.PENDING_APPROVAL, MessageState.REJECTED,
        )
    }
}
