package com.example.tuio.crypto

import java.security.MessageDigest

/**
 * Un simbolo del codice di sicurezza. [index] (0..63) seleziona anche il nome da leggere a voce,
 * tradotto nella lingua dell'app (res/values-xx/strings_sas.xml, array "sas_names"): le emoji
 * sono uguali su tutti i telefoni, i nomi cambiano solo con la lingua.
 */
data class SafetyEmoji(val emoji: String, val index: Int)

/**
 * Codice di sicurezza (SAS - Short Authentication String).
 *
 * Deriva da entrambe le chiavi pubbliche, ordinate, quindi i due utenti vedono lo STESSO codice.
 * Se qualcuno avesse sostituito una chiave durante l'invito (man-in-the-middle), i codici
 * sarebbero diversi. Si confronta a voce: un attaccante non può imitare la voce dell'amico.
 */
object SafetyCode {

    private const val SYMBOLS = 6

    fun compute(keyA: ByteArray, keyB: ByteArray): List<SafetyEmoji> {
        val (first, second) = if (compareKeys(keyA, keyB) <= 0) keyA to keyB else keyB to keyA
        val digest = MessageDigest.getInstance("SHA-256").run {
            // Costante di protocollo: NON cambiarla (cambierebbe i codici di tutti i contatti).
            update("TuIo-SAS-v1".toByteArray())
            update(first)
            update(second)
            digest()
        }
        // 6 simboli × 6 bit = 36 bit, presi dai primi 5 byte dell'hash.
        var bits = 0L
        for (i in 0 until 5) bits = (bits shl 8) or (digest[i].toLong() and 0xFF)
        return (0 until SYMBOLS).map { i ->
            val index = ((bits shr (34 - i * 6)) and 0x3F).toInt()
            SafetyEmoji(EMOJI[index], index)
        }
    }

    private fun compareKeys(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /** Impronta breve di una chiave, per mostrarla in modo leggibile. */
    fun fingerprint(key: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(key).take(10)
            .joinToString("") { "%02X".format(it) }
            .chunked(4).joinToString(" ")

    /** Le 64 emoji, nello stesso ordine dei nomi in "sas_names". L'ordine NON va mai cambiato. */
    private val EMOJI = listOf(
        "🐶", "🐱", "🦁", "🐴", "🦄", "🐷", "🐘", "🐰",
        "🐼", "🐓", "🐧", "🐢", "🐟", "🐙", "🦋", "🌷",
        "🌳", "🌵", "🍄", "🌏", "🌙", "☁️", "🔥", "🍌",
        "🍎", "🍓", "🌽", "🍕", "🎂", "❤️", "😀", "🤖",
        "🎩", "👓", "🎲", "🎅", "👍", "☂️", "⌛", "⏰",
        "🎁", "💡", "📕", "✏️", "📎", "✂️", "🔒", "🔑",
        "🔨", "☎️", "🏁", "🚂", "🚲", "✈️", "🚀", "🏆",
        "⚽", "🎸", "🎺", "🔔", "⚓", "🎧", "📁", "📌",
    ).also { check(it.size == 64) }
}
