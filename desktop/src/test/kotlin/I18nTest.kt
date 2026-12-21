import app.kumo.desktop.Lang
import app.kumo.desktop.StoredTexts
import app.kumo.desktop.Translations
import app.kumo.desktop.fill
import app.kumo.desktop.t
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Languages of the desktop app: every text marked with t("…") / tx("…") in the sources has a
 * translation in all five languages with the same placeholders, and the files hold no stale texts.
 */
class I18nTest {
    private val langs = Lang.available.map { it.first }.filter { it != "it" }

    @After fun reset() = Lang.set(null)

    /** The Italian keys used in the code, as the running app sees them (Kotlin escapes resolved). */
    private fun keysInSources(): Map<String, String> {
        val lit = Regex("""(?<![\w.])tx?\(\s*"((?:[^"\\]|\\.)*)"""")
        val out = LinkedHashMap<String, String>()
        File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            lit.findAll(f.readText()).forEach { m ->
                val raw = m.groupValues[1]
                // A string template inside t() can't be translated: use {0} and arguments.
                assertTrue("template inside t() in ${f.name}: $raw", !Regex("""(?<!\\)\$[{\w]""").containsMatchIn(raw))
                val key = raw.replace("\\n", "\n").replace("\\\"", "\"").replace("\\$", "$").replace("\\\\", "\\")
                val core = Translations.core(key)
                if (core.any { it.isLetter() }) out.putIfAbsent(core, f.name)
            }
        }
        return out
    }

    private fun placeholders(s: String) = Regex("""\{\d}""").findAll(s).map { it.value }.toSortedSet()

    @Test fun everyTextIsTranslatedInEveryLanguage() {
        val keys = keysInSources()
        assertTrue("too few texts found: ${keys.size}", keys.size > 500)
        val missing = ArrayList<String>()
        for ((key, file) in keys) for (lang in langs) {
            val v = Translations.of(lang)[key]
            if (v == null) missing += "$lang  [$file] $key"
            else if (placeholders(v) != placeholders(key)) missing += "$lang placeholders differ: $key -> $v"
            else if (v.isBlank()) missing += "$lang blank: $key"
        }
        assertTrue("missing translations (${missing.size}):\n" + missing.take(40).joinToString("\n"), missing.isEmpty())
    }

    @Test fun translationFilesAreCompleteAndHaveNoStaleTexts() {
        val keys = keysInSources().keys
        val seen = HashSet<String>()
        for (name in Translations.FILES) {
            val text = javaClass.getResourceAsStream("/i18n/$name.txt")?.use { String(it.readBytes(), Charsets.UTF_8) }
            requireNotNull(text) { "missing /i18n/$name.txt" }
            for ((key, values) in Translations.parse(text)) {
                assertTrue("$name: \"$key\" twice", seen.add(key))
                assertEquals("$name: \"$key\" languages", langs.toSet(), values.keys)
                assertTrue("$name: \"$key\" is not used in the code any more", key in keys)
            }
        }
    }

    @Test fun languageChoiceAppliesAtOnceAndKeepsEdges() {
        Lang.set("en")
        assertEquals("Settings", t("Impostazioni"))
        assertEquals("Option 3", t("Opzione {0}", 3))
        // Icon and spaces around a text are kept, only the words are translated.
        assertEquals("📷 Photo", "📷 " + t("Foto"))
        assertEquals("  Not saved", t("  Non salvato"))
        assertEquals(" · phone", t(" · telefono"))
        Lang.set("de")
        assertEquals("Einstellungen", t("Impostazioni"))
        Lang.set("it")
        assertEquals("Impostazioni", t("Impostazioni"))
        // Unknown text: shown as written.
        Lang.set("fr")
        assertEquals("Testo sconosciuto", t("Testo sconosciuto"))
        Lang.set("xx")
        assertEquals(null, Lang.choice)
    }

    @Test fun storedNoticesAreTranslatedWhenShown() {
        Lang.set("en")
        assertEquals("Anna joined the group", StoredTexts.show("Anna è entrato nel gruppo"))
        assertEquals("Bob changed the group name to \"Gita\"", StoredTexts.show("Bob ha cambiato il nome del gruppo in \"Gita\""))
        assertEquals("📞 Missed call", StoredTexts.show("📞 Chiamata persa"))
        assertEquals("📞 Call · 1:05", StoredTexts.show("📞 Chiamata · 1:05"))
        assertEquals(
            "You're now contacts (from the group \"Gita\"). Not verified: compare the safety code.",
            StoredTexts.show("Ora siete contatti (dal gruppo «Gita»). Non è verificato: confrontate il codice di sicurezza."),
        )
        // Notices written by the phone (its own language) and anything else stay as they are.
        assertEquals("Llamada perdida", StoredTexts.show("Llamada perdida"))
        Lang.set("it")
        assertEquals("Anna è entrato nel gruppo", StoredTexts.show("Anna è entrato nel gruppo"))
    }

    @Test fun storedNoticeTemplatesMatchWhatTheStoresWrite() {
        // The texts the stores write must be among the templates, or they would stay in Italian.
        val src = File("src/main/kotlin/app/kumo/desktop/peer/PeerStore.kt").readText() +
            File("src/main/kotlin/app/kumo/desktop/call/CallEngine.kt").readText()
        for (constant in listOf("NOTICE_VIEW_ONCE", "NOTICE_DELETED", "NOTICE_I_DELETED", "MISSED")) {
            val value = Regex("""const val $constant = "((?:[^"\\]|\\.)*)"""").find(src)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")
            requireNotNull(value) { constant }
            assertTrue("$constant not a template: $value", value in StoredTexts.TEMPLATES)
        }
    }

    @Test fun fillReplacesNumberedPlaceholders() {
        assertEquals("a 1 b 2 {5}", fill("a {0} b {1} {5}", arrayOf(1, 2)))
        assertEquals("{x}", fill("{x}", arrayOf(1)))
    }
}
