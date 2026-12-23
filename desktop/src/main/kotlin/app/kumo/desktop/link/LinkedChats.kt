package app.kumo.desktop.link

import com.example.tuio.link.LinkProtocol
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

/** A chat in the list, as the phone describes it. */
data class ChatItem(
    val id: Long, val name: String, val group: Boolean, val unread: Int, val pinned: Boolean,
    val kind: String?, val text: String, val at: Long, val outgoing: Boolean, val state: String?, val sender: String?,
    /** 1:1 chats: connected to the phone right now (null = not applicable: group or blocked), last seen. */
    val online: Boolean? = null, val seen: Long? = null,
    /** Version of the chat's picture on the phone (null = none, or a phone older than 1.20.2). */
    val photo: String? = null, val muted: Boolean = false,
    /** 1:1: blocked on the phone (phones from 1.20.4 say so). */
    val blocked: Boolean = false,
    /** In the phone's archive (listed by phones from 1.20.5 only). */
    val archived: Boolean = false,
    /** Text left unsent on the phone (or from a computer), phones from 1.20.5. */
    val draft: String? = null,
)

/** A group invite received on the phone; [accepted] = waiting for the group to answer. */
data class GroupInviteItem(val id: Long, val from: String, val group: String, val members: Int, val accepted: Boolean)

/** The phone's answer to LinkedChats.people: [reason] = LinkProtocol.R_OWN / R_BAD when refused. */
data class PeopleResult(val ok: Boolean, val link: String? = null, val text: String? = null, val chat: Long? = null, val reason: String? = null)

/** A message found on the phone (search, starred). */
data class FoundItem(val chat: Long, val id: Long, val at: Long, val outgoing: Boolean, val sender: String?, val kind: String, val text: String)

/** A chat's card as the phone sent it (see LinkedChatServer.info): raw fields, read by the UI. */
class ChatInfo(val chat: Long, val fields: Map<String, String>) {
    operator fun get(k: String) = fields[k]
    fun flag(k: String) = fields[k] == "1"
    fun long(k: String) = fields[k]?.toLongOrNull()
}

/**
 * Something to notify (a message, an invitation, a call). [title] and [text] stay inside Kumo: the
 * system notification only ever says "Kumo" and "New message" / "Incoming call" (see Main.kt).
 */
class Notice(val chat: Long, val title: String, val text: String, val call: Boolean = false)

/** A message of the open chat. */
data class MsgItem(
    val id: Long, val outgoing: Boolean, val kind: String, val text: String, val at: Long,
    val state: String, val sender: String?, val edited: Boolean,
    /** Attachments: size in bytes, on the phone (can be fetched), original may be saved, voice transcript. */
    val size: Long = 0, val mime: String? = null, val media: Boolean = false, val save: Boolean = false,
    val transcript: String? = null,
    /** Reactions: mine, the contact's (1:1), the members' already summarized (groups). */
    val my: String? = null, val their: String? = null, val reacts: String? = null,
    /** A reply: what it quotes (null = not a reply). */
    val quote: QuoteItem? = null,
    /** A group poll with its votes (null = not a poll, or a phone older than 1.20.4). */
    val poll: PollItem? = null,
    /** Starred on the phone; can be forwarded (phones from 1.20.5). */
    val starred: Boolean = false, val forwardable: Boolean = false,
    /** Timed: disappears this long after it is read (phones from 1.20.5). */
    val expireMs: Long? = null,
) {
    /** Still to approve on the phone (kind K_PENDING): no content, accept or reject. */
    val pending: Boolean get() = kind == LinkProtocol.K_PENDING
}

/** The quoted message of a reply; [missing] = no longer on the phone (or not shown on computers). */
data class QuoteItem(val missing: Boolean, val mine: Boolean = false, val sender: String? = null, val kind: String = LinkProtocol.K_TEXT, val text: String = "")

/** The message pinned at the top of the open chat: [id] when it is among those shown. */
data class PinnedItem(val id: Long?, val kind: String, val text: String)

