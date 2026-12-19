package app.kumo.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import java.net.IDN
import java.net.URI

/**
 * Links in messages: shown as links, but a click never opens them directly. A dialog first shows
 * the real address (the host in ASCII, so look-alike letters from other alphabets can't pass for
 * a known site) and warns that the browser does not go through Tor (as on the phone).
 */
object Links {
    private val URL = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"'`]+""")
    private const val TRAILING = ".,;:!?)]}»\""

    /** The links in [text]: range and the address to open (http/https only). */
    fun find(text: String): List<Pair<IntRange, String>> = URL.findAll(text).mapNotNull { m ->
        var v = m.value
        while (v.isNotEmpty() && v.last() in TRAILING) v = v.dropLast(1)
        val target = if (v.startsWith("www.", ignoreCase = true)) "https://$v" else v
        val uri = runCatching { URI(target) }.getOrNull()?.takeIf { it.scheme?.lowercase() in setOf("http", "https") } ?: return@mapNotNull null
        if (host(uri.toString()) == null) return@mapNotNull null
        (m.range.first until m.range.first + v.length) to uri.toString()
    }.toList()

    /**
     * The host the browser will really contact: after any "user@" part (https://bank.com@evil.example
     * goes to evil.example), without the port, in ASCII (punycode for non-ASCII names). Null if none.
     */
    fun host(url: String): String? = runCatching {
        val authority = URI(url).rawAuthority ?: return null
        val hostPort = java.net.URLDecoder.decode(authority.substringAfterLast('@'), Charsets.UTF_8)
        val host = if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')
        IDN.toASCII(host).lowercase().takeIf { it.isNotEmpty() }
    }.getOrNull()

    fun open(url: String): Boolean = runCatching {
        java.awt.Desktop.getDesktop().browse(URI(url)); true
    }.getOrDefault(false)
}

/** A message text whose links ask before opening. */
@Composable
fun LinkText(text: String, color: Color, modifier: Modifier = Modifier) {
    val links = remember(text) { Links.find(text) }
    var asking by remember(text) { mutableStateOf<String?>(null) }
    if (links.isEmpty()) Text(text, color = color, modifier = modifier)
    else {
        val annotated: AnnotatedString = remember(text) {
            buildAnnotatedString {
                append(text)
                links.forEach { (range, url) ->
                    addLink(
                        LinkAnnotation.Clickable(
                            tag = url,
                            styles = TextLinkStyles(SpanStyle(color = Accent, textDecoration = TextDecoration.Underline)),
                        ) { asking = url },
                        range.first, range.last + 1,
                    )
                }
            }
        }
        Text(annotated, color = color, modifier = modifier)
    }
    asking?.let { url -> LinkDialog(url) { asking = null } }
}

@Composable
fun LinkDialog(url: String, onClose: () -> Unit) {
    val host = Links.host(url)
    val onion = host?.endsWith(".onion") == true
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Aprire il link?") },
        text = {
            Column(Modifier.width(460.dp)) {
                Text("Stai per uscire da Kumo e aprire questo indirizzo nel browser:", color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                host?.let { Text(it, color = TextPrimary, fontWeight = FontWeight.Bold) }
                Text(url, color = TextSecondary, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (onion) "È un indirizzo .onion: si apre solo con Tor Browser. Copialo e incollalo lì."
                    else "Il browser NON passa da Tor: il sito vedrà il tuo indirizzo IP. Apri solo link di cui ti fidi.",
                    color = Danger,
                )
                if (host != null && host.startsWith("xn--") || host?.contains(".xn--") == true) Text(
                    "Attenzione: il nome contiene lettere di altri alfabeti e potrebbe imitare un sito conosciuto.",
                    color = Danger, fontWeight = FontWeight.SemiBold,
                )
                if (failed) Text("Nessun browser disponibile.", color = Danger)
            }
        },
        confirmButton = {
            if (!onion) TextButton({ if (Links.open(url)) onClose() else failed = true }) { Text("Apri", color = Accent) }
        },
        dismissButton = {
            TextButton({
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(url), null)
                onClose()
            }) { Text("Copia il link") }
        },
    )
}
