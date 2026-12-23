package com.example.tuio.link

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Computers linked to this phone (Kumo desktop, "linked" mode). Pure JVM: the desktop app builds
 * this same file.
 *
 * Pairing (the computer has no camera, so it shows the QR and the phone scans it):
 * 1. The computer creates its device key (X25519) and publishes a temporary onion service; the QR
 *    holds the device key, the temporary onion's key and a one-time secret.
 * 2. The phone dials that onion and runs Noise IK with its HIDDEN identity towards the device key
 *    from the QR (so it is talking to the computer that showed the QR, nobody else). The first
 *    message carries the secret, the phone's name and its HIDDEN onion key; the computer answers
 *    with its name and platform. The phone stores the device and confirms with [T_PAIR_OK].
 * 3. From then on the computer dials the phone's HIDDEN onion with Noise IK (device key, phone's
 *    identity): the phone recognizes the device key, logs the access and serves the session.
 *
 * Messages are small field maps ([encode]/[decode]); unknown fields are ignored, so either side
 * can add some later.
 */
object LinkProtocol {
    /** First QR format (desktop 0.1.0 – 0.1.4): only Kumo's own scanner understood it. */
    const val QR_PREFIX = "kumo-link:"
    /**
     * QR format since desktop 0.1.5: a link the phone's camera opens in Kumo (App Link, see the
     * manifest). The pairing data stays after the '#': a browser never sends it to the website.
     */
    const val QR_LINK = "https://kumo-messenger.netlify.app/l#"
    private val QR_REGEX = Regex("""^(?:kumo-link:|kumo://l/|https://kumo-messenger\.netlify\.app/l(?:\.html)?/?#)([A-Za-z0-9_-]{100,120})$""")
    private const val QR_VERSION: Byte = 1
    const val KEY_LEN = 32
    const val SECRET_LEN = 16

    // Field "t" (message type).
    const val T_PAIR = "pair"
    const val T_PAIRED = "paired"
    const val T_PAIR_OK = "pair-ok"
    const val T_DEVICE = "device"
    /**
     * Fields: name; since phone 1.20.3 also caps = what this phone serves beyond the first protocol,
     * comma-separated ([CAP_INFO], [CAP_PUT]…): absent = an older phone (the computer hides those actions).
     */
    const val T_DEVICE_OK = "device-ok"
    /** Chat pictures ([W_PHOTO]) and cards ([T_INFO]). */
    const val CAP_INFO = "info"
    /** Files, polls and places sent from the computer ([T_PUT], [T_SEND_POLL], [T_SEND_LOCATION]). */
    const val CAP_PUT = "put"
    /**
     * Chat and message actions ([T_CHAT_ACT], [T_MSG_ACT], replies with [T_SEND] reply) and the
     * message fields they need (reactions, quotes, polls). Since phone 1.20.4.
     */
    const val CAP_ACT = "act"
    /**
     * More message actions ([A_DOWNLOAD], [A_STAR], [A_PIN_MSG], [A_FORWARD], [A_UNPIN_MSG]), message
     * info ([T_MSG_INFO]), the star and pinned-message fields. Since phone 1.20.6.
     */
    const val CAP_EXTRA = "extra"
    val CAPS = listOf(CAP_INFO, CAP_PUT, CAP_ACT, CAP_EXTRA)
    const val T_PING = "ping"
    const val T_PONG = "pong"

