package com.example.tuio.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Patterns
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontWeight
import com.example.tuio.ui.theme.TextSecondary
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.net.toUri
import androidx.emoji2.emojipicker.EmojiPickerView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.TextPrimary
import kotlinx.coroutines.launch

// ============================================================================ Links in messages

/**
 * Message text with clickable links (http/https, www., domain.it…). A tap does NOT open the
 * browser right away: it goes through [onLink], which shows the warning (see [rememberLinkOpener]).
 */
/**
 * Group mentions: highlights mentions already translated into the names I chose (see
 * Mentions.render). [spans] = (start, end, member); the one about me ([myId]) more strongly.
 */
fun highlightMentions(text: AnnotatedString, spans: List<Triple<Int, Int, String>>, myId: String?, color: Color, meColor: Color): AnnotatedString {
    if (spans.isEmpty()) return text
    return buildAnnotatedString {
        append(text)
        spans.forEach { (start, end, id) ->
            if (start >= 0 && end <= text.length && start < end) {
                addStyle(SpanStyle(color = if (id == myId) meColor else color, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), start, end)
            }
        }
    }
}

/**
 * While typing: if right before the cursor there is "@something" (at a word start), returns
 * "something" to suggest group members; null otherwise.
 */
fun mentionQueryAt(text: String, cursor: Int): String? {
    val before = text.substring(0, cursor.coerceIn(0, text.length))
    val at = before.lastIndexOf('@')
    if (at < 0 || (at > 0 && !before[at - 1].isWhitespace())) return null
    val q = before.substring(at + 1)
    if (q.length > 30 || '\n' in q) return null
    return q
}

fun linkify(text: String, linkColor: Color, onLink: (String) -> Unit): AnnotatedString {
    val matcher = Patterns.WEB_URL.matcher(text)
    var last = 0
    var any = false
    val built = buildAnnotatedString {
        while (matcher.find()) {
            val start = matcher.start()
            var end = matcher.end()
            // Email addresses (name@domain.it): not web links.
            if (start > 0 && text[start - 1] == '@') continue
            // Trailing punctuation that is almost never part of the link ("see kumo.app.").
            while (end > start && text[end - 1] in TRAILING_PUNCTUATION) end--
            val raw = text.substring(start, end)
            val url = normalizeUrl(raw) ?: continue
            append(text.substring(last, start))
            pushLink(
                LinkAnnotation.Url(
                    url = url,
                    styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                    linkInteractionListener = { onLink(url) },
                )
            )
            append(raw)
            pop()
            last = end
            any = true
        }
        append(text.substring(last))
    }
    return if (any) built else AnnotatedString(text)
}

private const val TRAILING_PUNCTUATION = ".,;:!?)]}\"'»"

/**
 * Long press on a link: finds which link is under the finger. [box] = the area receiving the
 * gesture, [text]/[layout] = the message text (updated by onGloballyPositioned/onTextLayout).
 */
class LinkHit {
    var box: androidx.compose.ui.layout.LayoutCoordinates? = null
    var text: androidx.compose.ui.layout.LayoutCoordinates? = null
    var layout: androidx.compose.ui.text.TextLayoutResult? = null

    fun urlAt(pos: androidx.compose.ui.geometry.Offset): String? {
        val b = box?.takeIf { it.isAttached } ?: return null
        val t = text?.takeIf { it.isAttached } ?: return null
        val l = layout ?: return null
        val p = t.localPositionOf(b, pos)
        if (p.x < 0 || p.y < 0 || p.x > l.size.width || p.y > l.size.height) return null
        val line = l.getLineForVerticalPosition(p.y)
        if (p.x < l.getLineLeft(line) || p.x > l.getLineRight(line)) return null
        val offset = l.getOffsetForPosition(p)
        val text = l.layoutInput.text
        return text.getLinkAnnotations(offset, (offset + 1).coerceAtMost(text.length))
            .firstNotNullOfOrNull { (it.item as? LinkAnnotation.Url)?.url }
    }
}

/**
 * Copies to the clipboard marking the text as "sensitive": Android 13+ does not show it in the
 * clipboard preview and keyboards do not save it in their history.
 */
fun copySensitive(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text).apply {
        description.extras = android.os.PersistableBundle().apply {
            // ClipDescription.EXTRA_IS_SENSITIVE (API 33): ignored on older versions.
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

/** Copies the link to the clipboard with a short "Link copied" notice (disappears after about 1 second). */
fun copyLink(context: Context, url: String) {
    copySensitive(context, "link", url)
    val toast = Toast.makeText(context, R.string.link_copied, Toast.LENGTH_SHORT)
    toast.show()
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ toast.cancel() }, 1000)
}

/** Only http/https; without a scheme https is used (e.g. "www.kumo.app" → "https://www.kumo.app"). */
private fun normalizeUrl(raw: String): String? {
    val scheme = raw.substringBefore("://", "").lowercase()
    return when {
        scheme.isEmpty() -> "https://$raw"
        scheme == "http" || scheme == "https" -> raw
        else -> null
    }
}

private fun openUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.link_no_browser, Toast.LENGTH_LONG).show()
    }
}

/**
 * Opening links with a warning: the browser does not go through Tor and the site sees the IP
 * address. With "Don't show again" the warning is turned off (re-enable it in Settings).
 */
