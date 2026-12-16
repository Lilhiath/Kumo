package com.example.tuio.invite

import android.util.Base64
import com.example.tuio.data.ConnectionMode

/**
 * Invitation to chat. It contains ONLY public data, so it can travel over insecure channels
 * (SMS, other apps, QR). What must be protected is AUTHENTICITY, guaranteed by an in-person QR
 * scan or by the safety code compared by voice.
 *
 * Binary format (74 bytes → 99 characters, fits in a single SMS):
 * ```
 * [0]      version
 * [1]      flags (bit0 = Invisible mode, bit1 = supports the post-quantum handshake;
 *          older versions only read bit0)
 * [2..33]  X25519 public key of the identity used for this mode
 * [34..41] one-time token (64 bits)
 * [42..73] Ed25519 key of this identity's .onion address
 * ```
 * No IP address is ever included in the invite.
 */
data class Invite(
    val mode: ConnectionMode,
    val publicKey: ByteArray,
    val token: ByteArray,
    val onionKey: ByteArray,
    /** The inviter's Kumo supports the hybrid post-quantum handshake: used from the first connection. */
    val postQuantum: Boolean = true,
) {
    init {
        require(publicKey.size == KEY_LEN) { "Chiave non valida" }
        require(token.size == TOKEN_LEN) { "Token non valido" }
        require(onionKey.size == KEY_LEN) { "Indirizzo onion non valido" }
    }

    fun encode(): String {
        val flags = ((if (mode == ConnectionMode.HIDDEN) 1 else 0) or (if (postQuantum) 2 else 0)).toByte()
        val bytes = byteArrayOf(VERSION, flags) + publicKey + token + onionKey
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    /**
     * Invite text (kumo://i/<invite>), to put in the QR code or in a message to copy and paste into
     * Kumo. No website or server: [parse] finds it inside any text.
     * It contains only characters of the standard SMS alphabet (GSM-7).
     */
    fun toText(): String = SCHEME_PREFIX + encode()

    /**
     * https link to send via SMS / other apps (SMS apps only make web links clickable).
     * With Kumo installed the app opens directly (Android App Links); otherwise the website page
     * explains what to do. The invite is after "#": that part is NEVER sent to the server, so
     * the website sees nothing.
     */
    fun toLink(): String = "$SITE_URL/i#" + encode()

    override fun equals(other: Any?) =
        other is Invite && other.mode == mode && other.publicKey.contentEquals(publicKey) &&
            other.token.contentEquals(token)

    override fun hashCode() = publicKey.contentHashCode()

    companion object {
        const val SCHEME_PREFIX = "kumo://i/"

        /**
         * Kumo's website, put in the invite for people who don't have the app yet (from there they
         * go to Google Play). Much shorter than the direct Play link: the invite SMS stays at 2 parts.
         */
        const val SITE_URL = "https://kumo-messenger.netlify.app"
        private const val VERSION: Byte = 2
        private const val KEY_LEN = 32
        const val TOKEN_LEN = 8
        private const val SIZE = 2 + KEY_LEN + TOKEN_LEN + KEY_LEN
        /**
         * Recognizes "kumo://i/<invite>" and, for invites already sent under the old name, also
         * "tuio://i/…" and "https://…/i#<invite>" links (authenticity does not depend on the format
         * but on the safety code).
         */
        private val LINK_REGEX = Regex("""(?:kumo://i/|tuio://i/|https://[A-Za-z0-9.-]+/i(?:\.html)?/?#)([A-Za-z0-9_-]{90,})""")

        /** Finds and decodes an invite inside any text (SMS, QR, pasted text). */
        fun parse(text: String): Invite? = runCatching {
            val payload = LINK_REGEX.find(text)?.groupValues?.get(1) ?: return null
            val b = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (b.size != SIZE || b[0] != VERSION) return null
            Invite(
                mode = if ((b[1].toInt() and 1) == 1) ConnectionMode.HIDDEN else ConnectionMode.FAST,
                publicKey = b.copyOfRange(2, 2 + KEY_LEN),
                token = b.copyOfRange(2 + KEY_LEN, 2 + KEY_LEN + TOKEN_LEN),
                onionKey = b.copyOfRange(2 + KEY_LEN + TOKEN_LEN, SIZE),
                postQuantum = (b[1].toInt() and 2) == 2,
            )
        }.getOrNull()
    }
}
