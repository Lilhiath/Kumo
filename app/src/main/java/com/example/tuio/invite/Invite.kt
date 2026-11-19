package com.example.tuio.invite

import android.util.Base64
import com.example.tuio.data.ConnectionMode

/**
 * Invito a chattare. Contiene SOLO dati pubblici: perciò può viaggiare su canali non sicuri
 * (SMS, altre app, QR). Ciò che va protetto è l'AUTENTICITÀ, garantita da QR di persona o dal
 * codice di sicurezza confrontato a voce.
 *
 * Formato binario (74 byte → 99 caratteri, sta in un solo SMS):
 * ```
 * [0]      versione
 * [1]      flag  (bit0 = modalità Invisibile)
 * [2..33]  chiave pubblica X25519 dell'identità usata per questa modalità
 * [34..41] token monouso (64 bit)
 * [42..73] chiave Ed25519 dell'indirizzo .onion di questa identità
 * ```
 * Nessun indirizzo IP viene mai inserito nell'invito.
 */
data class Invite(
    val mode: ConnectionMode,
    val publicKey: ByteArray,
    val token: ByteArray,
    val onionKey: ByteArray,
) {
    init {
        require(publicKey.size == KEY_LEN) { "Chiave non valida" }
        require(token.size == TOKEN_LEN) { "Token non valido" }
        require(onionKey.size == KEY_LEN) { "Indirizzo onion non valido" }
    }

    fun encode(): String {
        val flags: Byte = if (mode == ConnectionMode.HIDDEN) 1 else 0
        val bytes = byteArrayOf(VERSION, flags) + publicKey + token + onionKey
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    /**
     * Testo dell'invito (kumo://i/<invito>), da mettere nel QR o nel messaggio da copiare e
     * incollare in Kumo. Nessun sito o server: [parse] lo ritrova dentro qualsiasi testo.
     * Contiene solo caratteri dell'alfabeto SMS standard (GSM-7).
     */
    fun toText(): String = SCHEME_PREFIX + encode()

    /**
     * Link https da mandare via SMS / altre app (le app SMS rendono cliccabili solo i link web).
     * Con Kumo installata si apre direttamente l'app (Android App Links); altrimenti la pagina
     * del sito spiega cosa fare. L'invito sta dopo "#": quella parte NON viene mai inviata al
     * server, quindi il sito non vede nulla.
     */
    fun toLink(): String = "$SITE_URL/i#" + encode()

    override fun equals(other: Any?) =
        other is Invite && other.mode == mode && other.publicKey.contentEquals(publicKey) &&
            other.token.contentEquals(token)

    override fun hashCode() = publicKey.contentHashCode()

    companion object {
        const val SCHEME_PREFIX = "kumo://i/"

        /**
         * Sito di Kumo, inserito nell'invito per chi non ha ancora l'app (da lì si va su Google
         * Play). Molto più corto del link diretto a Play: l'SMS d'invito resta di 2 parti.
         */
        const val SITE_URL = "https://kumo-messenger.netlify.app"
        private const val VERSION: Byte = 2
        private const val KEY_LEN = 32
        const val TOKEN_LEN = 8
        private const val SIZE = 2 + KEY_LEN + TOKEN_LEN + KEY_LEN
        /**
         * Riconosce "kumo://i/<invito>" e, per gli inviti già inviati con il vecchio nome, anche
         * "tuio://i/…" e i link "https://…/i#<invito>" (l'autenticità non dipende dal formato ma
         * dal codice di sicurezza).
         */
        private val LINK_REGEX = Regex("""(?:kumo://i/|tuio://i/|https://[A-Za-z0-9.-]+/i(?:\.html)?/?#)([A-Za-z0-9_-]{90,})""")

        /** Trova e decodifica un invito dentro un testo qualsiasi (SMS, QR, testo incollato). */
        fun parse(text: String): Invite? = runCatching {
            val payload = LINK_REGEX.find(text)?.groupValues?.get(1) ?: return null
            val b = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (b.size != SIZE || b[0] != VERSION) return null
            Invite(
                mode = if ((b[1].toInt() and 1) == 1) ConnectionMode.HIDDEN else ConnectionMode.FAST,
                publicKey = b.copyOfRange(2, 2 + KEY_LEN),
                token = b.copyOfRange(2 + KEY_LEN, 2 + KEY_LEN + TOKEN_LEN),
                onionKey = b.copyOfRange(2 + KEY_LEN + TOKEN_LEN, SIZE),
            )
        }.getOrNull()
    }
}
