package com.example.tuio.net

import com.example.tuio.R
import com.example.tuio.crypto.SecureChannel
import com.example.tuio.data.ChatSummary
import com.example.tuio.data.Locations
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.data.Polls
import com.example.tuio.data.TuIoRepository
import com.example.tuio.link.LinkProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The chats a linked computer sees, served over its session. What it can reach is exactly the main
 * chat list of the phone: never hidden chats, the Vault or archived chats, and nothing at all while
 * the anti-coercion PIN's empty Kumo is open ([decoy]): then the computer sees an empty Kumo too.
 * Message contents are only ever sent inside the session (never logged).
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
class LinkedChatServer(
    /** For texts the phone writes itself (calls, group notices, chat states), in its language. */
    private val context: android.content.Context,
    private val repo: TuIoRepository,
    private val decoy: StateFlow<Boolean>,
    private val readReceipts: () -> Boolean,
    private val channel: SecureChannel,
    private val scope: CoroutineScope,
) {
    @Volatile private var visible: Set<Long> = emptySet()
    private var chatsJob: Job? = null
    private var openJob: Job? = null

    /** A request from the computer. */
    fun handle(msg: Map<String, String>) {
        when (msg["t"]) {
            LinkProtocol.T_SUB_CHATS -> subscribeChats()
            LinkProtocol.T_OPEN -> open(msg["chat"]?.toLongOrNull())
            LinkProtocol.T_SEND -> {
                val chat = msg["chat"]?.toLongOrNull()
                val text = msg["text"]?.trim().orEmpty()
                if (chat == null || chat !in visible || text.isEmpty() || text.length > TuIoRepository.MAX_TEXT_CHARS) {
                    send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_SEND))
                } else scope.launch {
                    runCatching { repo.sendText(chat, text) }
                        .onFailure { send(mapOf("t" to LinkProtocol.T_ERROR, "what" to LinkProtocol.T_SEND)) }
                }
            }
            LinkProtocol.T_SEEN -> {
                val chat = msg["chat"]?.toLongOrNull() ?: return
                if (chat in visible) scope.launch { runCatching { repo.markChatSeen(chat, readReceipts()) } }
            }
        }
    }

    private fun chats() = combine(repo.observeChats(), decoy) { list, d -> if (d) emptyList() else list }

    private fun subscribeChats() {
        if (chatsJob?.isActive == true) return
        chatsJob = scope.launch {
            chats().debounce(DEBOUNCE_MS).conflate().collect { list ->
                // Groups whose membership ended stay listed (read-only), like on the phone.
                visible = list.map { it.contact.id }.toSet()
                send(mapOf("t" to LinkProtocol.T_CHATS_BEGIN))
                for (c in list) send(chatFields(c))
                send(mapOf("t" to LinkProtocol.T_CHATS_END))
            }
        }
    }

    private fun open(chat: Long?) {
        openJob?.cancel()
        if (chat == null) return
        openJob = scope.launch {
            combine(repo.observeMessages(chat), decoy) { list, d -> if (d || chat !in visible) emptyList() else list }
                .distinctUntilChanged().debounce(DEBOUNCE_MS).conflate()
                .collect { list ->
                    val shown = list.filter { it.state != MessageState.PENDING_APPROVAL && it.viewOnce == 0 }
                        .takeLast(LinkProtocol.MSG_WINDOW)
                    send(mapOf("t" to LinkProtocol.T_MSGS_BEGIN, "chat" to chat.toString()))
                    for (m in shown) send(messageFields(chat, m))
                    send(mapOf("t" to LinkProtocol.T_MSGS_END, "chat" to chat.toString()))
                }
        }
    }

    private fun chatFields(c: ChatSummary): Map<String, String> = buildMap {
        put("t", LinkProtocol.T_CHAT)
        put("id", c.contact.id.toString())
        put("name", c.contact.name)
        put("group", if (c.contact.isGroup) "1" else "0")
        put("unread", c.unreadCount.toString())
        put("pinned", if (c.contact.isPinned) "1" else "0")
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
        if (m.isEdited) put("edited", "1")
        m.senderName?.let { put("sender", it) }
        putAll(content(m, preview = false))
    }

    /** Kind and text of a message; files are announced by name (their content comes later). */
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

    private fun send(fields: Map<String, String>) {
        runCatching { channel.send(LinkProtocol.encode(fields)) }.onFailure { channel.close() }
    }

    private companion object {
        const val DEBOUNCE_MS = 250L
        const val PREVIEW_CHARS = 200
    }
}
