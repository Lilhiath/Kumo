package com.example.tuio.data

import android.webkit.MimeTypeMap
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Validazione di TUTTO ciò che arriva da un altro telefono. Anche un contatto autenticato può
 * essere malevolo o compromesso: nessun dato remoto viene usato senza passare da qui.
 */
object Sanitize {

    private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val IPV6_REGEX = Regex("""^[0-9a-fA-F:.]{2,45}$""")

    /** Id di messaggio: solo UUID canonici (evita path traversal e iniezioni nei nomi file). */
    fun isValidId(id: String): Boolean = UUID_REGEX.matches(id)

    /**
     * Testo da mostrare (nomi): rimuove caratteri di controllo e di formattazione invisibili,
     * compresi gli override di direzione (U+202E…) usati per camuffare nomi e estensioni.
     */
    fun displayText(text: String, max: Int): String =
        text.replace(Regex("\\s+"), " ") // prima: a capo/tab diventano spazi
            .filterNot { Character.getType(it).let { t -> t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt() } }
            .trim()
            .take(max)

    /** Nome file sicuro: niente separatori di percorso, niente "." iniziali, lunghezza limitata. */
    fun fileName(name: String): String =
        displayText(name, 120)
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trimStart('.')
            .ifBlank { "file" }

    /** Tipo MIME dedotto LOCALMENTE dall'estensione: quello dichiarato dal mittente non è affidabile. */
    fun mimeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        // I formati audio dei vocali sono fissati qui: non dipendono dalla tabella del telefono.
        AUDIO_TYPES[ext]?.let { return it }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private val AUDIO_TYPES = mapOf("m4a" to "audio/mp4", "aac" to "audio/aac", "ogg" to "audio/ogg", "opus" to "audio/ogg")

    /**
     * Indirizzo diretto annunciato da un contatto Veloce. Accetta solo IP letterali (mai nomi
     * host: risolverli farebbe una richiesta DNS fuori da Tor) e porte non privilegiate, e rifiuta
     * indirizzi di loopback, multicast o non specificati.
     */
    fun directEndpoint(endpoint: String): String? = runCatching {
        if (endpoint.length > 60) return null
        val sep = endpoint.lastIndexOf(':')
        if (sep <= 0) return null
        val hostPart = endpoint.substring(0, sep)
        val port = endpoint.substring(sep + 1).toInt()
        if (port !in 1024..65535) return null
        val literal = if (hostPart.startsWith("[") && hostPart.endsWith("]")) {
            hostPart.substring(1, hostPart.length - 1).takeIf { IPV6_REGEX.matches(it) && it.contains(':') }
        } else {
            hostPart.takeIf { h -> IPV4_REGEX.matchEntire(h)?.groupValues?.drop(1)?.all { it.toInt() in 0..255 } == true }
        } ?: return null
        val addr = InetAddress.getByName(literal) // IP letterale: nessuna risoluzione DNS
        if (addr !is Inet4Address && addr !is Inet6Address) return null
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) return null
        endpoint
    }.getOrNull()
}
