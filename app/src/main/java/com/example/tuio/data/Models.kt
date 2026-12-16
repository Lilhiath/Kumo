package com.example.tuio.data

/** How two users connect to each other. Chosen by whoever creates the invite, per contact. */
enum class ConnectionMode {
    /** Direct connection when possible (same network / IPv6), otherwise Tor. The contact can see your IP. */
    FAST,

    /** Always and only Tor. Nobody sees your IP. */
    HIDDEN,
}

/** How the contact's identity was verified (if at all). */
enum class VerificationMethod {
    NONE,

    /** QR code scanned in person. */
    QR_IN_PERSON,

    /** Safety code compared by voice. */
    SAFETY_CODE,
}

enum class ContactStatus {
    /** Key received, waiting for the first encrypted connection. */
    PENDING_HANDSHAKE,
    ACTIVE,

    /**
     * We sent a remote invite (SMS / other app) and the chat already exists with the name we
     * chose, but the other person hasn't accepted it yet: their keys are not known yet
     * (public_key/onion_key are random placeholders). No outgoing connections.
     */
    INVITED,

    /**
     * The Vault: a "chat" with yourself for private notes and files. Only one, created on first use.
     * Not a real contact (placeholder keys): no connections, nothing sent, never in the list.
     */
    VAULT,

    /**
     * A group: the group's "chat" (placeholder keys, like the Vault). Members and state are in the
     * chat_groups / group_members tables; messages are sent to every member.
     */
    GROUP,

    /**
     * Member of one of my groups who is NOT my contact: used only for group traffic (always over
     * Tor). Never shown in the list, no private chat. Removed once they are no longer in any
     * active group with me.
     */
    GROUP_PEER,
}

