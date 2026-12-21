package app.kumo.desktop.peer

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * The phone's peer protocol, as far as the desktop account speaks it (wire-compatible with
 * com.example.tuio.net.PeerProtocol / HandshakePayload and com.example.tuio.invite.Invite).
 * Frames travel only inside the Noise channel: 1 type byte + content.
 */
object PeerWire {
    const val TEXT: Byte = 1        // {id, body, r?, x?, v?}
    const val ACK: Byte = 2         // {id, p?}
    const val FILE_HEADER: Byte = 3 // {id, name, mime, size, sha}
    const val FILE_CHUNK: Byte = 4  // raw bytes
    const val FILE_END: Byte = 5
    const val BYE: Byte = 6
    const val READ: Byte = 7        // {ids: [...]}
    const val FILE_OFFER: Byte = 8  // {id, name, mime, size, sha, x?, v?, cap?}
    const val FILE_REQUEST: Byte = 9 // {id}
    const val REACTION: Byte = 10   // {id, e} (e = "": reaction removed)
    const val EDIT: Byte = 11       // {id, body}
    // Groups (see GroupStore): the message types above with "g" = group id, plus these.
    const val GROUP_INVITE: Byte = 12   // {g, n, c}
    const val GROUP_JOIN: Byte = 13     // {g, k, o, n, sk}
    const val GROUP_DECLINE: Byte = 14  // {g}
    const val GROUP_ROSTER: Byte = 15   // {g, e, n, s, rm?, m: [{k, o, n, a, t, sk}]}
    const val GROUP_LEAVE: Byte = 16    // {g}
    const val GROUP_HAVE: Byte = 17     // {g, ids, hub, nt}
    const val GROUP_WANT: Byte = 18     // {g, ids}
    const val GROUP_KEY: Byte = 19      // {g, sk}
    const val PEER_REQUEST: Byte = 20   // {n, gn}: a group member who is not my contact asks to add each other
    const val PEER_ACCEPT: Byte = 21    // {}: I accept
    const val GROUP_SEEN: Byte = 22     // {g, id, k: [...]}
    const val GROUP_READ: Byte = 23     // {g, ids}
    const val PIN: Byte = 25            // {id ("" = removed), g?}: message pinned at the top of the chat
    const val POLL_VOTE: Byte = 26      // {g, id, o: [indexes]} ([] = vote removed)
    const val VIEW_ONCE_OPENED: Byte = 27 // {id, g?}: I opened your "view once" (to the author)
    const val GROUP_INFO: Byte = 28     // {g, n?, nt?, p?, pt?}
    const val GROUP_DELEGATE: Byte = 34 // {g, d: [{id, k: [...]}]}
    const val PROFILE: Byte = 35        // {h} (version of theirs I have) and/or {t, p} (mine: version, JPEG b64, "" = removed)

    /** Profile photos: same limits as the phone (TuIoRepository.MAX_GROUP_PHOTO_BYTES, GROUP_PHOTO_PX). */
    const val MAX_PHOTO_BYTES = 36 * 1024
    const val PHOTO_PX = 256
    const val DELETE: Byte = 36     // {id}

    /** Same limits as the phone (TuIoRepository.MAX_INCOMING_TEXT_CHARS, READ_BATCH). */
    const val MAX_TEXT_CHARS = 16_000
    const val READ_BATCH = 200
    /** Files: same limits and chunk size as the phone. */
    const val MAX_FILE_SIZE = 100L * 1024 * 1024
    const val CHUNK_SIZE = 48 * 1024
    const val MAX_CAPTION_CHARS = 1024
    /** Reactions: same limit as the phone (PeerProtocol.MAX_REACTION_CHARS). */
    const val MAX_REACTION_CHARS = 16
    /** The reactions offered by the desktop (the same quick set as the phone). */
    val QUICK_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")
    /** Disappearing messages: same bounds as the phone (Models.kt). */
    const val MIN_DISAPPEAR_MS = 60_000L
    const val MAX_DISAPPEAR_MS = 366L * 24 * 60 * 60 * 1000

    private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /** Message ids: canonical UUIDs only (as the phone's Sanitize.isValidId). */
    fun isValidId(id: String) = UUID_REGEX.matches(id)

    /** Names from the network: no control, format or bidi characters (as Sanitize.displayText). */
    fun displayText(text: String, max: Int): String =
        text.replace(Regex("\\s+"), " ")
            .filterNot { Character.getType(it).let { t -> t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt() } }
            .trim().take(max)

    /**
     * Safe file name (as the phone's Sanitize.fileName, plus the desktop's rules: no trailing dots
     * or spaces, no Windows device names; see SafeFiles).
     */
    fun fileName(name: String): String = app.kumo.desktop.SafeFiles.name(displayText(name, 120))