/** Details of a message (LinkProtocol.T_MSG_INFO), as the phone sent them. */
class MsgInfo(val chat: Long, val id: Long, val fields: Map<String, String>) {
    fun long(k: String) = fields[k]?.toLongOrNull()
    /** Group members: name, state, delivered at, read at. */
    val members: List<Member> = indices("m", "n").map { i ->
        Member(fields["m${i}n"].orEmpty(), fields["m${i}s"].orEmpty(), long("m${i}d"), long("m${i}r"))
    }
    /** Who reacted ([Reaction.name] null = me). */
    val reactions: List<Reaction> = indices("r", "e").map { i -> Reaction(fields["r${i}n"], fields["r${i}e"].orEmpty()) }
    /** Earlier versions of an edited message, oldest first. */
    val history: List<Version> = indices("h", "t").map { i -> Version(fields["h${i}t"].orEmpty(), long("h${i}a") ?: 0) }

    private fun indices(prefix: String, suffix: String) =
        generateSequence(0) { it + 1 }.takeWhile { fields.containsKey("$prefix$it$suffix") }.take(1000).toList()

    class Member(val name: String, val state: String, val delivered: Long?, val read: Long?)
    class Reaction(val name: String?, val emoji: String)
    class Version(val text: String, val at: Long)
}

/** A poll: options with their vote counts, and my choices. */
data class PollItem(val multi: Boolean, val options: List<String>, val votes: List<Int>, val mine: Set<Int>)

/** The phone refused an action ([what] = T_CHAT_ACT / T_MSG_ACT, [a] = which one). */
class Refusal(val what: String, val a: String)

/** A file going from this computer to the phone. [sent] bytes so far; [failed] once refused or lost. */
data class Outgoing(val req: String, val chat: Long, val name: String, val size: Long, val sent: Long = 0, val failed: Boolean = false)

/** Receives an attachment from the phone, frame by frame (called on the session's thread). */
interface Transfer {
    fun begin(size: Long, mime: String, name: String) {}
    fun data(bytes: ByteArray)
    fun end()
    fun fail()
}

/**
 * Chats mirrored from the phone, in memory only (nothing is written on this computer). Fed by the
 * session's frames; requests go out through [sendFrame] while connected.
 */
class LinkedChats {
    private val _chats = MutableStateFlow<List<ChatItem>?>(null)
    /** null = not received yet. */
    val chats: StateFlow<List<ChatItem>?> = _chats.asStateFlow()

    private val _openChat = MutableStateFlow<Long?>(null)
    val openChat: StateFlow<Long?> = _openChat.asStateFlow()

    private val _messages = MutableStateFlow<List<MsgItem>?>(null)
    val messages: StateFlow<List<MsgItem>?> = _messages.asStateFlow()

    private val _more = MutableStateFlow(false)
    /** The phone has older messages than those shown. */
    val more: StateFlow<Boolean> = _more.asStateFlow()

    private val _canAct = MutableStateFlow(false)
    /** The open chat can still be written in (react, edit, delete for everyone, vote). */
    val canAct: StateFlow<Boolean> = _canAct.asStateFlow()

    private val _autoAccept = MutableStateFlow(false)
    /** The open chat's contact is trusted: its messages arrive without asking (phones from 1.20.5). */
    val autoAccept: StateFlow<Boolean> = _autoAccept.asStateFlow()

    private val _pinned = MutableStateFlow<PinnedItem?>(null)
    /** The message pinned at the top of the open chat (phones from 1.20.5). */
    val pinned: StateFlow<PinnedItem?> = _pinned.asStateFlow()

    private val _msgInfo = MutableStateFlow<MsgInfo?>(null)
    /** The last message details received (check [MsgInfo.id]). */
    val msgInfo: StateFlow<MsgInfo?> = _msgInfo.asStateFlow()

    private val _refusals = MutableSharedFlow<Refusal>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Chat and message actions the phone refused. */
    val refusals: SharedFlow<Refusal> = _refusals.asSharedFlow()