class Contact(
    val id: Long,
    val name: String,
    val phone: String?,
    val publicKey: ByteArray,
    val onionKey: ByteArray,
    val mode: ConnectionMode,
    val verification: VerificationMethod,
    val autoAccept: Boolean,
    val status: ContactStatus,
    val createdAt: Long,
    /** The contact's invite token, to present on the first connection. */
    val inviteToken: ByteArray?,
    /** Last known direct addresses (Fast mode only), e.g. "192.168.1.5:41234". */
    val directEndpoints: List<String>,
    val lastSeen: Long?,
    /** When their phone, although reachable, refused the connection (they deleted us). */
    val refusedAt: Long?,
    /** Blocked: no incoming or outgoing connections, no messages received. */
    val blocked: Boolean = false,
    /** Archived: the chat doesn't appear in the main list. */
    val archived: Boolean = false,
    /** Pinned at the top of the list (when): null = not pinned. */
    val pinnedAt: Long? = null,
    /** Photo I chose for this contact (key in the encrypted store); never sent. */
    val avatarKey: String? = null,
    /** Personal info I add (birthday, notes...): stays on this phone only. */
    val extraInfo: List<ContactField> = emptyList(),
    /** Disappearing messages: duration (null = off) and who set them (null = me). */
    val disappearMs: Long? = null,
    val disappearBy: String? = null,
    /** Notifications muted until when (null = not muted; [Long.MAX_VALUE] = forever). */
    val mutedUntil: Long? = null,
    /** Message pinned at the top of the chat (message id), null = none. */
    val pinnedMessage: String? = null,
    /** Calls disabled for this contact: no button, and their calls are rejected. */
    val callsDisabled: Boolean = false,
    /** Version (modification time) of the profile photo the contact shared with me; 0 = none. */
    val peerPhotoTs: Long = 0,
    /**
     * "Twin" chat with the same person: for a Fast chat, its secure (Invisible) chat created from
     * here without SMS; for the secure one, the Fast chat it came from. null = none.
     */
    val twinId: Long? = null,
    /** The Fast contact offers me the secure chat (invite waiting for my yes). */
    val twinOffer: String? = null,
    /** Hidden chat: not in the list, search or notifications; shown only with the Kumo PIN. */
    val hiddenChat: Boolean = false,
    /** Their Kumo supports the hybrid post-quantum handshake (X25519 + ML-KEM-768): we use it with them. */
    val postQuantum: Boolean = false,
) {
    /** Can be called: real contact, active, not blocked and with calls not disabled. */
    val canCall get() = status == ContactStatus.ACTIVE && !blocked && !isGroup && !isVault && !isGroupPeer && !callsDisabled
    val isPinned get() = pinnedAt != null

    fun isMuted(now: Long = System.currentTimeMillis()) = mutedUntil != null && mutedUntil > now

    /** The personal Vault (not a real contact). */
    val isVault get() = status == ContactStatus.VAULT

    val isVerified get() = verification != VerificationMethod.NONE

    /** Invite sent and not yet accepted. */
    val isInvited get() = status == ContactStatus.INVITED

    /** A group's chat. */
    val isGroup get() = status == ContactStatus.GROUP

    /** Group member who is not among my contacts (group traffic only). */
    val isGroupPeer get() = status == ContactStatus.GROUP_PEER

    /** Can be invited to a group: real contact, connected at least once, not blocked. */
    val canJoinGroups get() = status == ContactStatus.ACTIVE && !blocked

    /** Invite sent and expired without being used. */
    fun inviteExpired(now: Long = System.currentTimeMillis()) =
        isInvited && now - createdAt > (if (twinId != null) TuIoRepository.TWIN_INVITE_VALIDITY_MS else INVITE_VALIDITY_MS)

    override fun equals(other: Any?) = other is Contact && other.id == id &&
        other.name == name && other.mode == mode && other.verification == verification &&
        other.autoAccept == autoAccept && other.status == status && other.phone == phone &&
        other.lastSeen == lastSeen && other.refusedAt == refusedAt &&
        other.blocked == blocked && other.archived == archived && other.pinnedAt == pinnedAt &&
        other.avatarKey == avatarKey && other.extraInfo == extraInfo &&
        other.disappearMs == disappearMs && other.disappearBy == disappearBy &&
        other.mutedUntil == mutedUntil && other.pinnedMessage == pinnedMessage &&
        // Every field shown in the UI must be listed here: if one is missing, the StateFlow treats
        // the contact as "equal" and the screen doesn't update (that was the calls-switch bug).
        other.callsDisabled == callsDisabled && other.twinId == twinId && other.twinOffer == twinOffer &&
        other.hiddenChat == hiddenChat

    override fun hashCode() = id.hashCode()
}

/**
 * [EVENT] = system notice in a group chat ("Ivan changed the group photo"): created by each phone
 * on its own, never sent, synced or forwarded. See [GroupEvent].
 */
enum class MessageKind { TEXT, FILE, EVENT }

/** Content of a group system notice (JSON in the message body). */
class GroupEvent(val type: String, val actor: String, val extra: String) {
    /** I did it (empty name). */
    val byMe get() = actor.isEmpty()

    companion object {
        const val PHOTO = "photo"
        const val PHOTO_REMOVED = "photo_off"
        const val NAME = "name"
        const val JOINED = "join"
        const val LEFT = "leave"
        // x = name of the removed member; a empty = I removed them, "?" = unknown, otherwise the admin.
        const val REMOVED = "removed"
        // An admin removed me from the group (a = their name, "?" = unknown).
        const val REMOVED_YOU = "removed_you"
        // x = name of the member who became admin (a empty = I appointed them).
        const val ADMIN = "admin"
        // I became admin.
        const val ADMIN_YOU = "admin_you"
        // x = name of the person I invited (only on the inviter's phone).
        const val INVITED = "invited"
        // 1:1 calls (also in one-to-one chats): x = duration ("2:31").
        const val CALL_DONE = "call"
        const val CALL_OUT_NO_ANSWER = "call_noanswer"
        const val CALL_MISSED = "call_missed"
        // Deleted messages (also in one-to-one chats), in place of the message:
        // x = how many received disappearing messages vanished;
        const val TIMER_DELETED = "timer_del"
        // deleted "for everyone" by its author (a = author's name, empty = me).
        const val DELETED = "deleted"
        // Secure chat created from the Fast chat (a = who created it, empty = me).
        const val SECURE_TWIN = "secure_twin"

        fun encode(type: String, actor: String?, extra: String?): String =
            org.json.JSONObject().put("t", type).put("a", actor.orEmpty()).put("x", extra.orEmpty()).toString()

        fun parse(body: String): GroupEvent? = runCatching {
            val j = org.json.JSONObject(body)
            GroupEvent(j.getString("t"), j.optString("a"), j.optString("x"))
        }.getOrNull()
    }
}

