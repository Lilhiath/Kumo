package app.kumo.desktop.link

import com.example.tuio.link.LinkProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A chat in the list, as the phone describes it. */
data class ChatItem(
    val id: Long, val name: String, val group: Boolean, val unread: Int, val pinned: Boolean,
    val kind: String?, val text: String, val at: Long, val outgoing: Boolean, val state: String?, val sender: String?,
)

/** A message of the open chat. */
data class MsgItem(
    val id: Long, val outgoing: Boolean, val kind: String, val text: String, val at: Long,
    val state: String, val sender: String?, val edited: Boolean,
)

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

    private val _errors = MutableStateFlow(0)
    /** Incremented when the phone refuses a request (e.g. a send). */
    val errors: StateFlow<Int> = _errors.asStateFlow()

    @Volatile var sendFrame: ((Map<String, String>) -> Boolean)? = null

    private val chatBuffer = ArrayList<ChatItem>()
    private val msgBuffer = ArrayList<MsgItem>()

    /** New session: ask again for everything we show. */
    fun onConnected() {
        request(mapOf("t" to LinkProtocol.T_SUB_CHATS))
        _openChat.value?.let { request(mapOf("t" to LinkProtocol.T_OPEN, "chat" to it.toString())) }
    }

    fun open(chat: Long?) {
        if (_openChat.value == chat) return
        _openChat.value = chat
        _messages.value = null
        request(mapOf("t" to LinkProtocol.T_OPEN, "chat" to (chat?.toString() ?: "")))
    }

    fun sendText(text: String): Boolean {
        val chat = _openChat.value ?: return false
        val t = text.trim()
        if (t.isEmpty()) return false
        return request(mapOf("t" to LinkProtocol.T_SEND, "chat" to chat.toString(), "text" to t))
    }

    fun markSeen() {
        val chat = _openChat.value ?: return
        request(mapOf("t" to LinkProtocol.T_SEEN, "chat" to chat.toString()))
    }

    private fun request(fields: Map<String, String>) = sendFrame?.invoke(fields) ?: false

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
            LinkProtocol.T_MSGS_END -> if (f["chat"]?.toLongOrNull() == _openChat.value) _messages.value = msgBuffer.toList()
            LinkProtocol.T_ERROR -> _errors.value++
        }
    }

    /** Session lost: the last state stays visible (read-only) until the next connection. */
    fun onDisconnected() {
        chatBuffer.clear(); msgBuffer.clear()
    }

    private fun chatItem(f: Map<String, String>): ChatItem? {
        val id = f["id"]?.toLongOrNull() ?: return null
        return ChatItem(
            id = id, name = f["name"].orEmpty(), group = f["group"] == "1", unread = f["unread"]?.toIntOrNull() ?: 0,
            pinned = f["pinned"] == "1", kind = f["kind"], text = f["text"].orEmpty(), at = f["at"]?.toLongOrNull() ?: 0,
            outgoing = f["out"] == "1", state = f["state"], sender = f["sender"],
        )
    }

    private fun msgItem(f: Map<String, String>): MsgItem? {
        val id = f["id"]?.toLongOrNull() ?: return null
        return MsgItem(
            id = id, outgoing = f["out"] == "1", kind = f["kind"] ?: LinkProtocol.K_TEXT, text = f["text"].orEmpty(),
            at = f["at"]?.toLongOrNull() ?: 0, state = f["state"].orEmpty(), sender = f["sender"], edited = f["edited"] == "1",
        )
    }
}