    // Chats (linked session). The computer asks, the phone pushes the current state now and again
    // at every change, as a list framed by begin/end (one frame per item).
    /**
     * Computer → phone: send the chat list, and again whenever it changes. arch = 1 (since 1.20.6,
     * [CAP_EXTRA]): archived chats too, after the others, with archived = 1 (older phones ignore it).
     */
    const val T_SUB_CHATS = "sub-chats"
    const val T_CHATS_BEGIN = "chats-begin"
    /**
     * Fields: id, name, group (0/1), kind, text, at, out (0/1), state, sender, unread, pinned;
     * 1:1 chats also online (0/1, connected to the phone right now) and seen (last seen, ms);
     * photo = version of the chat's picture on the phone (absent = none), fetched with [W_PHOTO];
     * muted (0/1). Since phone 1.20.3. Since 1.20.4 also blocked (1:1, 0/1).
     */
    const val T_CHAT = "chat"
    /**
     * Phone → computer: the phone just notified a message (fields chat, title, text), with its own
     * rules: muted chats, hidden chats, text only if previews are on, nothing in the empty Kumo.
     */
    const val T_NOTIFY = "notify"
    const val T_CHATS_END = "chats-end"
    /**
     * Computer → phone: the chat on screen (field chat; empty = none) and how many of its latest
     * messages to show (field limit, default [MSG_WINDOW], at most [MSG_MAX]). Its messages are pushed.
     * pend = 1: the computer shows messages still to approve, as [K_PENDING] (since phone 1.20.5;
     * older computers don't ask and never get them).
     */
    const val T_OPEN = "open"
    const val T_MSGS_BEGIN = "msgs-begin"
    /**
     * Fields: chat, id, out, kind, text, at, state, sender, edited (0/1); attachments also size, mime,
     * media (1 = on the phone, can be fetched), save (1 = the original may be saved), transcript.
     * Since phone 1.20.4 ([CAP_ACT]) also: my = my reaction, their = the contact's (1:1),
     * reacts = the members' reactions summarized (groups, e.g. "👍 2  ❤️"); a reply has qo (1 = the
     * quoted message is mine), qs (its sender) and qt (start of its text), or qm = 1 when it is no longer
     * there; a poll has pm (0/1 multiple answers), p<i> (option), pn<i> (votes), pmine (my choices, "0,2").
     * A message still to approve (kind [K_PENDING], only when asked with pend) has no content at all,
     * only pf = 1 for a file and its size: accepted or rejected with [A_ACCEPT] / [A_REJECT].
     * Since 1.20.6 ([CAP_EXTRA]) also star (1 = starred on the phone), fw (1 = can be forwarded) and
     * exp (a timed message: ms after reading).
     */
    const val T_MSG = "msg"
    /**
     * Fields: chat, more (1 = older messages exist beyond the limit); since phone 1.20.4 also
     * act (1 = I can still write in this chat: react, edit, delete for everyone, vote); since
     * 1.20.5 auto (1 = this contact's messages are accepted without asking); since 1.20.6, when a
     * message is pinned at the top of the chat, pin (its id, if among those sent), pk and pt (its kind
     * and text).
     */
    const val T_MSGS_END = "msgs-end"

    /**
     * Computer → phone: an action on a chat of the list (fields chat, a). a = [A_PIN], [A_UNPIN],
     * [A_ARCHIVE], [A_MUTE] (until = ms, [Long.MAX_VALUE] = always), [A_UNMUTE]; 1:1 only [A_BLOCK],
     * [A_UNBLOCK] and [A_RENAME] (name); since 1.20.5 [A_ACCEPT_ALL] (every message waiting, and the
     * contact's next ones without asking). Refused: [T_ERROR] with what = [T_CHAT_ACT] and a. The new
     * state arrives with the chat list. Since phone 1.20.4.
     */
    const val T_CHAT_ACT = "chat-act"
    const val A_PIN = "pin"
    const val A_UNPIN = "unpin"
    const val A_ARCHIVE = "archive"
    const val A_MUTE = "mute"
    const val A_UNMUTE = "unmute"
    const val A_BLOCK = "block"
    const val A_UNBLOCK = "unblock"
    const val A_RENAME = "rename"
    const val A_ACCEPT_ALL = "accept-all"
    /** Removes the message pinned at the top of the chat (since 1.20.6, [CAP_EXTRA]). */
    const val A_UNPIN_MSG = "unpin-msg"
    // Since 1.20.6 ([CAP_EXTRA]): out of the archive; clear all messages; delete the chat (a group is
    // left first); 1:1 only: always accept on/off, calls off/on, my notes (n = count, l<i> / v<i>).
    const val A_UNARCHIVE = "unarchive"
    const val A_CLEAR = "clear"
    const val A_DELETE_CHAT = "delete"
    const val A_AUTO_ON = "auto-on"
    const val A_AUTO_OFF = "auto-off"
    const val A_CALLS_OFF = "calls-off"
    const val A_CALLS_ON = "calls-on"
    const val A_NOTES = "notes"
    /**
     * The text left in the computer's input field (text, empty = none), kept by the phone as its
     * own draft: it survives the computer being turned off and comes back in the list (field draft).
     */
    const val A_DRAFT = "draft"
    /** Most notes on a contact (TuIoRepository.MAX_EXTRA_FIELDS). */
    const val NOTES_MAX = 30
    /** Longest name the computer may give a contact (as on the phone). */
    const val NAME_MAX = 40
    // Groups, since 1.20.6 ([CAP_EXTRA]); the phone's rules apply (admins only, except leaving):
    // rename (name), make admin / remove a member (k = member key, as in the card's m<i>k), invite
    // contacts (n = count, c<i> = chat ids of the list), cancel an invite (c), leave.
    const val A_GROUP_RENAME = "g-rename"
    const val A_GROUP_ADMIN = "g-admin"
    const val A_GROUP_REMOVE = "g-remove"
    const val A_GROUP_INVITE = "g-invite"
    const val A_GROUP_CANCEL = "g-cancel"
    const val A_GROUP_LEAVE = "g-leave"
    /** Most contacts invited with one request (the phone's group limit is lower). */
    const val GROUP_PICK_MAX = 64

