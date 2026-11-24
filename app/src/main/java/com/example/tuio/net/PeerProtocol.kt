package com.example.tuio.net

import android.util.Base64
import com.example.tuio.data.Sanitize
import org.json.JSONArray
import org.json.JSONObject

/**
 * Protocollo applicativo, trasmesso SOLO dentro il canale Noise (cifrato e autenticato).
 * Ogni frame: 1 byte di tipo + contenuto.
 */
object PeerProtocol {
    const val TEXT: Byte = 1        // JSON {id, body}
    const val ACK: Byte = 2         // JSON {id}
    const val FILE_HEADER: Byte = 3 // JSON {id, name, mime, size, sha}
    const val FILE_CHUNK: Byte = 4  // byte grezzi
    const val FILE_END: Byte = 5    // vuoto
    const val BYE: Byte = 6         // vuoto: chiusura ordinata
    const val READ: Byte = 7        // JSON {ids: [...]}: conferme di lettura
    const val FILE_OFFER: Byte = 8  // JSON {id, name, mime, size, sha}: annuncio, SENZA contenuto
    const val FILE_REQUEST: Byte = 9 // JSON {id}: "mandami questo file" (download automatico o "Scarica")
    const val REACTION: Byte = 10   // JSON {id, e}: reazione a un messaggio (e = "" la toglie).
                                    // Le versioni precedenti ignorano i tipi sconosciuti.
    const val EDIT: Byte = 11       // JSON {id, body}: il mittente ha modificato un suo messaggio di testo

    // ---------------------------------------------------------------- Gruppi
    // I messaggi di un gruppo usano i tipi normali (TEXT, FILE_OFFER, ACK, REACTION, EDIT,
    // FILE_REQUEST, FILE_HEADER) con in più il campo "g" = id del gruppo (32 byte, base64).
    // Tutto il traffico del gruppo usa l'identità Invisibile (solo Tor).
    const val GROUP_INVITE: Byte = 12  // JSON {g, n, c}: un admin mi invita (canale 1:1)
    const val GROUP_JOIN: Byte = 13    // JSON {g, k, o, n}: accetto, ecco la mia identità Invisibile (1:1)
    const val GROUP_DECLINE: Byte = 14 // JSON {g}: rifiuto l'invito (1:1)
    const val GROUP_ROSTER: Byte = 15  // JSON {g, e, n, m:[{k, o, n, a, t}]}: lista membri, solo da un admin
    const val GROUP_LEAVE: Byte = 16   // JSON {g}: esco dal gruppo
    // Catena dei messaggi di gruppo: TEXT/FILE_OFFER con "g" portano anche l'autore "a", il contatore
    // "lc", l'ora "ts", i messaggi visti prima "p" e la firma "s" dell'autore. Così ogni membro può
    // ritrasmetterli agli altri (arrivano prima a tutti) senza poterli alterare.
    const val GROUP_HAVE: Byte = 17    // JSON {g, ids:[...]}: gli ultimi messaggi che ho (all'apertura del collegamento)
    const val GROUP_WANT: Byte = 18    // JSON {g, ids:[...]}: mi mancano questi (anelli mancanti della catena)
    const val GROUP_KEY: Byte = 19     // JSON {g, sk}: la mia chiave di firma, agli admin (gruppi creati prima)
    // Tra membri di un gruppo che non sono contatti: "aggiungiamoci ai contatti".
    const val PEER_REQUEST: Byte = 20  // JSON {n, gn}: il mio nome e il gruppo in cui ci siamo conosciuti
    const val PEER_ACCEPT: Byte = 21   // JSON {}: accetto
    // Diffusione ad albero / nodi: chi ha passato un messaggio dice all'autore chi l'ha ricevuto,
    // così l'autore non deve mandarlo di nuovo lui (rete di sicurezza solo per chi non risulta).
    const val GROUP_SEEN: Byte = 22    // JSON {g, id, k:[chiavi dei membri che l'hanno ricevuto]}
    // Conferme di lettura nel gruppo: un membro dice all'autore quali suoi messaggi ha letto (✓✓ blu
    // quando li hanno letti tutti). Solo se il membro ha attive le conferme di lettura.
    const val GROUP_READ: Byte = 23    // JSON {g, ids:[...]}

