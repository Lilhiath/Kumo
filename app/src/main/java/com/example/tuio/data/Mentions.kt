package com.example.tuio.data

/**
 * Menzioni nei gruppi, indipendenti dai nomi.
 *
 * Nel messaggio non viaggia il nome (ognuno chiama le persone come vuole) ma un riferimento al
 * membro: \"@[k:<chiave di gruppo in base64url>]\". Ogni telefono lo mostra come \"@\" + il nome che
 * QUELL'UTENTE ha dato a quella persona: se scrivo \"@Pippo ciao\", chi si è chiamato Giuseppe vede
 * \"@Giuseppe ciao\", e chi lo ha salvato come Peppe vede \"@Peppe ciao\".
 */
object Mentions {
    private val TOKEN = Regex("@\\[k:([A-Za-z0-9_-]{43})]")

    /** Riferimento di un membro (chiave di gruppo di 32 byte → 43 caratteri base64url). */
    fun id(key: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    /** Il testo menziona il membro con questo riferimento? */
    fun mentions(text: String, id: String): Boolean = text.contains("@[k:$id]")

    /**
     * Prima di inviare: ogni \"@Nome\" (a inizio parola) che corrisponde a un membro diventa il suo
     * riferimento. [names] = (nome come lo vedo io, riferimento); i nomi più lunghi hanno la
     * precedenza (\"@Anna Maria\" non diventa \"@Anna\" + \" Maria\").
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

    /** Testo da mostrare e, per ogni menzione, dove si trova (inizio, fine) e chi è. */
    class Rendered(val text: String, val spans: List<Triple<Int, Int, String>>)

    /** Riferimenti → \"@\" + nome scelto da me per quel membro ([nameOf] null = membro sconosciuto). */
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

    /** Solo il testo (anteprime, citazioni, inoltri fuori dal gruppo). */
    fun plain(text: String, nameOf: (String) -> String?): String = render(text, nameOf).text
}