@Composable
fun rememberLinkOpener(): (String) -> Unit {
    val context = LocalContext.current
    val container = appContainer()
    val warn by container.warnLinks.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<String?>(null) }

    pending?.let { url ->
        WarningWithOptOut(
            title = stringResource(R.string.link_title),
            text = stringResource(R.string.link_text, url),
            confirm = stringResource(R.string.link_open),
            onDismiss = { pending = null },
        ) { dontShowAgain ->
            pending = null
            if (dontShowAgain) scope.launch { container.settings.setWarnLinks(false) }
            openUrl(context, url)
        }
    }
    // Stable function (texts with links remember it), which always reads the current setting.
    val warnNow = rememberUpdatedState(warn)
    return remember(context) { { url: String -> if (warnNow.value) pending = url else openUrl(context, url) } }
}

// ============================================================================ Files opened with other apps

/**
 * Before opening a file with another app, warns that an UNENCRYPTED copy will be created
 * (outside Kumo's protection). [open] performs the actual opening.
 */
@Composable
fun <T> rememberExternalOpener(open: (T) -> Unit): (T) -> Unit {
    val container = appContainer()
    val warn by container.warnOpenExternal.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<T?>(null) }

    pending?.let { item ->
        WarningWithOptOut(
            title = stringResource(R.string.open_external_title),
            text = stringResource(R.string.open_external_text),
            confirm = stringResource(R.string.open_external_confirm),
            onDismiss = { pending = null },
        ) { dontShowAgain ->
            pending = null
            if (dontShowAgain) scope.launch { container.settings.setWarnOpenExternal(false) }
            open(item)
        }
    }
    val warnNow = rememberUpdatedState(warn)
    val openNow = rememberUpdatedState(open)
    return remember { { item: T -> if (warnNow.value) pending = item else openNow.value(item) } }
}

/** Warning with a "Don't show again" checkbox. [extra] = additional button (e.g. Copy). */
@Composable
private fun WarningWithOptOut(
    title: String,
    text: String,
    confirm: String,
    onDismiss: () -> Unit,
    extra: (@Composable () -> Unit)? = null,
    onConfirm: (dontShowAgain: Boolean) -> Unit,
) {
    var dontShowAgain by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text, style = MaterialTheme.typography.bodyMedium)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { dontShowAgain = !dontShowAgain },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = dontShowAgain, onCheckedChange = { dontShowAgain = it })
                    Text(stringResource(R.string.dont_show_again), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(dontShowAgain) }) { Text(confirm) } },
        dismissButton = {
            Row {
                extra?.invoke()
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

// ============================================================================ Reazioni

/** Quick reactions, as in other chats. Other emoji from the full panel (➕). */
val QUICK_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** Reaction bar shown when a single message is selected. */
@Composable
fun ReactionBar(current: String?, onPick: (String) -> Unit, onMore: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Surface(color = Bar, shape = RoundedCornerShape(28.dp), shadowElevation = 6.dp) {
            Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                QUICK_REACTIONS.forEach { emoji ->
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (emoji == current) Accent.copy(alpha = 0.35f) else Color.Transparent)
                            .clickable { onPick(emoji) },
                        contentAlignment = Alignment.Center,
                    ) { Text(emoji, style = MaterialTheme.typography.headlineSmall) }
                }
                val more = stringResource(R.string.reaction_more)
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMore)
                        .semantics { contentDescription = more },
                    contentAlignment = Alignment.Center,
                ) {
            androidx.compose.material3.Icon(
                com.example.tuio.ui.components.KumoIcons.Plus,
                contentDescription = androidx.compose.ui.res.stringResource(com.example.tuio.R.string.reaction_more),
                tint = com.example.tuio.ui.theme.TextPrimary,
            )
        }
            }
        }
    }
}

/** All emoji (official Android picker) to react with a non-quick emoji. */
@Composable
fun ReactionPickerDialog(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(color = Bar, shape = RoundedCornerShape(16.dp)) {
            AndroidView(
                factory = { ctx ->
                    EmojiPickerView(ctx).apply {
                        setBackgroundColor(Bar.toArgb())
                        setOnEmojiPickedListener { item -> onPick(item.emoji) }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(380.dp),
            )
        }
    }
}

/**
 * Reactions under the bubble: theirs and mine (if equal, "❤️ 2"). Tapping them shows who added
 * them; your own is changed or removed by long-pressing the message (as when adding it).
 */
@Composable
fun ReactionChips(
    mine: String?,
    theirs: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Groups: everyone's reactions already summarized (mine included). */
    groupLabel: String? = null,
) {
    if (mine == null && theirs == null && groupLabel == null) return
    val label = when {
        groupLabel != null -> groupLabel
        mine != null && mine == theirs -> "$mine 2"
        else -> listOfNotNull(theirs, mine).joinToString(" ")
    }
    Surface(
        color = Bar,
        shape = RoundedCornerShape(12.dp),
        shadowElevation = 2.dp,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            label,
            color = TextPrimary,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** Who reacted to the message: emoji and name ("You" for mine). [entries] null = loading. */
@Composable
fun ReactionsDialog(entries: List<com.example.tuio.data.TuIoRepository.ReactionEntry>?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(com.example.tuio.R.string.reactions_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    entries == null -> Unit
                    entries.isEmpty() -> Text(stringResource(com.example.tuio.R.string.reactions_none), color = TextSecondary)
                    else -> Column(
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        entries.forEach { e ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(e.emoji, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.width(44.dp))
                                Text(
                                    e.name ?: stringResource(com.example.tuio.R.string.reactions_you),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = if (e.name == null) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }
                Text(stringResource(com.example.tuio.R.string.reactions_hint), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(com.example.tuio.R.string.action_close)) } },
    )
}