    /**
     * Computer → phone: people, not tied to an open chat (fields req, a). a = [P_INVITE_LINK] (mode =
     * FAST / HIDDEN, name: who it is for; answer link), [P_ADD_CONTACT] (link, name; answer chat),
     * [P_NEW_GROUP] (name, n, c<i> = chat ids to invite; answer chat), [P_INVITE_ACCEPT] /
     * [P_INVITE_DECLINE] (id of a group invite in [T_GROUP_INVITES]). Answer [T_PEOPLE_OK] (req,
     * then link or chat); refused: [T_ERROR] with what = [T_PEOPLE] and req (reason = [R_OWN] for my
     * own invite, [R_BAD] for a link that is not an invite). Since phone 1.20.6 ([CAP_EXTRA]).
     */
    const val T_PEOPLE = "people"
    const val T_PEOPLE_OK = "people-ok"
    const val P_INVITE_LINK = "invite-link"
    const val P_ADD_CONTACT = "add-contact"
    const val P_NEW_GROUP = "new-group"
    const val P_INVITE_ACCEPT = "invite-accept"
    const val P_INVITE_DECLINE = "invite-decline"
    const val R_OWN = "own"
    const val R_BAD = "bad"

    /**
     * Phone → computer (to computers that asked for archived chats too): group invites received,
     * sent again whenever they change. Per invite i<i>i (id), i<i>f (from), i<i>n (group name),
     * i<i>c (members), i<i>a (1 = accepted, waiting for the group). Since phone 1.20.6.
     */
    const val T_GROUP_INVITES = "g-invites"
    /** Most invites listed. */
    const val INVITES_MAX = 50

    /**
     * Computer → phone: an action on a message of the open chat (fields chat, id, a).
     * a = [A_REACT] (emoji, empty = remove), [A_EDIT] (text: one of my texts or captions),
     * [A_DELETE_ME], [A_DELETE_ALL] (mine only), [A_VOTE] (c = choices, "0,2"; groups); since 1.20.5
     * [A_ACCEPT] and [A_REJECT], the only actions on a message still to approve; with [CAP_EXTRA]
     * [A_DOWNLOAD] (a file offered by the contact), [A_STAR] / [A_UNSTAR], [A_PIN_MSG] (at the top of
     * the chat), [A_FORWARD] (to = chat of the list); on a scheduled message [A_SEND_NOW] and
     * [A_RESCHEDULE] (at = ms).
     * Refused: [T_ERROR] with what = [T_MSG_ACT] and a. Since phone 1.20.4.
     */
    const val T_MSG_ACT = "msg-act"
    const val A_REACT = "react"
    const val A_EDIT = "edit"
    const val A_DELETE_ME = "del-me"
    const val A_DELETE_ALL = "del-all"
    const val A_VOTE = "vote"
    const val A_ACCEPT = "accept"
    const val A_REJECT = "reject"
    const val A_DOWNLOAD = "download"
    const val A_STAR = "star"
    const val A_UNSTAR = "unstar"
    const val A_PIN_MSG = "pin-msg"
    const val A_FORWARD = "forward"
    const val A_SEND_NOW = "send-now"
    const val A_RESCHEDULE = "reschedule"