enum class MessageState {
    /** Outgoing: queued on the device, waiting for the contact to be reachable. */
    QUEUED,

    /** Outgoing: transmitted to the contact's phone. */
    SENT,

    /** Outgoing: the contact confirmed receipt (but hasn't read it yet). */
    DELIVERED,

    /** Outgoing: the contact opened the chat and saw the message. */
    READ,

    /** Incoming: file announced but not downloaded (auto-download off). */
    OFFERED,

    /** Incoming: download requested, waiting for the sender to be reachable. */
    REQUESTED,

    /** Incoming: not downloaded for lack of space on the phone (retried only manually). */
    NO_SPACE,

    /** Incoming: file being received. */
    RECEIVING,

    /** Incoming: from a contact for whom automatic acceptance is not enabled. */
    PENDING_APPROVAL,
    RECEIVED,
    REJECTED,

    /**
     * Outgoing: scheduled for later ([Message.scheduledAt]). Only on this phone: no send path picks
     * it up until it becomes [QUEUED] at the chosen time.
     */
    SCHEDULED,
}

data class Message(
    val id: Long,
    val uuid: String,
    val contactId: Long,
    val outgoing: Boolean,
    val kind: MessageKind,
    /** Message text, or file name. */
    val body: String,
    val fileMime: String?,
    val fileSize: Long,
    val transferred: Long,
    val timestamp: Long,
    val state: MessageState,
    /** My reaction (emoji) to this message, null = none. */
    val myReaction: String? = null,
    /** The contact's reaction, null = none. */
    val theirReaction: String? = null,
    /** Last text edit (null = never edited). */
    val editedAt: Long? = null,
    /** Previous versions of the text, oldest first: a record is kept on both phones. */
    val editHistory: List<EditedVersion> = emptyList(),
    /** Groups: who wrote it (the member's local contact) and the displayed name. null = 1:1 or mine. */
    val senderId: Long? = null,
    val senderName: String? = null,
    /** Groups: reactions of all members, already summarized (e.g. "👍 2  ❤️"), null = none. */
    val groupReactions: String? = null,
    /** Groups, my messages: delivered to how many members, out of how many. */
    val groupDelivered: Int = 0,
    val groupTotal: Int = 0,
    /** Reply: id of the quoted message (null = not a reply). */
    val replyTo: String? = null,
    /** The quoted message, if it is still in this chat (null = deleted or never received). */
    val quoted: Message? = null,
    /** Incoming and not yet seen (for the "unread messages" divider when reopening the chat). */
    val unread: Boolean = false,
    /** Disappearing message: duration and when it will vanish (null = stays). */
    val expireMs: Long? = null,
    val expiresAt: Long? = null,
    /**
     * "View once": 0 = no, 1 = to open, 2 = removed from the chat (opened by me, or mine and
     * expired), 3 = mine and opened by the recipient (removed from the chat).
     */
    val viewOnce: Int = 0,
    /** Starred message (⭐), on this phone only. */
    val starred: Boolean = false,
    /** File being auto-downloaded, not arrived yet: not shown and not notified. */
    val hidden: Boolean = false,
    /** Groups: poll with everyone's votes (null = not a poll). */
    val poll: PollView? = null,
    /** Caption of a photo, video or file (null = none). */
    val caption: String? = null,
    /**
     * Disappearing message with several photos/videos sent together: same id for all of them.
     * They are shown grouped and share a single timer (starting when the first one is read).
     */
    val timedGroup: String? = null,
    /** Voice notes: waveform from the recording (see Waveform), null = none (older versions). */
    val waveform: String? = null,
    /** Voice note transcribed on this phone (local only, never sent). */
    val transcript: String? = null,
    /** Scheduled message: sent by this phone at this time (null = normal message). */
    val scheduledAt: Long? = null,
) {
    val isReply get() = replyTo != null
    val isScheduled get() = state == MessageState.SCHEDULED
    val isViewOnce get() = viewOnce != 0

    val isEdited get() = editedAt != null
    val isImage get() = kind == MessageKind.FILE && fileMime?.startsWith("image/") == true
    val isGif get() = isImage && fileMime == "image/gif"
    /** GIF or WebP (keyboard stickers are often animated WebP): shown animated. */
    val isAnimatable get() = isGif || (isImage && fileMime == "image/webp")
    val isVideo get() = kind == MessageKind.FILE && fileMime?.startsWith("video/") == true
    val isAudio get() = kind == MessageKind.FILE && fileMime?.startsWith("audio/") == true

    /** Key of the attachment in the encrypted store (see [storageKey]). */
    val storageKey get() = storageKey(uuid, contactId, outgoing)
}