    private val _errors = MutableStateFlow(0)
    /** Incremented when the phone refuses a send. */
    val errors: StateFlow<Int> = _errors.asStateFlow()

    private val _notices = MutableSharedFlow<Notice>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Messages the phone notified (shown as notifications on this computer). */
    val notices: SharedFlow<Notice> = _notices.asSharedFlow()

    private val _info = MutableStateFlow<ChatInfo?>(null)
    /** The last card received (any chat: check [ChatInfo.chat]). */
    val info: StateFlow<ChatInfo?> = _info.asStateFlow()

    private val _outgoing = MutableStateFlow<List<Outgoing>>(emptyList())
    /** Files being sent to the phone (and the last failed ones, until dismissed). */
    val outgoing: StateFlow<List<Outgoing>> = _outgoing.asStateFlow()
    /** Answers of the phone to a file: true = queued there, false = refused. */
    private val putWaits = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Boolean>>()
    private val putsCancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile var sendFrame: ((Map<String, String>) -> Boolean)? = null

    @Volatile private var limit = LinkProtocol.MSG_WINDOW
    private val chatBuffer = ArrayList<ChatItem>()
    private val msgBuffer = ArrayList<MsgItem>()
    private val transfers = ConcurrentHashMap<String, Transfer>()
    private val reqSeq = AtomicLong()

    /** New session: ask again for everything we show. */
    fun onConnected() {
        // arch: archived chats too (older phones ignore it and send the main list only).
        request(mapOf("t" to LinkProtocol.T_SUB_CHATS, "arch" to "1"))
        _openChat.value?.let { openRequest(it) }
    }

    fun open(chat: Long?) {
        if (_openChat.value == chat) return
        _openChat.value = chat
        _messages.value = null
        _more.value = false
        _canAct.value = false
        _autoAccept.value = false
        _pinned.value = null
        _msgInfo.value = null
        limit = LinkProtocol.MSG_WINDOW
        if (chat != null) openRequest(chat) else request(mapOf("t" to LinkProtocol.T_OPEN, "chat" to ""))
    }

    /** Older messages of the open chat (one more window, up to the phone's maximum). */
    fun loadMore() {
        val chat = _openChat.value ?: return
        if (!_more.value || limit >= LinkProtocol.MSG_MAX) return
        limit = minOf(limit + LinkProtocol.MSG_WINDOW, LinkProtocol.MSG_MAX)
        openRequest(chat)
    }

    private fun openRequest(chat: Long) =
        // pend: messages still to approve come too (as placeholders), to accept them from here.
        request(mapOf("t" to LinkProtocol.T_OPEN, "chat" to chat.toString(), "limit" to limit.toString(), "pend" to "1"))

    /**
     * [replyTo] = id of a message on screen this text answers; [expireMs] = timed, [at] = scheduled
     * (only for phones with CAP_EXTRA: older ones would send it right away, without them).
     */
    fun sendText(text: String, replyTo: Long? = null, expireMs: Long? = null, at: Long? = null): Boolean {
        val chat = _openChat.value ?: return false
        val t = text.trim()
        if (t.isEmpty()) return false
        val fields = mutableMapOf("t" to LinkProtocol.T_SEND, "chat" to chat.toString(), "text" to t)
        replyTo?.let { fields["reply"] = it.toString() }
        expireMs?.let { fields["exp"] = it.toString() }
        at?.let { fields["at"] = it.toString() }
        return request(fields)
    }

    /** What I was writing in each chat, kept while Kumo runs (memory only, like the phone's drafts). */
    val drafts: MutableMap<Long, String> = ConcurrentHashMap()

    /** An action on a chat of the list (LinkProtocol.A_PIN…): the new state comes with the list. */
    fun chatAction(chat: Long, a: String, extra: Map<String, String> = emptyMap()): Boolean =
        request(mapOf("t" to LinkProtocol.T_CHAT_ACT, "chat" to chat.toString(), "a" to a) + extra)