    // ---------------------------------------------------------------- Versione 1.5
    // TEXT e FILE_OFFER possono avere anche "x" (messaggio a tempo: millisecondi prima che sparisca
    // dai telefoni) e "v": 1 ("visualizza una volta"). Nei gruppi questi campi sono firmati.
    // Dalla 1.12 i messaggi a tempo sono per messaggio ("x"): CHAT_TIMER si riceve ancora dalle
    // versioni precedenti ma si ignora. FILE_OFFER può avere anche "cap" = didascalia (nei gruppi firmata).
    // Dalla 1.13 un FILE_OFFER a tempo può avere "tg" (UUID): foto/video inviati insieme, mostrati
    // raggruppati e con un solo timer (parte alla lettura del primo). Nei gruppi è firmato.
    const val CHAT_TIMER: Byte = 24    // JSON {ms (0 = spenti), g?}: messaggi a tempo della chat (obsoleto)
    const val PIN: Byte = 25           // JSON {id ("" = tolto), g?}: messaggio fissato in cima alla chat
    const val POLL_VOTE: Byte = 26     // JSON {g, id, o:[indici]}: il mio voto a un sondaggio ([] = tolto)
    const val VIEW_ONCE_OPENED: Byte = 27 // JSON {id, g?}: ho aperto il tuo "visualizza una volta" (all'autore)
    // Nome e foto del gruppo, solo da un admin. Ognuno con la sua ora di modifica (vince la più
    // recente), indipendente dalla lista dei membri: due admin che cambiano cose diverse non si annullano.
    const val GROUP_INFO: Byte = 28    // JSON {g, n?, nt?, p? (JPEG base64, "" = tolta), pt?}

    // ---------------------------------------------------------------- Chiamate (1.9, sperimentali)
    // Solo 1:1, sullo stesso canale Noise dei messaggi (diretto o Tor). Una chiamata per volta.
    const val CALL_OFFER: Byte = 29    // JSON {id}: ti chiamo
    const val CALL_RINGING: Byte = 30  // JSON {id}: sta squillando
    const val CALL_ACCEPT: Byte = 31   // JSON {id}: rispondo
    const val CALL_END: Byte = 32      // JSON {id, r}: fine (r = hangup, declined, busy, timeout)
    const val CALL_AUDIO: Byte = 33    // binario: numero di sequenza (2 byte) + audio G.711 μ-law 8 kHz

    // Gruppi, consegna affidata ad altri membri: l'autore non riesce da tempo a raggiungere
    // qualcuno e chiede a chi ha già il messaggio di consegnarlo lui (appena lo trova online).
    // Le versioni precedenti lo ignorano.
    const val GROUP_DELEGATE: Byte = 34 // JSON {g, d:[{id, k:[chiavi dei membri da raggiungere]}]}

    // Foto profilo tra contatti (1:1). All'apertura del collegamento ognuno dice quale versione della
    // foto dell'altro ha ({h}); chi ne ha una più nuova la manda ({t, p}). p = JPEG base64, "" = tolta
    // o non condivisa. Le versioni precedenti lo ignorano.
    const val PROFILE: Byte = 35       // JSON {h} oppure {t, p}

    // Elimina per tutti (1.12): l'autore ritira un SUO messaggio ({id}, g? nei gruppi). Chi lo
    // riceve lo toglie e lascia l'avviso "messaggio eliminato". Le versioni precedenti lo ignorano.
    const val DELETE: Byte = 36        // JSON {id, g?}
    // Chat sicura dalla chat Veloce (1.12): il mio invito Invisibile monouso ({i} = Invite.encode()),
    // mandato solo dentro il canale Veloce già cifrato e autenticato. Le versioni precedenti lo ignorano.
    const val SECURE_INVITE: Byte = 37 // JSON {i}

    /** Lunghezza massima di una reazione (un'emoji, anche composta: famiglie, bandiere, toni). */
    const val MAX_REACTION_CHARS = 16

    const val CHUNK_SIZE = 48 * 1024

    fun frame(type: Byte, json: JSONObject) = byteArrayOf(type) + json.toString().toByteArray()
    fun frame(type: Byte, data: ByteArray = ByteArray(0)) = byteArrayOf(type) + data

    fun json(frame: ByteArray) = JSONObject(String(frame, 1, frame.size - 1))
    fun body(frame: ByteArray): ByteArray = frame.copyOfRange(1, frame.size)
}

/** Payload dell'handshake Noise: chi sono, il mio onion, l'eventuale token d'invito e gli indirizzi diretti. */
class HandshakePayload(
    val name: String,
    val onionKey: ByteArray?,
    val token: ByteArray?,
    val directEndpoints: List<String>?,
) {
    fun encode(): ByteArray = JSONObject().apply {
        put("v", 1)
        put("n", name.take(40))
        onionKey?.let { put("o", b64(it)) }
        token?.let { put("t", b64(it)) }
        directEndpoints?.let { put("d", JSONArray(it)) }
    }.toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray): HandshakePayload = runCatching {
            val j = JSONObject(String(bytes))
            HandshakePayload(
                name = Sanitize.displayText(j.optString("n"), 40),
                onionKey = j.optString("o").takeIf { it.isNotEmpty() }?.let(::unb64)?.takeIf { it.size == 32 },
                token = j.optString("t").takeIf { it.isNotEmpty() }?.let(::unb64)?.takeIf { it.size == 8 },
                // Solo IP letterali validi: mai nomi host (eviterebbe Tor con una richiesta DNS).
                directEndpoints = j.optJSONArray("d")?.let { arr ->
                    (0 until minOf(arr.length(), 6)).mapNotNull { Sanitize.directEndpoint(arr.getString(it)) }
                },
            )
        }.getOrDefault(HandshakePayload("", null, null, null))

        private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
        private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
    }
}