    /**
     * Computer → phone: details of a message on screen (fields chat, id). Answer, one frame of the same
     * type: chat, id; my messages sent / delivered / read (ms, 1:1) or, in groups, per member m<i>n
     * (name), m<i>s (state), m<i>d / m<i>r (delivered / read, ms); reactions r<i>n (name, absent = me)
     * and r<i>e (emoji); earlier versions h<i>t (text) and h<i>a (replaced at, ms); cut = 1 when
     * shortened to fit. Refused: [T_ERROR] with what = [T_MSG_INFO]. Since phone 1.20.6 ([CAP_EXTRA]).
     */
    const val T_MSG_INFO = "msg-info"

    /**
     * Computer → phone: messages to list (fields req, what = [W_SEARCH] with q, or [W_STARRED]),
     * from the chats the computer sees. Answer, one frame [T_FOUND]: req, then per message f<i>c (chat),
     * f<i>i (id), f<i>a (at), f<i>o (1 = mine), f<i>s (sender), f<i>k (kind), f<i>t (start of the text);
     * cut = 1 when shortened. Since phone 1.20.6 ([CAP_EXTRA]).
     */
    const val T_FIND = "find"
    const val T_FOUND = "found"
    const val W_SEARCH = "search"
    const val W_STARRED = "starred"
    /** Longest reaction accepted (one emoji, possibly with modifiers). */
    const val REACTION_MAX = 16

    /**
     * Computer → phone: an attachment of a message on screen (fields req = id chosen by the
     * computer, chat, id, what = [W_THUMB] / [W_VIEW] / [W_AUDIO] / [W_FILE]). Answer: data-begin,
     * data × n, data-end, or error what=get. Thumbnails and views are JPEGs re-encoded by the phone
     * (the computer never decodes an image as received from a contact); audio is decoded by the
     * phone to 16 kHz mono 16-bit PCM.
     */
    const val T_GET = "get"
    /** Computer → phone: stop a transfer (field req). */
    const val T_CANCEL = "cancel"
    /** Fields: req, size (-1 = unknown), mime, name. */
    const val T_DATA_BEGIN = "data-begin"
    /** Fields: req, data (base64url, at most [DATA_CHUNK] bytes). */
    const val T_DATA = "data"
    const val T_DATA_END = "data-end"

    const val W_THUMB = "thumb"
    const val W_VIEW = "view"
    const val W_AUDIO = "audio"
    const val W_FILE = "file"
    /** The picture of a chat in the list (field chat, no id): a small JPEG. Since phone 1.20.3. */
    const val W_PHOTO = "photo"
    /** Largest picture sent with [W_PHOTO] (the phone's group photo limit). */
    const val PHOTO_MAX_BYTES = 64 * 1024
    /**
     * Computer → phone: the card of a chat in the list (field chat). Answer: one frame with the same
     * type, chat, and type-specific fields (see LinkedChatServer.info); nothing for unknown chats.
     * Since phone 1.20.3 (older phones ignore it).
     */
    const val T_INFO = "info"
    /** Most members listed in a group card. */
    const val INFO_MAX_MEMBERS = 256

    /**
     * Computer → phone: a file to send in a chat (fields req, chat, name, size, caption optional),
     * followed by [T_PUT_DATA] frames (req, data: base64url, at most [DATA_CHUNK] bytes) and
     * [T_PUT_END] (req). The phone answers [T_PUT_OK] (req) once the message is queued, or
     * [T_ERROR] with what = [T_PUT] and req (refused, too big, no space, broken); [T_CANCEL] stops it.
     * Since phone 1.20.3; with [CAP_EXTRA] also exp (timed, ms) or once = 1 ("view once"), photos
     * and videos only.
     */
    const val T_PUT = "put"
    const val T_PUT_DATA = "put-data"
    const val T_PUT_END = "put-end"
    const val T_PUT_OK = "put-ok"
    /** Largest file the phone takes (its own limit, TuIoRepository.MAX_FILE_SIZE). */
    const val PUT_MAX_BYTES = 100L * 1024 * 1024
    /** Computer → phone: a poll in a group (fields chat, q, o0…o11, multi 0/1). Since phone 1.20.3. */
    const val T_SEND_POLL = "send-poll"
    /** Computer → phone: a place (fields chat, lat, lon, label). Since phone 1.20.3. */
    const val T_SEND_LOCATION = "send-location"
    const val POLL_MAX_OPTIONS = 12
    const val DATA_CHUNK = 32 * 1024
    const val PCM_RATE = 16_000
    /**
     * Computer → phone: send a text (fields chat, text); since phone 1.20.4 ([CAP_ACT]) also
     * reply = id of the message on screen it answers; with [CAP_EXTRA] exp (timed: gone this many ms
     * after reading) or at (scheduled: sent then by the phone, ms). Older phones ignore them, so the
     * computer offers them only with [CAP_EXTRA].
     */
    const val T_SEND = "send"
    /** Computer → phone: the open chat was seen on the computer (field chat). */
    const val T_SEEN = "seen"
    /** Phone → computer: a request was refused (field what). */
    const val T_ERROR = "error"

