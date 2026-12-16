package com.example.tuio.net

import android.util.Base64
import com.example.tuio.data.Sanitize
import org.json.JSONArray
import org.json.JSONObject

/**
 * Application protocol, transmitted ONLY inside the Noise channel (encrypted and authenticated).
 * Each frame: 1 type byte + content.
 */
object PeerProtocol {
    const val TEXT: Byte = 1        // JSON {id, body}
    const val ACK: Byte = 2         // JSON {id}
    const val FILE_HEADER: Byte = 3 // JSON {id, name, mime, size, sha}
    const val FILE_CHUNK: Byte = 4  // raw bytes
    const val FILE_END: Byte = 5    // empty
    const val BYE: Byte = 6         // empty: orderly close
    const val READ: Byte = 7        // JSON {ids: [...]}: read receipts
    const val FILE_OFFER: Byte = 8  // JSON {id, name, mime, size, sha}: announcement, WITHOUT content
    const val FILE_REQUEST: Byte = 9 // JSON {id}: "send me this file" (auto-download or "Download")
    const val REACTION: Byte = 10   // JSON {id, e}: reaction to a message (e = "" removes it).
                                    // Older versions ignore unknown types.
    const val EDIT: Byte = 11       // JSON {id, body}: the sender edited one of their text messages

    // ---------------------------------------------------------------- Groups
    // Group messages use the normal types (TEXT, FILE_OFFER, ACK, REACTION, EDIT,
    // FILE_REQUEST, FILE_HEADER) plus the field "g" = group id (32 bytes, base64).
    // All group traffic uses the Invisible identity (Tor only).
    const val GROUP_INVITE: Byte = 12  // JSON {g, n, c}: an admin invites me (1:1 channel)
    const val GROUP_JOIN: Byte = 13    // JSON {g, k, o, n}: I accept, here is my Invisible identity (1:1)
    const val GROUP_DECLINE: Byte = 14 // JSON {g}: I decline the invite (1:1)
    const val GROUP_ROSTER: Byte = 15  // JSON {g, e, n, m:[{k, o, n, a, t}]}: member list, only from an admin
    const val GROUP_LEAVE: Byte = 16   // JSON {g}: I leave the group
    // Group message chain: TEXT/FILE_OFFER with "g" also carry the author "a", the counter
    // "lc", the time "ts", the previously seen messages "p" and the author's signature "s". So any
    // member can relay them to the others (they reach everyone sooner) without being able to alter them.
    const val GROUP_HAVE: Byte = 17    // JSON {g, ids:[...]}: the latest messages I have (when the connection opens)
    const val GROUP_WANT: Byte = 18    // JSON {g, ids:[...]}: I am missing these (missing chain links)
    const val GROUP_KEY: Byte = 19     // JSON {g, sk}: my signing key, to the admins (groups created earlier)
    // Between group members who are not contacts: "let's add each other as contacts".
    const val PEER_REQUEST: Byte = 20  // JSON {n, gn}: my name and the group where we met
    const val PEER_ACCEPT: Byte = 21   // JSON {}: I accept
    // Tree / hub spreading: whoever passed a message tells the author who received it, so the
    // author does not have to send it again (safety net only for those not reported).
    const val GROUP_SEEN: Byte = 22    // JSON {g, id, k:[keys of the members who received it]}
    // Group read receipts: a member tells the author which of their messages they read (blue ✓✓
    // when everyone has read them). Only if the member has read receipts enabled.
    const val GROUP_READ: Byte = 23    // JSON {g, ids:[...]}

    // ---------------------------------------------------------------- Version 1.5
    // TEXT and FILE_OFFER may also have "x" (timed message: milliseconds before it disappears
    // from the phones) and "v": 1 ("view once"). In groups these fields are signed.
    // Since 1.12 timed messages are per message ("x"): CHAT_TIMER is still received from older
    // versions but ignored. FILE_OFFER may also have "cap" = caption (signed in groups).
    // Since 1.13 a timed FILE_OFFER may have "tg" (UUID): photos/videos sent together, shown
    // grouped and with a single timer (starting when the first is read). Signed in groups.
    const val CHAT_TIMER: Byte = 24    // JSON {ms (0 = off), g?}: chat timed messages (obsolete)
    const val PIN: Byte = 25           // JSON {id ("" = removed), g?}: message pinned at the top of the chat
    const val POLL_VOTE: Byte = 26     // JSON {g, id, o:[indexes]}: my vote in a poll ([] = removed)
    const val VIEW_ONCE_OPENED: Byte = 27 // JSON {id, g?}: I opened your "view once" (to the author)
    // Group name and photo, only from an admin. Each with its own modification time (newest wins),
    // independent of the member list: two admins changing different things do not cancel each other.
    const val GROUP_INFO: Byte = 28    // JSON {g, n?, nt?, p? (JPEG base64, "" = removed), pt?}

