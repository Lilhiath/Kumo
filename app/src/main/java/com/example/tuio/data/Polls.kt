package com.example.tuio.data

/**
 * Received disappearing message: it vanishes [expireMs] after I have SEEN it (the countdown is
 * started by [TuIoRepository.startReadTimers]; out-of-range values are ignored).
 */
internal fun android.content.ContentValues.putExpiry(expireMs: Long?) {
    val ms = expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS } ?: return
    put("expire_ms", ms)
}

/**
 * Several disappearing photos/videos sent together: a shared id (a UUID) that groups them and
 * starts a single timer. Applies only to a valid disappearing message; an invalid id is ignored.
 */
internal fun android.content.ContentValues.putTimedGroup(expireMs: Long?, group: String?) {
    if (expireMs?.takeIf { it in MIN_DISAPPEAR_MS..MAX_DISAPPEAR_MS } == null) return
    put("timed_group", validTimedGroup(group) ?: return)
}

/** Acceptable timed-group id (UUID), otherwise null. */
internal fun validTimedGroup(group: String?): String? = group?.takeIf { Sanitize.isValidId(it) }

/**
 * Polls in groups. A poll is a normal text message (so it is signed by its author like every
 * group message: nobody can alter the question or options), with an invisible marker at the
 * start. Older versions of Kumo show it as readable text:
 *
 *   📊 Question
 *   • option 1
 *   • option 2
 *
 * Votes travel separately (POLL_VOTE), from each member directly to the others.
 */
object Polls {
    /** Invisible marker (U+2063 U+2063) = single choice; (U+2063 U+2064) = multiple choice. */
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

    /**
     * Readable text of the poll (previews, search, forwards). Shared locations too (see
     * [Locations.plain]): every call site that shows a message as text gets them right.
     */
    fun plain(body: String): String =
        parse(body)?.let { p -> p.question + p.options.joinToString("") { "\n• $it" } } ?: Locations.plain(body)

    /** Valid choices for this poll: existing indices, only one if it is not multiple choice. */
    fun validChoices(poll: Poll, choices: Collection<Int>): List<Int> {
        val valid = choices.filter { it in poll.options.indices }.distinct()
        return if (poll.multi) valid.sorted() else valid.take(1)
    }

    /** A single line, without newlines or invisible control characters. */
    private fun clean(s: String, max: Int): String =
        s.replace('\n', ' ').replace('\r', ' ').filter { !it.isISOControl() && it != '⁣' && it != '⁤' }.trim().take(max)
}