    /** MIME type inferred locally from the extension: the one declared by the sender is never trusted. */
    fun mimeFor(fileName: String): String = MIME[fileName.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    private val MIME = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "heic" to "image/heic", "bmp" to "image/bmp", "mp4" to "video/mp4", "3gp" to "video/3gpp", "webm" to "video/webm",
        "m4a" to "audio/mp4", "mp3" to "audio/mpeg", "ogg" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/wav",
        "pdf" to "application/pdf", "txt" to "text/plain", "zip" to "application/zip",
        "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    /** Captions: no control characters except newlines, bounded (as the phone's cleanCaption). */
    fun caption(raw: String?): String? =
        raw?.filter { !it.isISOControl() || it == '\n' }?.trim()?.take(MAX_CAPTION_CHARS)?.takeIf { it.isNotBlank() }

    /**
     * An incoming reaction: null = removed. Over the limit or with control characters it is a
     * protocol violation (as on the phone); format characters other than the emoji joiner (ZWJ)
     * are dropped, so no bidi override can reach the screen.
     */
    fun reaction(raw: String): String? {
        if (raw.length > MAX_REACTION_CHARS || raw.any { it.isISOControl() }) throw java.io.IOException("bad reaction")
        return raw.filter { it == '‍' || Character.getType(it) != Character.FORMAT.toInt() }.takeIf { it.isNotBlank() }
    }

    /** One of my reactions as it may be stored and sent: any emoji within the phone's limits, or null. */
    fun ownReaction(emoji: String?): String? = emoji?.let { runCatching { reaction(it) }.getOrNull() }

    /** The message quoted by a reply: only a valid id, anything else is ignored (as the phone). */
    fun replyOf(j: JSONObject): String? = j.optString("r").takeIf(::isValidId)

    fun frame(type: Byte, json: JSONObject) = byteArrayOf(type) + json.toString().toByteArray()
    fun frame(type: Byte) = byteArrayOf(type)
    fun frame(type: Byte, data: ByteArray) = byteArrayOf(type) + data
    fun body(frame: ByteArray): ByteArray = frame.copyOfRange(1, frame.size)
    fun json(frame: ByteArray) = JSONObject(String(frame, 1, frame.size - 1))
    fun ids(j: JSONObject): List<String> {
        val a: JSONArray = j.getJSONArray("ids")
        if (a.length() > READ_BATCH) throw java.io.IOException("too many ids")
        return (0 until a.length()).map { a.getString(it) }.filter(::isValidId)
    }

    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)
}

/** Noise handshake payload (same JSON as the phone's HandshakePayload). */
class Hello(
    val name: String,
    val onionKey: ByteArray?,
    val token: ByteArray?,
    val postQuantum: Boolean,
) {
    fun encode(): ByteArray = JSONObject().apply {
        put("v", 1)
        put("n", name.take(40))
        onionKey?.let { put("o", PeerWire.b64(it)) }
        token?.let { put("t", PeerWire.b64(it)) }
        // Never "d" (direct addresses): the desktop account is reachable only through Tor.
        if (postQuantum) put("pq", 1)
    }.toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray): Hello = runCatching {
            val j = JSONObject(String(bytes))
            Hello(
                name = PeerWire.displayText(j.optString("n"), 40),
                onionKey = j.optString("o").takeIf { it.isNotEmpty() }?.let(PeerWire::unb64)?.takeIf { it.size == 32 },
                token = j.optString("t").takeIf { it.isNotEmpty() }?.let(PeerWire::unb64)?.takeIf { it.size == PeerInvite.TOKEN_LEN },
                postQuantum = j.optInt("pq") == 1,
            )
        }.getOrDefault(Hello("", null, null, false))
    }
}

/**
 * Invite, same binary format as the phone (version 2, 74 bytes): only public data, so it can travel
 * over any channel; authenticity comes from the safety code.
 */
class PeerInvite(
    /** The phone's Invisible (Tor only) identity; the desktop's own invites are always Invisible. */
    val hidden: Boolean,
    val publicKey: ByteArray,
    val token: ByteArray,
    val onionKey: ByteArray,
    val postQuantum: Boolean,
) {
    init {
        require(publicKey.size == 32 && token.size == TOKEN_LEN && onionKey.size == 32)
    }

    fun encode(): String {
        val flags = ((if (hidden) 1 else 0) or (if (postQuantum) 2 else 0)).toByte()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(VERSION, flags) + publicKey + token + onionKey)
    }

    fun toText(): String = SCHEME_PREFIX + encode()

    companion object {
        const val SCHEME_PREFIX = "kumo://i/"
        const val TOKEN_LEN = 8
        private const val VERSION: Byte = 2
        private const val SIZE = 2 + 32 + TOKEN_LEN + 32
        private val LINK_REGEX = Regex("""(?:kumo://i/|tuio://i/|https://[A-Za-z0-9.-]+/i(?:\.html)?/?#)([A-Za-z0-9_-]{90,})""")

        /** Finds and decodes an invite inside any pasted text. */
        fun parse(text: String): PeerInvite? = runCatching {
            val payload = LINK_REGEX.find(text)?.groupValues?.get(1) ?: return null
            val b = Base64.getUrlDecoder().decode(payload)
            if (b.size != SIZE || b[0] != VERSION) return null
            PeerInvite(
                hidden = (b[1].toInt() and 1) == 1,
                publicKey = b.copyOfRange(2, 34),
                token = b.copyOfRange(34, 34 + TOKEN_LEN),
                onionKey = b.copyOfRange(34 + TOKEN_LEN, SIZE),
                postQuantum = (b[1].toInt() and 2) == 2,
            )
        }.getOrNull()
    }
}