/** State of my membership in a group. */
enum class GroupState {
    ACTIVE,

    /** I left: the chat stays (read-only) until I delete it. */
    LEFT,

    /** An admin removed me. */
    REMOVED,
}

/** A group member, as listed in the roster received from the admins. */
class GroupMember(
    /** The member's X25519 key (Invisible identity): identifies them in the group. */
    val key: ByteArray,
    val onionKey: ByteArray,
    /** Name chosen by the member themselves (the one everyone sees). */
    val rosterName: String,
    /** Name shown to me: the one in my contacts if they are my contact, otherwise [rosterName]. */
    val name: String,
    val admin: Boolean,
    val joinedAt: Long,
    /** Local contact used to connect to them (null = me). */
    val contactId: Long?,
    val isMe: Boolean,
    /** Also one of my contacts (not just a group member). */
    val isContact: Boolean,
    val blocked: Boolean = false,
    /** Ed25519 key they sign their messages with (null = group created before the chain). */
    val signKey: ByteArray? = null,
    /** I asked them to add each other as contacts and they haven't answered yet. */
    val contactRequested: Boolean = false,
)

/** A member of one of my groups asks to add each other as contacts. */
class PeerRequest(val contactId: Long, val name: String, val groupName: String?, val receivedAt: Long)

class GroupInfo(
    val contactId: Long,
    val gid: ByteArray,
    val name: String,
    val epoch: Long,
    val state: GroupState,
    val members: List<GroupMember>,
    /** Invited contacts who haven't accepted yet. */
    val pending: List<Contact>,
) {
    val isActive get() = state == GroupState.ACTIVE
    val iAmAdmin get() = isActive && members.any { it.isMe && it.admin }
    val freeSlots get() = MAX_GROUP_MEMBERS - members.size - pending.size
}

/** Group invite received from one of my contacts. */
class GroupInvite(
    val id: Long,
    val gid: ByteArray,
    val fromId: Long,
    val fromName: String,
    val groupName: String,
    val memberCount: Int,
    val receivedAt: Long,
    /** I accepted: waiting for the inviter to add me. */
    val accepted: Boolean,
)

/** People in a group, me included. */
const val MAX_GROUP_MEMBERS = 20

/** Poll with votes: for each option who chose it (names as I see them) and my choices. */
class PollView(val poll: Polls.Poll, val voters: List<List<String>>, val mine: Set<Int>, val totalVoters: Int)