    /** An action on a message of the open chat (LinkProtocol.A_REACT…). */
    fun messageAction(id: Long, a: String, extra: Map<String, String> = emptyMap()): Boolean {
        val chat = _openChat.value ?: return false
        return request(mapOf("t" to LinkProtocol.T_MSG_ACT, "chat" to chat.toString(), "id" to id.toString(), "a" to a) + extra)
    }

    private val finds = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<List<FoundItem>?>>()

    /**
     * Messages found on the phone: [what] = LinkProtocol.W_SEARCH ([q], 2+ letters) or W_STARRED.
     * null = refused, lost or too slow.
     */
    suspend fun find(what: String, q: String = ""): List<FoundItem>? {
        val req = "f" + reqSeq.incrementAndGet()
        val answer = kotlinx.coroutines.CompletableDeferred<List<FoundItem>?>()
        finds[req] = answer
        try {
            if (!request(mapOf("t" to LinkProtocol.T_FIND, "req" to req, "what" to what, "q" to q))) return null
            return kotlinx.coroutines.withTimeoutOrNull(FIND_ANSWER_MS) { answer.await() }
        } finally {
            finds.remove(req)
        }
    }

    private val _invites = MutableStateFlow<List<GroupInviteItem>>(emptyList())
    /** Group invites received on the phone (phone 1.20.5). */
    val invites: StateFlow<List<GroupInviteItem>> = _invites.asStateFlow()

    private val peopleWaits = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<PeopleResult>>()

    /**
     * New contacts and groups, answers to group invites (LinkProtocol.P_INVITE_LINK…), done by the
     * phone. A lost session or no answer is a failure.
     */
    suspend fun people(a: String, fields: Map<String, String> = emptyMap()): PeopleResult {
        val req = "p" + reqSeq.incrementAndGet()
        val answer = kotlinx.coroutines.CompletableDeferred<PeopleResult>()
        peopleWaits[req] = answer
        try {
            if (!request(mapOf("t" to LinkProtocol.T_PEOPLE, "req" to req, "a" to a) + fields)) return PeopleResult(false)
            return kotlinx.coroutines.withTimeoutOrNull(FIND_ANSWER_MS) { answer.await() } ?: PeopleResult(false)
        } finally {
            peopleWaits.remove(req)
        }
    }

    /** Asks for the details of a message of the open chat; they arrive in [msgInfo]. */
    fun requestMsgInfo(id: Long): Boolean {
        val chat = _openChat.value ?: return false
        _msgInfo.value = null
        return request(mapOf("t" to LinkProtocol.T_MSG_INFO, "chat" to chat.toString(), "id" to id.toString()))
    }

    /** A poll in a group chat (the phone checks it like its own). */
    fun sendPoll(chat: Long, question: String, options: List<String>, multi: Boolean): Boolean {
        val fields = mutableMapOf("t" to LinkProtocol.T_SEND_POLL, "chat" to chat.toString(), "q" to question.trim(), "multi" to if (multi) "1" else "0")
        options.map { it.trim() }.filter { it.isNotEmpty() }.take(LinkProtocol.POLL_MAX_OPTIONS).forEachIndexed { i, o -> fields["o$i"] = o }
        return request(fields)
    }

    fun sendLocation(chat: Long, lat: Double, lon: Double, label: String): Boolean = request(mapOf(
        "t" to LinkProtocol.T_SEND_LOCATION, "chat" to chat.toString(), "lat" to lat.toString(), "lon" to lon.toString(), "label" to label,
    ))

    /**
     * Sends [file] to the phone, which then sends it in [chat] like a file chosen there. The bytes
     * go only through the session; nothing is copied on this computer. True = queued on the phone.
     */
    suspend fun sendFile(chat: Long, file: java.io.File, caption: String?, expireMs: Long? = null, viewOnce: Boolean = false): Boolean =
        if (!file.isFile) { _outgoing.value = _outgoing.value + Outgoing("u" + reqSeq.incrementAndGet(), chat, file.name.take(255), 0, failed = true); false }
        else send(chat, file.name, file.length(), caption, expireMs, viewOnce) { file.inputStream() }

