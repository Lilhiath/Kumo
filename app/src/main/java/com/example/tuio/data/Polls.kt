package com.example.tuio.data

/**
 * Messaggio a tempo ricevuto: sparisce [expireMs] dopo che l'ho VISTO (il conto alla rovescia lo
 * fa partire [TuIoRepository.startReadTimers]; valori fuori dai limiti ignorati).
 */
internal fun android.content.ContentValues.putExpiry(expireMs: Long?) {
    val ms = expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS } ?: return
    put("expire_ms", ms)
}

/**
 * Più foto/video a tempo inviati insieme: id comune (un UUID) che li raggruppa e fa partire un
 * solo timer. Vale solo per un messaggio a tempo valido; un id non valido viene ignorato.
 */
internal fun android.content.ContentValues.putTimedGroup(expireMs: Long?, group: String?) {
    if (expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS } == null) return
    put("timed_group", validTimedGroup(group) ?: return)
}

/** Id di gruppo a tempo accettabile (UUID), altrimenti null. */
internal fun validTimedGroup(group: String?): String? = group?.takeIf { Sanitize.isValidId(it) }

/**
 * Sondaggi nei gruppi. Il sondaggio è un normale messaggio di testo (quindi firmato dall'autore
 * come tutti i messaggi del gruppo: nessuno può alterarne domanda o opzioni), con un segno
 * invisibile all'inizio. Le versioni precedenti di Kumo lo mostrano come testo leggibile:
 *
 *   📊 Domanda
 *   • opzione 1
 *   • opzione 2
 *
 * I voti viaggiano a parte (POLL_VOTE), da ogni membro direttamente agli altri.
 */
object Polls {
    /** Segno invisibile (U+2063 U+2063) = una sola scelta; (U+2063 U+2064) = più scelte. */
    private const val MARK_SINGLE = "⁣⁣📊 "
    private const val MARK_MULTI = "⁣⁤📊 "
    private const val BULLET = "\n• "

    const val MAX_OPTIONS = 12
    const val MIN_OPTIONS = 2
    const val MAX_QUESTION = 300
    const val MAX_OPTION = 100

    data class Poll(val question: String, val options: List<String>, val multi: Boolean)

    /** Testo del messaggio per un nuovo sondaggio (domanda e opzioni ripulite). null = non valido. */
    fun encode(question: String, options: List<String>, multi: Boolean): String? {
        val q = clean(question, MAX_QUESTION)
        val opts = options.map { clean(it, MAX_OPTION) }.filter { it.isNotEmpty() }.distinct().take(MAX_OPTIONS)
        if (q.isEmpty() || opts.size < MIN_OPTIONS) return null
        return (if (multi) MARK_MULTI else MARK_SINGLE) + q + opts.joinToString("") { BULLET + it }
    }

    /** Il sondaggio contenuto nel testo, oppure null se è un messaggio normale. */
    fun parse(body: String): Poll? {
        val multi = when {
            body.startsWith(MARK_SINGLE) -> false
            body.startsWith(MARK_MULTI) -> true
            else -> return null
        }
        val parts = body.removePrefix(if (multi) MARK_MULTI else MARK_SINGLE).split(BULLET)
        val question = parts.first()
        val options = parts.drop(1)
        if (question.isBlank() || options.size !in MIN_OPTIONS..MAX_OPTIONS) return null
        return Poll(question, options, multi)
    }

    /** Testo leggibile del sondaggio (anteprime, ricerca, inoltri). */
    fun plain(body: String): String = parse(body)?.let { p -> p.question + p.options.joinToString("") { "\n• $it" } } ?: body

    /** Scelte valide per questo sondaggio: indici esistenti, una sola se non è a scelta multipla. */
    fun validChoices(poll: Poll, choices: Collection<Int>): List<Int> {
        val valid = choices.filter { it in poll.options.indices }.distinct()
        return if (poll.multi) valid.sorted() else valid.take(1)
    }

    /** Una riga, senza a capo né caratteri invisibili di controllo. */
    private fun clean(s: String, max: Int): String =
        s.replace('\n', ' ').replace('\r', ' ').filter { !it.isISOControl() && it != '⁣' && it != '⁤' }.trim().take(max)
}