/** Offered disappearing-message durations (like other apps). */
val DISAPPEAR_OPTIONS = listOf(
    60L * 1000,                 // 1 minute (from reading: "read and vanish" messages)
    5L * 60 * 1000,             // 5 minutes
    60L * 60 * 1000,            // 1 hour
    24L * 60 * 60 * 1000,       // 1 day
    7L * 24 * 60 * 60 * 1000,   // 1 week
    28L * 24 * 60 * 60 * 1000,  // 4 weeks
)

/** Accepted limits for a duration received from another phone. */
const val MIN_DISAPPEAR_MS = 60_000L
const val MAX_DISAPPEAR_MS = 366L * 24 * 60 * 60 * 1000

/** A piece of personal info about a contact (e.g. "Birthday" → "12 May"). */
data class ContactField(val label: String, val value: String)

/** A text replaced by an edit: what it was and until when it stayed that way. */
data class EditedVersion(val text: String, val replacedAt: Long)

/**
 * Local key of an attachment. For incoming files it includes the contact id: a contact can never
 * overwrite another contact's files or ours, even knowing their id.
 */
fun storageKey(uuid: String, contactId: Long, outgoing: Boolean) =
    if (outgoing) uuid else "in${contactId}_$uuid"

data class ChatSummary(
    val contact: Contact,
    val lastMessage: Message?,
    val pendingCount: Int,
    /** Received messages not yet seen (green badge in the chat list). */
    val unreadCount: Int,
    /** Time of the oldest outgoing message still queued (null = none). */
    val oldestQueuedAt: Long?,
    /** Text written but not sent (shown in the list as "Draft: …"). */
    val draft: String? = null,
) {
    val delivery get() = deliveryProblem(contact, oldestQueuedAt)
}

/** Attachment categories for storage management. */
enum class MediaCategory(@androidx.annotation.StringRes val label: Int) {
    PHOTO(com.example.tuio.R.string.media_photos),
    VIDEO(com.example.tuio.R.string.media_videos),
    VOICE(com.example.tuio.R.string.media_voice),
    FILE(com.example.tuio.R.string.media_files);

    companion object {
        fun of(mime: String?): MediaCategory = when {
            mime?.startsWith("image/") == true -> PHOTO
            mime?.startsWith("video/") == true -> VIDEO
            mime?.startsWith("audio/") == true -> VOICE
            else -> FILE
        }
    }
}

/** Space used by a chat's attachments, per category. */
/** [name] = null if the contact was deleted. */
class ChatStorage(val contactId: Long, val name: String?, val bytes: Map<MediaCategory, Long>) {
    val total get() = bytes.values.sum()
}

class StorageStats(
    val mediaBytes: Long,
    val databaseBytes: Long,
    val freeBytes: Long,
    val totalBytes: Long,
    val perCategory: Map<MediaCategory, Long>,
    val perChat: List<ChatStorage>,
)

/** Delivery problems towards a contact, shown in the chat and in the list. */
enum class DeliveryProblem {
    /** Their phone is reachable but refuses the connection: they probably deleted us. */
    REFUSED,

    /** Messages queued for more than [UNREACHABLE_AFTER_MS] without any connection. */
    UNREACHABLE,
}

const val UNREACHABLE_AFTER_MS = 48L * 60 * 60 * 1000

/** Validity of a remote invite (see TuIoRepository.INVITE_VALIDITY_HOURS). */
const val INVITE_VALIDITY_MS = 48L * 60 * 60 * 1000

fun deliveryProblem(contact: Contact, oldestQueuedAt: Long?, now: Long = System.currentTimeMillis()): DeliveryProblem? = when {
    // Groups: one offline member doesn't make the whole group "unreachable". Vault: messages stay
    // on this phone only, there is nobody to deliver them to.
    oldestQueuedAt == null || contact.blocked || contact.isGroup || contact.isVault -> null
    contact.refusedAt != null -> DeliveryProblem.REFUSED
    now - oldestQueuedAt > UNREACHABLE_AFTER_MS &&
        (contact.lastSeen == null || contact.lastSeen < oldestQueuedAt) -> DeliveryProblem.UNREACHABLE
    else -> null
}