    /** A voice note recorded here (Ogg Opus, in memory): it goes to the phone without touching the disk. */
    suspend fun sendVoice(chat: Long, ogg: ByteArray): Boolean {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(java.util.Date())
        return send(chat, "Vocale_$stamp.ogg", ogg.size.toLong(), null, null, false) { ogg.inputStream() }
    }

    private suspend fun send(
        chat: Long, name: String, size: Long, caption: String?, expireMs: Long?, viewOnce: Boolean, open: () -> java.io.InputStream,
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val req = "u" + reqSeq.incrementAndGet()
        val item = Outgoing(req, chat, name.take(255), size)
        if (size !in 1..LinkProtocol.PUT_MAX_BYTES) { _outgoing.value = _outgoing.value + item.copy(failed = true); return@withContext false }
        val answer = kotlinx.coroutines.CompletableDeferred<Boolean>()
        putWaits[req] = answer
        _outgoing.value = _outgoing.value + item
        fun progress(sent: Long, failed: Boolean = false) {
            _outgoing.value = _outgoing.value.map { if (it.req == req) it.copy(sent = sent, failed = failed) else it }
        }
        val begin = mutableMapOf("t" to LinkProtocol.T_PUT, "req" to req, "chat" to chat.toString(), "name" to item.name, "size" to size.toString())
        caption?.trim()?.takeIf { it.isNotEmpty() }?.let { begin["caption"] = it.take(10_000) }
        expireMs?.let { begin["exp"] = it.toString() }
        if (viewOnce) begin["once"] = "1"
        var ok = request(begin)
        try {
            if (ok) open().use { input ->
                val buf = ByteArray(LinkProtocol.DATA_CHUNK)
                var sent = 0L
                var lastShown = 0L
                while (ok) {
                    if (answer.isCompleted) { ok = false; break } // refused while sending
                    if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) throw kotlinx.coroutines.CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (sent + n > size) { ok = false; break } // the file grew while being sent
                    ok = request(mapOf("t" to LinkProtocol.T_PUT_DATA, "req" to req, "data" to LinkProtocol.b64(buf.copyOf(n))))
                    sent += n
                    if (sent - lastShown >= PROGRESS_STEP || sent == size) { lastShown = sent; progress(sent) }
                }
                if (ok && sent != size) ok = false
            }
            if (ok) ok = request(mapOf("t" to LinkProtocol.T_PUT_END, "req" to req))
            if (ok) ok = kotlinx.coroutines.withTimeoutOrNull(PUT_ANSWER_MS) { answer.await() } ?: false
            else if (!answer.isCompleted || req in putsCancelled) request(mapOf("t" to LinkProtocol.T_CANCEL, "req" to req))
        } catch (e: kotlinx.coroutines.CancellationException) {
            request(mapOf("t" to LinkProtocol.T_CANCEL, "req" to req))
            _outgoing.value = _outgoing.value.filterNot { it.req == req }
            throw e
        } catch (_: java.io.IOException) {
            ok = false
            request(mapOf("t" to LinkProtocol.T_CANCEL, "req" to req))
        } finally {
            putWaits.remove(req)
        }
        if (ok || putsCancelled.remove(req)) _outgoing.value = _outgoing.value.filterNot { it.req == req } else progress(0, failed = true)
        ok
    }

    /** Stops a file being sent (the phone discards what it received). */
    fun cancelSend(req: String) {
        val wait = putWaits[req] ?: return
        putsCancelled += req
        wait.complete(false)
    }

    /** Hides a failed file from the list. */
    fun dismiss(req: String) { _outgoing.value = _outgoing.value.filterNot { it.req == req } }

    fun markSeen() {
        val chat = _openChat.value ?: return
        request(mapOf("t" to LinkProtocol.T_SEEN, "chat" to chat.toString()))
    }

    // ------------------------------------------------------------ Attachments

    /** Asks the phone for an attachment of a message of the open chat; null = not sent ([t] failed). */
    fun fetch(id: Long, what: String, t: Transfer): String? {
        val chat = _openChat.value ?: run { t.fail(); return null }
        return get(mapOf("chat" to chat.toString(), "id" to id.toString(), "what" to what), t)
    }

    private fun get(fields: Map<String, String>, t: Transfer): String? {
        val req = "r" + reqSeq.incrementAndGet()
        transfers[req] = t
        if (!request(mapOf("t" to LinkProtocol.T_GET, "req" to req) + fields)) { transfers.remove(req); t.fail(); return null }
        return req
    }

    /** The picture of a chat in the list (a small JPEG); null = none, refused or lost. */
    suspend fun fetchPhoto(chat: Long): ByteArray? = collect(LinkProtocol.PHOTO_MAX_BYTES) { t ->
        get(mapOf("chat" to chat.toString(), "what" to LinkProtocol.W_PHOTO), t)
    }

    /** Asks for the card of a chat; it arrives in [info]. */
    fun requestInfo(chat: Long): Boolean = request(mapOf("t" to LinkProtocol.T_INFO, "chat" to chat.toString()))

    fun cancel(req: String) {
        if (transfers.remove(req) != null) request(mapOf("t" to LinkProtocol.T_CANCEL, "req" to req))
    }

    /** An attachment entirely in memory (at most [max] bytes); null = refused, too big or lost. */
    suspend fun fetchBytes(id: Long, what: String, max: Int): ByteArray? = collect(max) { t -> fetch(id, what, t) }

    private suspend fun collect(max: Int, start: (Transfer) -> String?): ByteArray? = suspendCancellableCoroutine { cont ->
        val done = AtomicBoolean()
        fun finish(v: ByteArray?) { if (done.compareAndSet(false, true)) cont.resume(v) }
        val buf = ByteArrayOutputStream()
        var req: String? = null
        req = start(object : Transfer {
            override fun data(bytes: ByteArray) {
                if (buf.size() + bytes.size > max) { req?.let(::cancel); finish(null) } else buf.write(bytes)
            }
            override fun end() = finish(buf.toByteArray())
            override fun fail() = finish(null)
        })
        cont.invokeOnCancellation { req?.let(::cancel) }
    }

    /**
     * A time chosen here (at, until) travels with this computer's clock (now): the phone moves it
     * onto its own clock, so a computer clock that is wrong does not send or unmute at the wrong time.
     */
    private fun request(fields: Map<String, String>) =
        sendFrame?.invoke(if ("at" in fields || "until" in fields) fields + ("now" to System.currentTimeMillis().toString()) else fields) ?: false

    /** A frame from the phone. */
    fun onFrame(f: Map<String, String>) {
        when (f["t"]) {
            LinkProtocol.T_CHATS_BEGIN -> chatBuffer.clear()
            LinkProtocol.T_CHAT -> chatItem(f)?.let(chatBuffer::add)
            LinkProtocol.T_CHATS_END -> {
                _chats.value = chatBuffer.toList()
                // The open chat disappeared from the phone's list (deleted, hidden, archived).
                val open = _openChat.value
                if (open != null && chatBuffer.none { it.id == open }) open(null)
            }
            LinkProtocol.T_MSGS_BEGIN -> msgBuffer.clear()
            LinkProtocol.T_MSG -> if (f["chat"]?.toLongOrNull() == _openChat.value) msgItem(f)?.let(msgBuffer::add)
            LinkProtocol.T_MSGS_END -> if (f["chat"]?.toLongOrNull() == _openChat.value) {
                _messages.value = msgBuffer.toList()
                _more.value = f["more"] == "1"
                _canAct.value = f["act"] == "1"
                _autoAccept.value = f["auto"] == "1"
                _pinned.value = f["pk"]?.let { kind ->
                    PinnedItem(f["pin"]?.toLongOrNull(), kind.take(16), f["pt"].orEmpty().take(200))
                }
            }
            LinkProtocol.T_MSG_INFO -> {
                val chat = f["chat"]?.toLongOrNull() ?: return
                val id = f["id"]?.toLongOrNull() ?: return
                if (chat == _openChat.value) _msgInfo.value = MsgInfo(chat, id, f)
            }
            LinkProtocol.T_NOTIFY -> {
                val chat = f["chat"]?.toLongOrNull() ?: return
                _notices.tryEmit(Notice(chat, f["title"].orEmpty().take(80), f["text"].orEmpty().take(200)))
            }
            LinkProtocol.T_INFO -> {
                val chat = f["chat"]?.toLongOrNull() ?: return
                _info.value = ChatInfo(chat, f)
            }
            LinkProtocol.T_DATA_BEGIN -> f["req"]?.let(transfers::get)?.begin(
                f["size"]?.toLongOrNull() ?: -1, f["mime"].orEmpty(), f["name"].orEmpty(),
            )
            LinkProtocol.T_DATA -> {
                val t = f["req"]?.let(transfers::get) ?: return
                val bytes = runCatching { LinkProtocol.unb64(f["data"].orEmpty()) }.getOrNull()
                if (bytes == null) { f["req"]?.let(::cancel); t.fail() } else t.data(bytes)
            }
            LinkProtocol.T_DATA_END -> f["req"]?.let(transfers::remove)?.end()
            LinkProtocol.T_PUT_OK -> f["req"]?.let(putWaits::get)?.complete(true)
            LinkProtocol.T_FOUND -> f["req"]?.let(finds::get)?.complete(foundItems(f))
            LinkProtocol.T_PEOPLE_OK -> f["req"]?.let(peopleWaits::get)?.complete(
                PeopleResult(
                    true, link = f["link"]?.take(300), text = f["text"]?.take(1_000), chat = f["chat"]?.toLongOrNull(),
                ),
            )
            LinkProtocol.T_GROUP_INVITES -> _invites.value =
                generateSequence(0) { it + 1 }.takeWhile { f.containsKey("i${it}i") }.take(LinkProtocol.INVITES_MAX).mapNotNull { i ->
                    GroupInviteItem(
                        id = f["i${i}i"]?.toLongOrNull() ?: return@mapNotNull null,
                        from = f["i${i}f"].orEmpty().take(60), group = f["i${i}n"].orEmpty().take(60),
                        members = f["i${i}c"]?.toIntOrNull() ?: 0, accepted = f["i${i}a"] == "1",
                    )
                }.toList()
            LinkProtocol.T_ERROR -> when (f["what"]) {
                LinkProtocol.T_GET -> f["req"]?.let(transfers::remove)?.fail()
                LinkProtocol.T_PUT -> f["req"]?.let(putWaits::get)?.complete(false)
                LinkProtocol.T_FIND -> f["req"]?.let(finds::get)?.complete(null)
                LinkProtocol.T_PEOPLE -> f["req"]?.let(peopleWaits::get)?.complete(PeopleResult(false, reason = f["reason"]?.take(16)))
                LinkProtocol.T_CHAT_ACT, LinkProtocol.T_MSG_ACT, LinkProtocol.T_MSG_INFO -> _refusals.tryEmit(Refusal(f["what"]!!, f["a"].orEmpty().take(32)))
                else -> _errors.value++
            }
        }
    }

    /** Session lost: the last state stays visible (read-only) until the next connection. */
    fun onDisconnected() {
        chatBuffer.clear(); msgBuffer.clear()
        val lost = transfers.values.toList()
        transfers.clear()
        lost.forEach { it.fail() }
        // Files being sent: the phone discards them with the session.
        putWaits.values.forEach { it.complete(false) }
        finds.values.forEach { it.complete(null) }
        peopleWaits.values.forEach { it.complete(PeopleResult(false)) }
    }

    private fun foundItems(f: Map<String, String>): List<FoundItem> =
        generateSequence(0) { it + 1 }.takeWhile { f.containsKey("f${it}i") }.take(500).mapNotNull { i ->
            FoundItem(
                chat = f["f${i}c"]?.toLongOrNull() ?: return@mapNotNull null,
                id = f["f${i}i"]?.toLongOrNull() ?: return@mapNotNull null,
                at = f["f${i}a"]?.toLongOrNull() ?: 0, outgoing = f["f${i}o"] == "1", sender = f["f${i}s"]?.take(60),
                kind = f["f${i}k"] ?: LinkProtocol.K_TEXT, text = f["f${i}t"].orEmpty().take(200),
            )
        }.toList()

    private companion object {
        const val PROGRESS_STEP = 256L * 1024
        /** The phone copies the file into its store before answering. */
        const val PUT_ANSWER_MS = 5 * 60_000L
        const val FIND_ANSWER_MS = 60_000L
    }

    private fun chatItem(f: Map<String, String>): ChatItem? {
        val id = f["id"]?.toLongOrNull() ?: return null
        return ChatItem(
            id = id, name = f["name"].orEmpty(), group = f["group"] == "1", unread = f["unread"]?.toIntOrNull() ?: 0,
            pinned = f["pinned"] == "1", kind = f["kind"], text = f["text"].orEmpty(), at = f["at"]?.toLongOrNull() ?: 0,
            outgoing = f["out"] == "1", state = f["state"], sender = f["sender"],
            online = f["online"]?.let { it == "1" }, seen = f["seen"]?.toLongOrNull(),
            photo = f["photo"]?.takeIf { it.isNotEmpty() && it.length <= 32 }, muted = f["muted"] == "1",
            blocked = f["blocked"] == "1", archived = f["archived"] == "1",
            draft = f["draft"]?.takeIf { it.isNotBlank() }?.take(10_000),
        )
    }

    private fun msgItem(f: Map<String, String>): MsgItem? {
        val id = f["id"]?.toLongOrNull() ?: return null
        // Still to approve: only what the placeholder needs, whatever else came.
        if (f["kind"] == LinkProtocol.K_PENDING) return MsgItem(
            id = id, outgoing = false, kind = LinkProtocol.K_PENDING, text = "", at = f["at"]?.toLongOrNull() ?: 0,
            state = f["state"].orEmpty(), sender = f["sender"]?.take(60), edited = false,
            size = if (f["pf"] == "1") f["size"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0 else -1,
        )
        return MsgItem(
            id = id, outgoing = f["out"] == "1", kind = f["kind"] ?: LinkProtocol.K_TEXT, text = f["text"].orEmpty(),
            at = f["at"]?.toLongOrNull() ?: 0, state = f["state"].orEmpty(), sender = f["sender"], edited = f["edited"] == "1",
            size = f["size"]?.toLongOrNull() ?: 0, mime = f["mime"], media = f["media"] == "1", save = f["save"] == "1",
            transcript = f["transcript"],
            my = reaction(f["my"]), their = reaction(f["their"]), reacts = f["reacts"]?.take(200)?.takeIf { it.isNotBlank() },
            quote = when {
                f["qm"] == "1" -> QuoteItem(missing = true)
                f.containsKey("qt") -> QuoteItem(
                    missing = false, mine = f["qo"] == "1", sender = f["qs"]?.take(60),
                    kind = f["qk"] ?: LinkProtocol.K_TEXT, text = f["qt"].orEmpty().take(200),
                )
                else -> null
            },
            poll = pollItem(f),
            starred = f["star"] == "1", forwardable = f["fw"] == "1", expireMs = f["exp"]?.toLongOrNull()?.takeIf { it > 0 },
        )
    }

    private fun reaction(v: String?) = v?.trim()?.takeIf { it.isNotEmpty() && it.length <= LinkProtocol.REACTION_MAX }

    private fun pollItem(f: Map<String, String>): PollItem? {
        if (!f.containsKey("pm")) return null
        val options = (0 until LinkProtocol.POLL_MAX_OPTIONS).mapNotNull { i -> f["p$i"]?.take(200) }
        if (options.isEmpty()) return null
        val votes = options.indices.map { i -> f["pn$i"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0 }
        val mine = f["pmine"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in options.indices }.toSet()
        return PollItem(f["pm"] == "1", options, votes, mine)
    }
}