    // Message kinds (field kind).
    const val K_TEXT = "text"
    const val K_PHOTO = "photo"
    const val K_VIDEO = "video"
    const val K_VOICE = "voice"
    const val K_FILE = "file"
    const val K_EVENT = "event"
    const val K_POLL = "poll"
    const val K_LOCATION = "location"
    /** A message still to approve: no content until it is accepted. */
    const val K_PENDING = "pending"
    /** Chat list only: a state written by the phone instead of the last message (to accept, invited…). */
    const val K_NOTE = "note"

    /** Messages of the open chat sent to the computer (the most recent ones). */
    const val MSG_WINDOW = 150
    /** Upper bound for "older messages" (each step adds [MSG_WINDOW]). */
    const val MSG_MAX = 1500

    /** Content of the QR shown by the computer. */
    class Qr(val deviceKey: ByteArray, val onionKey: ByteArray, val secret: ByteArray) {
        fun encode(): String = QR_LINK + b64(byteArrayOf(QR_VERSION) + deviceKey + onionKey + secret)

        companion object {
            /** The QR text, in any of its formats (old prefix, kumo://l/, the https link). */
            fun parse(text: String): Qr? {
                val payload = QR_REGEX.find(text.trim())?.groupValues?.get(1) ?: return null
                val b = runCatching { Base64.getUrlDecoder().decode(payload) }.getOrNull() ?: return null
                if (b.size != 1 + KEY_LEN + KEY_LEN + SECRET_LEN || b[0] != QR_VERSION) return null
                return Qr(
                    b.copyOfRange(1, 1 + KEY_LEN),
                    b.copyOfRange(1 + KEY_LEN, 1 + 2 * KEY_LEN),
                    b.copyOfRange(1 + 2 * KEY_LEN, b.size),
                )
            }
        }
    }

    /** Fields → bytes: per field, key and value as UTF-8, each preceded by its 2-byte length. */
    fun encode(fields: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((k, v) in fields) {
            for (part in listOf(k, v)) {
                val b = part.toByteArray(Charsets.UTF_8)
                require(b.size <= 0xFFFF)
                out.write(b.size shr 8); out.write(b.size and 0xFF); out.write(b)
            }
        }
        return out.toByteArray()
    }

    /** Bytes → fields; empty map if malformed. */
    fun decode(bytes: ByteArray): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        fun next(): String? {
            if (i + 2 > bytes.size) return null
            val len = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            i += 2
            if (i + len > bytes.size) return null
            return String(bytes, i, len, Charsets.UTF_8).also { i += len }
        }
        while (i < bytes.size) {
            val k = next() ?: return emptyMap()
            val v = next() ?: return emptyMap()
            map[k] = v
        }
        return map
    }

    fun secretMatches(expected: ByteArray, given: String?): Boolean {
        val g = given?.let { runCatching { unb64(it) }.getOrNull() } ?: return false
        return MessageDigest.isEqual(expected, g)
    }

    fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    /** Shown on both sides at pairing, so the user can match the right computer. */
    fun shortCode(deviceKey: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").digest(deviceKey)
        val n = ((h[0].toInt() and 0xFF) shl 16) or ((h[1].toInt() and 0xFF) shl 8) or (h[2].toInt() and 0xFF)
        return "%03d %03d".format(n / 1000 % 1000, n % 1000)
    }
}