    // ---------------------------------------------------------------- Calls (1.9, experimental)
    // 1:1 only, over the same Noise channel as messages (direct or Tor). One call at a time.
    const val CALL_OFFER: Byte = 29    // JSON {id}: I'm calling you
    const val CALL_RINGING: Byte = 30  // JSON {id}: it's ringing
    const val CALL_ACCEPT: Byte = 31   // JSON {id}: I answer
    const val CALL_END: Byte = 32      // JSON {id, r}: end (r = hangup, declined, busy, timeout)
    const val CALL_AUDIO: Byte = 33    // binary: sequence number (2 bytes) + G.711 μ-law 8 kHz audio

    // Groups, delivery entrusted to other members: the author has been unable to reach someone
    // for a while and asks whoever already has the message to deliver it (as soon as they find
    // them online). Older versions ignore it.
    const val GROUP_DELEGATE: Byte = 34 // JSON {g, d:[{id, k:[keys of the members to reach]}]}

    // Profile photo between contacts (1:1). When the connection opens each says which version of
    // the other's photo they have ({h}); whoever has a newer one sends it ({t, p}). p = JPEG base64,
    // "" = removed or not shared. Older versions ignore it.
    const val PROFILE: Byte = 35       // JSON {h} or {t, p}

    // Delete for everyone (1.12): the author withdraws one of THEIR messages ({id}, g? in groups).
    // The receiver removes it and leaves a "message deleted" notice. Older versions ignore it.
    const val DELETE: Byte = 36        // JSON {id, g?}
    // Secure chat from the Fast chat (1.12): my one-time Invisible invite ({i} = Invite.encode()),
    // sent only inside the already encrypted and authenticated Fast channel. Older versions ignore it.
    const val SECURE_INVITE: Byte = 37 // JSON {i}

    // Video calls (1.19): the offer adds "v":1 (this phone can send and show H.264 video) and
    // "vc":1 (the caller wants video from the start); the answer adds "v":1. Older versions
    // ignore both types and the call stays voice only.
    /** Binary: frame id (2 bytes), piece index (1), piece count (1), then a piece of a video frame. */
    const val CALL_VIDEO: Byte = 38
    /** JSON {id, on?, kf?}: my camera is on/off; kf = please send a full (key) frame. */
    const val CALL_VIDEO_CTRL: Byte = 39

    /** Maximum length of a reaction (one emoji, even composite: families, flags, skin tones). */
    const val MAX_REACTION_CHARS = 16

    const val CHUNK_SIZE = 48 * 1024

    fun frame(type: Byte, json: JSONObject) = byteArrayOf(type) + json.toString().toByteArray()
    fun frame(type: Byte, data: ByteArray = ByteArray(0)) = byteArrayOf(type) + data

    fun json(frame: ByteArray) = JSONObject(String(frame, 1, frame.size - 1))
    fun body(frame: ByteArray): ByteArray = frame.copyOfRange(1, frame.size)
}

/** Noise handshake payload: who I am, my onion, the optional invite token and the direct addresses. */
class HandshakePayload(
    val name: String,
    val onionKey: ByteArray?,
    val token: ByteArray?,
    val directEndpoints: List<String>?,
    /**
     * This Kumo supports the hybrid post-quantum handshake (see Noise): from the next connection
     * on, the other side uses it with us. Older versions ignore the field.
     */
    val postQuantum: Boolean = true,
) {
    fun encode(): ByteArray = JSONObject().apply {
        put("v", 1)
        put("n", name.take(40))
        onionKey?.let { put("o", b64(it)) }
        token?.let { put("t", b64(it)) }
        directEndpoints?.let { put("d", JSONArray(it)) }
        if (postQuantum) put("pq", 1)
    }.toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray): HandshakePayload = runCatching {
            val j = JSONObject(String(bytes))
            HandshakePayload(
                name = Sanitize.displayText(j.optString("n"), 40),
                onionKey = j.optString("o").takeIf { it.isNotEmpty() }?.let(::unb64)?.takeIf { it.size == 32 },
                token = j.optString("t").takeIf { it.isNotEmpty() }?.let(::unb64)?.takeIf { it.size == 8 },
                // Only valid literal IPs: never host names (that would bypass Tor with a DNS request).
                directEndpoints = j.optJSONArray("d")?.let { arr ->
                    (0 until minOf(arr.length(), 6)).mapNotNull { Sanitize.directEndpoint(arr.getString(it)) }
                },
                postQuantum = j.optInt("pq") == 1,
            )
        }.getOrDefault(HandshakePayload("", null, null, null, postQuantum = false))

        private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
        private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
    }
}
