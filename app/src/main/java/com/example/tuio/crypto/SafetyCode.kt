package com.example.tuio.crypto

import java.security.MessageDigest

/**
 * One symbol of the safety code. [index] (0..63) also selects the name to read aloud, translated
 * into the app language (res/values-xx/strings_sas.xml, array "sas_names"): the emoji are the
 * same on every phone, only the names change with the language.
 */
data class SafetyEmoji(val emoji: String, val index: Int)

/**
 * Safety code (SAS - Short Authentication String).
 *
 * Derived from both public keys, sorted, so both users see the SAME code. If someone had swapped
 * a key during the invite (man-in-the-middle), the codes would differ. It is compared by voice:
 * an attacker cannot imitate a friend's voice.
 */
object SafetyCode {

    private const val SYMBOLS = 6

    fun compute(keyA: ByteArray, keyB: ByteArray): List<SafetyEmoji> {
        val (first, second) = if (compareKeys(keyA, keyB) <= 0) keyA to keyB else keyB to keyA
        val digest = MessageDigest.getInstance("SHA-256").run {
            // Protocol constant: do NOT change it (it would change every contact's code).
            update("TuIo-SAS-v1".toByteArray())
            update(first)
            update(second)
            digest()
        }
        // 6 symbols × 6 bits = 36 bits, taken from the first 5 bytes of the hash.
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

    /** Short fingerprint of a key, to display it in a readable way. */
    fun fingerprint(key: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(key).take(10)
            .joinToString("") { "%02X".format(it) }
            .chunked(4).joinToString(" ")

    /** The 64 emoji, in the same order as the names in "sas_names". NEVER change the order. */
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
