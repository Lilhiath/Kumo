package com.example.tuio.diag

import android.content.Context
import android.os.Build
import com.example.tuio.BuildConfig
import com.example.tuio.R
import com.example.tuio.crypto.KeyVault
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkJsonProtoKeysetFormat
import com.google.crypto.tink.hybrid.HybridConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Registro degli errori (crash) di Kumo, per aiutare lo sviluppatore a correggerli.
 *
 * NESSUN dato personale, mai: si salvano solo versione dell'app, versione di Android, marca e
 * modello del telefono, data/ora (al minuto, UTC) e i punti del codice in cui l'errore è avvenuto
 * (nomi di classi e metodi, numeri di riga). I testi delle eccezioni NON si salvano (potrebbero
 * contenere dati), né messaggi, contatti, nomi, media, chiavi, indirizzi o identificativi.
 *
 * - Sul telefono: ogni errore è cifrato nella cassaforte di Kumo ([KeyVault], chiave nel chip di
 *   sicurezza), al massimo [MAX_ENTRIES]. Non entra nel backup.
 * - Invio (solo se l'utente lo sceglie): il testo viene mostrato per intero, poi cifrato con la
 *   chiave PUBBLICA dello sviluppatore (HPKE X25519 + AES-256-GCM): solo chi ha la chiave privata
 *   (lo sviluppatore, fuori dall'app) può leggerlo. Chiunque altro vede solo byte casuali.
 */
object CrashLog {
    private const val PREFIX = "crash."
    const val MAX_ENTRIES = 20
    private const val MAX_FRAMES = 40
    private const val MAX_CAUSES = 3
    /** Indirizzo a cui l'utente può inviare il registro (sempre cifrato): lo stesso contatto pubblico
     *  della privacy policy e della scheda dello store. */
    const val EMAIL = "kumo.app@protonmail.com"
    /** Contesto dell'HPKE: deve coincidere con lo strumento di lettura dello sviluppatore. */
    private val CONTEXT = "kumo-crashlog-v1".toByteArray()

    @Volatile private var vault: KeyVault? = null

    /** Da chiamare all'avvio: registra gli errori non gestiti, poi lascia fare ad Android. */
    fun install(vault: KeyVault) {
        this.vault = vault
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun record(thread: Thread, error: Throwable) {
        val v = vault ?: return
        val now = System.currentTimeMillis()
        v.put("$PREFIX$now", report(thread.name, error, now).toByteArray(), now = true)
        // Solo gli ultimi errori: i più vecchi si cancellano.
        v.names(PREFIX).sortedBy { it.removePrefix(PREFIX).toLongOrNull() ?: 0L }
            .dropLast(MAX_ENTRIES).forEach(v::remove)
    }

    /** Quanti errori sono registrati. */
    fun count(vault: KeyVault): Int = vault.names(PREFIX).size

    /** Ora dell'ultimo errore per cui si è già chiesto all'utente se inviare (fuori da [PREFIX]). */
    private const val PROMPTED = "crashmeta.prompted"

    /**
     * Errori nuovi, per cui non si è ancora chiesto all'utente se inviare il registro (all'avvio
     * dopo un errore Kumo lo chiede una volta sola; nulla parte senza il suo sì).
     */
    fun unprompted(vault: KeyVault): Int {
        val seen = runCatching { vault.get(PROMPTED)?.toString(Charsets.UTF_8)?.toLongOrNull() }.getOrNull() ?: 0L
        return vault.names(PREFIX).count { (it.removePrefix(PREFIX).toLongOrNull() ?: 0L) > seen }
    }

    /** L'utente ha risposto (Invia o Annulla): per questi errori non si chiede più. */
    fun markPrompted(vault: KeyVault) {
        val last = vault.names(PREFIX).maxOfOrNull { it.removePrefix(PREFIX).toLongOrNull() ?: 0L } ?: return
        vault.put(PROMPTED, last.toString().toByteArray())
    }

    /** Testo completo che verrebbe inviato (quello che l'utente vede prima di inviare). */
    fun fullText(vault: KeyVault): String =
        vault.names(PREFIX).sortedBy { it.removePrefix(PREFIX).toLongOrNull() ?: 0L }
            .mapNotNull { runCatching { vault.get(it)?.toString(Charsets.UTF_8) }.getOrNull() }
            .joinToString("\n\n")

    fun clear(vault: KeyVault) {
        vault.names(PREFIX).forEach(vault::remove)
        vault.remove(PROMPTED)
    }

    /** Cifra [text] per lo sviluppatore (solo lui può decifrarlo). */
    fun encryptForDeveloper(context: Context, text: String): ByteArray =
        encrypt(context.resources.openRawResource(R.raw.crashlog_public_keyset).bufferedReader().use { it.readText() }, text)

    internal fun encrypt(publicKeysetJson: String, text: String): ByteArray {
        HybridConfig.register()
        @Suppress("DEPRECATION") // legge solo chiavi pubbliche: va bene così
        val public = TinkJsonProtoKeysetFormat.parseKeysetWithoutSecret(publicKeysetJson)
        return public.getPrimitive(RegistryConfiguration.get(), HybridEncrypt::class.java)
            .encrypt(text.toByteArray(Charsets.UTF_8), CONTEXT)
    }

    /**
     * Rapporto di un errore, SENZA testi delle eccezioni né altri dati: solo tipo di errore e
     * punti del codice. Pubblico per i test.
     */
    internal fun report(threadName: String, error: Throwable, time: Long): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        appendLine("Kumo ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | ${safe(Build.MANUFACTURER)} ${safe(Build.MODEL)}")
        appendLine("${fmt.format(Date(time))} UTC | thread: ${safeThread(threadName)}")
        var t: Throwable? = error
        var depth = 0
        while (t != null && depth <= MAX_CAUSES) {
            appendLine((if (depth == 0) "" else "Caused by: ") + t.javaClass.name)
            t.stackTrace.take(MAX_FRAMES).forEach { f ->
                appendLine("  at ${f.className}.${f.methodName}(${f.fileName ?: "?"}:${f.lineNumber})")
            }
            if (t.stackTrace.size > MAX_FRAMES) appendLine("  ... ${t.stackTrace.size - MAX_FRAMES} more")
            t = t.cause?.takeIf { it !== t }
            depth++
        }
    }.trimEnd()

    /** Solo caratteri "tecnici": niente che possa contenere testo libero. */
    private fun safe(s: String?): String = s.orEmpty().filter { it.isLetterOrDigit() || it in " _-." }.take(40)

    /** Nome del thread solo se è un nome tecnico (es. "main", "DefaultDispatcher-worker-3"). */
    internal fun safeThread(name: String): String =
        if (name.length <= 40 && name.all { it.isLetterOrDigit() || it in "_-. " }) name.replace(Regex("\\d+"), "#") else "other"
}
