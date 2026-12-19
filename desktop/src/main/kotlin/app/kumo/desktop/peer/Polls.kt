package app.kumo.desktop.peer

/**
 * Group polls, wire-compatible with the phones' com.example.tuio.data.Polls (that file also holds
 * Android-only helpers, so it is not shared verbatim). A poll is a normal signed group text with an
 * invisible marker at the start, so nobody but the author can change the question or the options:
 *
 *   U+2063 U+2063 📊 Question \n• option 1 \n• option 2      (single choice)
 *   U+2063 U+2064 📊 ...                                     (multiple choice)
 *
 * Votes travel separately (POLL_VOTE {g, id, o}), directly from each member to the others.
 */
object Polls {
    private const val MARK_SINGLE = "⁣⁣📊 "
    private const val MARK_MULTI = "⁣⁤📊 "
    private const val BULLET = "\n• "

    const val MAX_OPTIONS = 12
    const val MIN_OPTIONS = 2
    const val MAX_QUESTION = 300
    const val MAX_OPTION = 100

    data class Poll(val question: String, val options: List<String>, val multi: Boolean)

    /** Message text for a new poll (cleaned question and options). null = invalid. */
    fun encode(question: String, options: List<String>, multi: Boolean): String? {
        val q = clean(question, MAX_QUESTION)
        val opts = options.map { clean(it, MAX_OPTION) }.filter { it.isNotEmpty() }.distinct().take(MAX_OPTIONS)
        if (q.isEmpty() || opts.size < MIN_OPTIONS) return null
        return (if (multi) MARK_MULTI else MARK_SINGLE) + q + opts.joinToString("") { BULLET + it }
    }

    /** The poll contained in the text, or null if it is a normal message. */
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

    /** Valid choices for this poll: existing indices, only one if it is not multiple choice. */
    fun validChoices(poll: Poll, choices: Collection<Int>): List<Int> {
        val valid = choices.filter { it in poll.options.indices }.distinct()
        return if (poll.multi) valid.sorted() else valid.take(1)
    }

    /** A single line, without newlines or invisible control characters. */
    private fun clean(s: String, max: Int): String =
        s.replace('\n', ' ').replace('\r', ' ').filter { !it.isISOControl() && it != '⁣' && it != '⁤' }.trim().take(max)
}

/** A poll as shown in the chat: voters' names per option (mine apart), my choices, how many voted. */
class PollView(val poll: Polls.Poll, val voters: List<List<String>>, val mine: Set<Int>, val totalVoters: Int) {
    fun count(i: Int) = voters[i].size + if (i in mine) 1 else 0
}
