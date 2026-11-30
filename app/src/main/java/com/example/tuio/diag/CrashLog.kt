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
 * Kumo's error (crash) log, to help the developer fix crashes.
 *
 * NO personal data, ever: only the app version, Android version, phone make and model,
 * date/time (to the minute, UTC) and the code locations where the error happened (class and
 * method names, line numbers) are stored. Exception messages are NOT stored (they could contain
 * data), nor are messages, contacts, names, media, keys, addresses or identifiers.
 *
 * - On the phone: each error is encrypted in Kumo's vault ([KeyVault], key in the security chip),
 *   at most [MAX_ENTRIES]. It is not included in the backup.
 * - Sending (only if the user chooses to): the text is shown in full, then encrypted with the
 *   developer's PUBLIC key (HPKE X25519 + AES-256-GCM): only the holder of the private key (the
 *   developer, outside the app) can read it. Anyone else sees only random bytes.
 */
object CrashLog {
    private const val PREFIX = "crash."
    const val MAX_ENTRIES = 20
    private const val MAX_FRAMES = 40
    private const val MAX_CAUSES = 3
    /** Address the user can send the log to (always encrypted): the same public contact as in the
     *  privacy policy and the store listing. */
    const val EMAIL = "kumo.app@protonmail.com"
    /** HPKE context: must match the developer's reading tool. */
    private val CONTEXT = "kumo-crashlog-v1".toByteArray()

    @Volatile private var vault: KeyVault? = null

    /** Call at startup: records uncaught errors, then lets Android handle them. */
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
        // Only the latest errors: the oldest are deleted.
        v.names(PREFIX).sortedBy { it.removePrefix(PREFIX).toLongOrNull() ?: 0L }
            .dropLast(MAX_ENTRIES).forEach(v::remove)
    }

    /** How many errors are recorded. */
    fun count(vault: KeyVault): Int = vault.names(PREFIX).size

    /** Time of the last error the user has already been asked about (outside [PREFIX]). */
    private const val PROMPTED = "crashmeta.prompted"

    /**
     * New errors the user has not been asked about yet (on the launch after an error Kumo asks
     * only once; nothing is sent without the user's yes).
     */
    fun unprompted(vault: KeyVault): Int {
        val seen = runCatching { vault.get(PROMPTED)?.toString(Charsets.UTF_8)?.toLongOrNull() }.getOrNull() ?: 0L
        return vault.names(PREFIX).count { (it.removePrefix(PREFIX).toLongOrNull() ?: 0L) > seen }
    }

    /** The user has answered (Send or Cancel): don't ask again for these errors. */
    fun markPrompted(vault: KeyVault) {
        val last = vault.names(PREFIX).maxOfOrNull { it.removePrefix(PREFIX).toLongOrNull() ?: 0L } ?: return
        vault.put(PROMPTED, last.toString().toByteArray())
    }

    /** Full text that would be sent (what the user sees before sending). */
    fun fullText(vault: KeyVault): String =
        vault.names(PREFIX).sortedBy { it.removePrefix(PREFIX).toLongOrNull() ?: 0L }
            .mapNotNull { runCatching { vault.get(it)?.toString(Charsets.UTF_8) }.getOrNull() }
            .joinToString("\n\n")

    fun clear(vault: KeyVault) {
        vault.names(PREFIX).forEach(vault::remove)
        vault.remove(PROMPTED)
    }

    /** Encrypts [text] for the developer (only the developer can decrypt it). */
    fun encryptForDeveloper(context: Context, text: String): ByteArray =
        encrypt(context.resources.openRawResource(R.raw.crashlog_public_keyset).bufferedReader().use { it.readText() }, text)

    internal fun encrypt(publicKeysetJson: String, text: String): ByteArray {
        HybridConfig.register()
        @Suppress("DEPRECATION") // reads public keys only: this is fine
        val public = TinkJsonProtoKeysetFormat.parseKeysetWithoutSecret(publicKeysetJson)
        return public.getPrimitive(RegistryConfiguration.get(), HybridEncrypt::class.java)
            .encrypt(text.toByteArray(Charsets.UTF_8), CONTEXT)
    }

    /**
     * Report of one error, WITHOUT exception messages or any other data: only the error type and
     * the code locations. Internal for tests.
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

    /** Only "technical" characters: nothing that could contain free text. */
    private fun safe(s: String?): String = s.orEmpty().filter { it.isLetterOrDigit() || it in " _-." }.take(40)

    /** Thread name only if it is a technical name (e.g. "main", "DefaultDispatcher-worker-3"). */
    internal fun safeThread(name: String): String =
        if (name.length <= 40 && name.all { it.isLetterOrDigit() || it in "_-. " }) name.replace(Regex("\\d+"), "#") else "other"
}
