package com.example.tuio.data

/**
 * Mentions in groups, independent of names.
 *
 * The message doesn't carry the name (everyone calls people whatever they like) but a reference
 * to the member: "@[k:<group key in base64url>]". Each phone shows it as "@" + the name THAT
 * USER gave that person: if I write "@Pippo hi", the member who named himself Giuseppe sees
 * "@Giuseppe hi", and whoever saved him as Peppe sees "@Peppe hi".
 */
object Mentions {
    private val TOKEN = Regex("@\\[k:([A-Za-z0-9_-]{43})]")

    /** A member's reference (32-byte group key → 43 base64url characters). */
    fun id(key: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    /** Does the text mention the member with this reference? */
    fun mentions(text: String, id: String): Boolean = text.contains("@[k:$id]")

    /**
     * Before sending: every "@Name" (at the start of a word) matching a member becomes their
     * reference. [names] = (name as I see it, reference); longer names take precedence
     * ("@Anna Maria" doesn't become "@Anna" + " Maria").
     */
    fun tokenize(text: String, names: List<Pair<String, String>>): String {
        if ('@' !in text || names.isEmpty()) return text
        val sorted = names.filter { it.first.isNotBlank() }.distinctBy { it.first.lowercase() }.sortedByDescending { it.first.length }
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '@' && (i == 0 || text[i - 1].isWhitespace())) {
                val match = sorted.firstOrNull { (name, _) ->
                    val end = i + 1 + name.length
                    text.regionMatches(i + 1, name, 0, name.length, ignoreCase = true) &&
                        (end == text.length || !text[end].isLetterOrDigit())
                }
                if (match != null) {
                    out.append("@[k:").append(match.second).append(']')
                    i += 1 + match.first.length
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** Text to display and, for each mention, where it is (start, end) and who it is. */
    class Rendered(val text: String, val spans: List<Triple<Int, Int, String>>)

    /** References → "@" + the name I chose for that member ([nameOf] null = unknown member). */
    fun render(text: String, nameOf: (String) -> String?): Rendered {
        if ("@[k:" !in text) return Rendered(text, emptyList())
        val out = StringBuilder()
        val spans = mutableListOf<Triple<Int, Int, String>>()
        var last = 0
        for (m in TOKEN.findAll(text)) {
            out.append(text, last, m.range.first)
            val id = m.groupValues[1]
            val start = out.length
            out.append('@').append(nameOf(id) ?: "?")
            spans += Triple(start, out.length, id)
            last = m.range.last + 1
        }
        out.append(text, last, text.length)
        return Rendered(out.toString(), spans)
    }

    /** Text only (previews, quotes, forwards outside the group). */
    fun plain(text: String, nameOf: (String) -> String?): String = render(text, nameOf).text
}
