package app.kumo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.Locale

/**
 * Language of the desktop app: the same six as the phone. By default it follows the computer's
 * (English if that one isn't available); the user can choose another in Settings. The choice is
 * a plain file in the data folder (not a secret), read before the lock screen.
 */
object Lang {
    /** Available languages, each with its name in its own language (as the phone's AppLanguage). */
    val available = listOf(
        "en" to "English",
        "it" to "Italiano",
        "es" to "Español",
        "fr" to "Français",
        "de" to "Deutsch",
        "pt" to "Português",
    )
    private val codes = available.map { it.first }.toSet()

    private var file: File? = null

    /** The chosen language, null = the computer's. A Compose state: the UI follows a change at once. */
    var choice by mutableStateOf<String?>(null)
        private set

    /** The language in use. */
    val current: String get() = choice ?: system

    val locale: Locale get() = Locale.forLanguageTag(current)

    private val system: String = Locale.getDefault().language.takeIf { it in codes } ?: "en"

    /** The language used when none is chosen. */
    val systemTag: String get() = system

    fun init(dir: File) {
        file = File(dir, FILE)
        choice = runCatching { file?.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeIf { it in codes }
    }

    fun set(tag: String?) {
        val t = tag?.takeIf { it in codes }
        choice = t
        runCatching { file?.let { if (t == null) it.delete() else it.writeText(t) } }
    }

    fun displayName(tag: String?): String? = available.firstOrNull { it.first == tag }?.second

    private const val FILE = "language"
}

/**
 * The text [italian] in the current language (the Italian text is the key, gettext style); {0},
 * {1}… are replaced by [args]. A missing translation falls back to Italian.
 */
fun t(italian: String, vararg args: Any?): String {
    val lang = Lang.current
    val s = if (lang == "it") italian else Translations.translate(italian, Translations.of(lang))
    return if (args.isEmpty()) s else fill(s, args)
}

/** Marks a text for translation where it is stored as data (shown later with [t]). */
fun tx(italian: String): String = italian

/**
 * Notices this computer writes into its own database (group events, calls, deleted messages):
 * they are stored in Italian, as written, and translated when shown, so that a change of language
 * also applies to the old ones. Notices written by the phone arrive in the phone's language and are
 * left as they are. The templates here must match the texts in GroupStore, PeerStore and CallEngine.
 */
object StoredTexts {
    val TEMPLATES = listOf(
        tx("{0} è entrato nel gruppo"),
        tx("{0} è stato rimosso dal gruppo"),
        tx("{0} non fa più parte del gruppo"),
        tx("Ora sei amministratore del gruppo"),
        tx("{0} ora è amministratore"),
        tx("Sei entrato nel gruppo"),
        tx("Sei stato rimosso dal gruppo"),
        tx("{0} ha lasciato il gruppo"),
        tx("{0} ha cambiato il nome del gruppo in \"{1}\""),
        tx("{0} ha rimosso la foto del gruppo"),
        tx("{0} ha cambiato la foto del gruppo"),
        tx("Hai lasciato il gruppo"),
        tx("Hai creato il gruppo \"{0}\""),
        tx("Hai cambiato il nome del gruppo in \"{0}\""),
        tx("Hai rimosso la foto del gruppo"),
        tx("Hai cambiato la foto del gruppo"),
        tx("Ora siete contatti. Non è verificato: confrontate il codice di sicurezza."),
        tx("Ora siete contatti (dal gruppo «{0}»). Non è verificato: confrontate il codice di sicurezza."),
        tx("Contenuto \"visualizza una volta\": sul computer non si può aprire."),
        tx("Messaggio eliminato"),
        tx("Hai eliminato questo messaggio"),
        tx("📞 Chiamata persa"),
        tx("📞 Chiamata senza risposta"),
        tx("📞 Chiamata · {0}"),
    )

    private val PLACEHOLDER = Regex("\\{(\\d)}")

