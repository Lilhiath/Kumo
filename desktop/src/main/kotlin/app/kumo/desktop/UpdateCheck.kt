package app.kumo.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.kumo.desktop.net.TorHttp
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.json.JSONArray

/**
 * Looks for a newer Kumo for computers in the project's GitHub releases, ALWAYS through Tor
 * ([TorHttp]): GitHub sees a Tor exit asking for the public release list, nothing about this
 * computer, its account or its contacts. Nothing is downloaded or installed by Kumo: the dialog
 * points to the release page, where the files and their signed checksums are.
 *
 * Desktop files ship inside the phone's releases (Kumo-desktop-<version>-<platform>...), so the
 * newest desktop version is the highest one among the last few non-draft, non-prerelease releases.
 */
object UpdateCheck {
    const val RELEASES_API = "https://api.github.com/repos/Lilhiath/Kumo/releases?per_page=10"
    const val RELEASES_PAGE = "https://github.com/Lilhiath/Kumo/releases"

    /** A newer version and the page of the release that carries it. */
    data class Update(val version: String, val page: String)

    /** This build's version (null when run from the sources: never checked). */
    val current: String? = System.getProperty("jpackage.app-version")

    val prefs: UpdatePrefs by lazy { UpdatePrefs(AppDirs.data) }

    private val ASSET = Regex("""^Kumo-desktop-(\d+(?:\.\d+){1,3})-""")

    /** The newest desktop version in a GitHub release list, if newer than [current]. */
    internal fun newer(json: String, current: String): Update? {
        val releases = runCatching { JSONArray(json) }.getOrNull() ?: return null
        var best: Update? = null
        for (i in 0 until releases.length()) {
            val r = releases.optJSONObject(i) ?: continue
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val page = r.optString("html_url").takeIf { it.startsWith("$RELEASES_PAGE/") } ?: RELEASES_PAGE
            val assets = r.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val name = assets.optJSONObject(j)?.optString("name") ?: continue
                val v = ASSET.find(name)?.groupValues?.get(1) ?: continue
                if (best == null || compare(v, best.version) > 0) best = Update(v, page)
            }
        }
        return best?.takeIf { compare(it.version, current) > 0 }
    }

    /** Numeric comparison of dotted versions ("0.1.10" > "0.1.9"); missing parts count as 0. */
    internal fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    suspend fun fetch(http: TorHttp, current: String): Update? {
        val body = http.get(RELEASES_API, maxBytes = 2_000_000, accept = "application/vnd.github+json")
        return newer(body.toString(Charsets.UTF_8), current)
    }
}

/**
 * The user's choices about the check, a plain file in the data folder (nothing secret in it):
 * whether to check at all (on by default) and a version they chose to skip.
 */
class UpdatePrefs(dir: File) {
    private val file = File(dir, "update-check")

    private var on by mutableStateOf(true)

    /** Check at all (a Compose state: the watcher stops at once when turned off). */
    var enabled: Boolean
        get() = on
        set(value) { on = value; save() }
    var skipped: String? = null
        private set

    init {
        runCatching { file.takeIf { it.isFile }?.readLines() }.getOrNull()?.forEach { line ->
            when {
                line.trim() == "off" -> on = false
                line.startsWith("skip=") -> skipped = line.removePrefix("skip=").trim().takeIf { it.isNotEmpty() }
            }
        }
    }

    fun skip(version: String) { skipped = version; save() }

    private fun save() {
        val lines = buildList { if (!on) add("off"); skipped?.let { add("skip=$it") } }
        runCatching { if (lines.isEmpty()) file.delete() else file.writeText(lines.joinToString("\n", postfix = "\n")) }
    }
}

/**
 * Checks once Tor is online (after a short wait, so messages connect first), then once a day
 * while Kumo keeps running; [onFound] gets a newer version that wasn't skipped.
 */
@Composable
fun UpdateWatcher(tor: TorRuntime, prefs: UpdatePrefs, onFound: (UpdateCheck.Update) -> Unit) {
    val current = UpdateCheck.current ?: return
    if (!prefs.enabled) return
    LaunchedEffect(Unit) {
        val http = TorHttp { tor.socksPort.takeIf { it > 0 } }
        delay(FIRST_DELAY_MS)
        while (true) {
            tor.state.first { it == TorState.Online }
            val found = runCatching { UpdateCheck.fetch(http, current) }
            if (found.isFailure) { delay(RETRY_MS); continue }
            found.getOrNull()?.takeIf { it.version != prefs.skipped }?.let(onFound)
            delay(DAY_MS)
        }
    }
}

private const val FIRST_DELAY_MS = 30_000L
private const val RETRY_MS = 10 * 60_000L
private const val DAY_MS = 24 * 60 * 60_000L

/** "A new version is out": the release page (in the browser, warned that it leaves Tor) or later. */
@Composable
fun UpdateDialog(update: UpdateCheck.Update, onSkip: () -> Unit, onDismiss: () -> Unit) {
    var browser by remember { mutableStateOf(false) }
    if (!browser) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("È disponibile Kumo {0}", update.version)) },
        text = {
            Column {
                Text(t("Questa è la versione {0}. Scarica la nuova dalla pagina delle versioni di Kumo e installala sopra questa: chat e impostazioni restano.", UpdateCheck.current ?: ""), color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                Text(
                    t("Versione portatile: estrai il nuovo archivio e sposta la cartella KumoData accanto al nuovo Kumo.exe."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton({ browser = true }) { Text(t("Vai al download"), color = Accent) } },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                TextButton(onSkip) { Text(t("Salta questa versione")) }
                TextButton(onDismiss) { Text(t("Più tardi")) }
            }
        },
    ) else AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Aprire nel browser?")) },
        text = {
            Column {
                Text(
                    t("Il browser non passa da Tor: il sito vedrà l'indirizzo IP di questo computer. Se preferisci, copia il link e aprilo in Tor Browser."),
                    color = TextSecondary,
                )
                Spacer(Modifier.height(8.dp))
                SelectionContainer { Text(update.page, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton({ onDismiss(); runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(update.page)) } }) { Text(t("Apri"), color = Accent) }
        },
        dismissButton = {
            TextButton({ onDismiss(); Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(update.page), null) }) {
                Text(t("Copia il link"))
            }
        },
    )
}