    /** Each template as a pattern; the placeholders' numbers say where each match goes. */
    private val patterns: List<Triple<String, Regex, List<Int>>> by lazy {
        TEMPLATES.map { k ->
            val order = PLACEHOLDER.findAll(k).map { it.groupValues[1].toInt() }.toList()
            Triple(k, Regex(k.split(PLACEHOLDER).joinToString("(.+?)") { Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL), order)
        }
    }

    /** [body] in the current language when it is one of [TEMPLATES], otherwise unchanged. */
    fun show(body: String): String {
        if (Lang.current == "it") return body
        for ((key, rx, order) in patterns) {
            val m = rx.matchEntire(body) ?: continue
            if (order.isEmpty()) return t(key)
            val args = arrayOfNulls<Any>(order.size)
            order.forEachIndexed { i, n -> if (n < args.size) args[n] = m.groupValues[i + 1] }
            return t(key, *args)
        }
        return body
    }
}

internal fun fill(s: String, args: Array<out Any?>): String {
    val out = StringBuilder(s.length + 16)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '{') {
            val end = s.indexOf('}', i)
            val n = if (end > i) s.substring(i + 1, end).toIntOrNull() else null
            if (n != null && n in args.indices) { out.append(args[n]); i = end + 1; continue }
        }
        out.append(c); i++
    }
    return out.toString()
}

/**
 * Translation files (resources in the i18n folder, see [FILES]), one block per text, blank line between blocks:
 * ```
 * Testo italiano
 * en English text
 * es Texto en español
 * ```
 * "\n" in a line is a line break. Lines starting with # are comments.
 */
internal object Translations {
    val FILES = listOf("common", "chats", "messages", "settings", "lock", "link", "guide", "calls", "media")

    private val byLang: Map<String, Map<String, String>> by lazy {
        val maps = HashMap<String, HashMap<String, String>>()
        for (name in FILES) {
            val text = Translations::class.java.getResourceAsStream("/i18n/$name.txt")?.use { String(it.readBytes(), Charsets.UTF_8) } ?: continue
            parse(text).forEach { (key, langs) -> langs.forEach { (lang, v) -> maps.getOrPut(lang) { HashMap() }[key] = v } }
        }
        maps
    }

    fun of(lang: String): Map<String, String> = byLang[lang].orEmpty()

    /**
     * Spaces and a leading icon (emoji or arrow followed by a space) around a text are layout, not
     * words: the files hold only the [core], and the edges are put back around its translation.
     */
    private val EDGES = Regex("^(\\s*(?:[\\p{So}\\p{Sk}\\u2190-\\u21FF\\u2300-\\u23FF\\uFE0F\\u200D\\uD800-\\uDFFF]+\\s+)?)(.*?)(\\s*)$", RegexOption.DOT_MATCHES_ALL)

    fun core(key: String): String = EDGES.matchEntire(key)?.groupValues?.get(2) ?: key

    fun translate(key: String, map: Map<String, String>): String {
        map[key]?.let { return it }
        val m = EDGES.matchEntire(key) ?: return key
        val (lead, core, trail) = m.destructured
        if (core == key) return key
        return map[core]?.let { lead + it + trail } ?: key
    }

    /** Blocks of a translation file: Italian key → (language → text). */
    fun parse(text: String): List<Pair<String, Map<String, String>>> {
        val out = ArrayList<Pair<String, Map<String, String>>>()
        for (block in text.replace("\r\n", "\n").split(Regex("\n\\s*\n"))) {
            val lines = block.lines().filter { it.isNotBlank() && !it.startsWith("#") }
            if (lines.isEmpty()) continue
            val key = unescape(lines[0])
            val langs = LinkedHashMap<String, String>()
            for (l in lines.drop(1)) {
                if (l.length < 4 || l[2] != ' ') continue
                langs[l.substring(0, 2)] = unescape(l.substring(3))
            }
            out += key to langs
        }
        return out
    }

    private fun unescape(s: String) = s.replace("\\n", "\n")
}
