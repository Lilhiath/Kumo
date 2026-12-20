package app.kumo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.example.tuio.ui.components.KumoIcons

/**
 * The phone's line icons ([KumoIcons], shared at build time) on the desktop: understated, one
 * light color, the same drawing on both apps. Emoji stay only inside message content.
 */
@Composable
fun Ic(icon: ImageVector, size: Dp = 20.dp, tint: Color? = null, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Image(
        rememberVectorPainter(icon), contentDescription,
        modifier = modifier.size(size),
        colorFilter = tint?.let { ColorFilter.tint(it) },
    )
}

/** A round icon button with a tooltip (the desktop has a mouse: the name shows on hover). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun IconAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
    size: Dp = 22.dp,
) {
    TooltipArea(
        tooltip = {
            Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFF233138), shadowElevation = 4.dp) {
                Text(label, color = TextPrimary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        },
    ) {
        IconButton(onClick, enabled = enabled, modifier = Modifier.alpha(if (enabled) 1f else 0.38f)) {
            Ic(icon, size, tint, contentDescription = label)
        }
    }
}

/** The phone's round main button (send, record): gradient circle, white icon. */
@Composable
fun RoundAction(icon: ImageVector, label: String, onClick: () -> Unit, size: Dp = 46.dp) {
    androidx.compose.foundation.layout.Box(
        Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape).background(KumoIcons.ActionGradient)
            .clickable(onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Ic(icon, size * 0.5f, contentDescription = label) }
}

/** Text whose leading emoji ("🔕 Silenzia") becomes the matching line icon; unknown emoji are dropped. */
@Composable
fun IconLabel(
    label: String, color: Color = TextPrimary, style: TextStyle? = null, iconSize: Dp = 18.dp, iconTint: Color? = color,
    modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE,
) {
    val (icon, text) = splitIconLabel(label)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Ic(icon, iconSize, iconTint)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text, color = color, style = style ?: androidx.compose.ui.text.TextStyle.Default.merge(MaterialTheme.typography.bodyLarge),
            maxLines = maxLines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** The phone's tick icons (same meaning: one tick = sent or delivered, blue = read, clock = queued). */
fun tickIcon(state: String?): ImageVector? = when (state) {
    "QUEUED" -> KumoIcons.TickQueued
    "SCHEDULED" -> KumoIcons.TickScheduled
    "SENT", "DELIVERED" -> KumoIcons.TickSent
    "READ" -> KumoIcons.TickRead
    else -> null
}

/** A message's tick, as on the phone; "!" for a failed one. */
@Composable
fun TickMark(state: String?, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    val icon = tickIcon(state)
    if (icon != null) Ic(icon, size, modifier = modifier)
    else if (state == "FAILED") Text("!", color = Danger, style = MaterialTheme.typography.labelSmall, modifier = modifier)
}

/**
 * One line of a chat-list preview: [state]'s tick for my messages, the leading emoji of [text]
 * ("📷 Foto") as its line icon, then the text.
 */
@Composable
fun PreviewLine(text: String, state: String? = null, prefix: String = "", modifier: Modifier = Modifier) {
    val (icon, rest) = splitIconLabel(text)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (state != null && (tickIcon(state) != null || state == "FAILED")) {
            TickMark(state, 16.dp)
            Spacer(Modifier.width(4.dp))
        }
        if (prefix.isNotEmpty()) Text(prefix, color = TextSecondary, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
        if (icon != null) {
            Ic(icon, 16.dp, TextSecondary)
            Spacer(Modifier.width(4.dp))
        }
        Text(
            rest, color = TextSecondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** The few icons the phone takes from Material, drawn in the same line style as [KumoIcons]. */
object DeskIcons {
    private val Mono = SolidColor(Color(0xFFE9EDEF))

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.line(p: PathBuilder.() -> Unit) = path(
        fill = null, stroke = Mono, strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = p,
    )

    private fun ImageVector.Builder.solid(p: PathBuilder.() -> Unit) = path(fill = Mono, pathBuilder = p)

    private fun PathBuilder.dot(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy); arcToRelative(r, r, 0f, true, true, 2 * r, 0f); arcToRelative(r, r, 0f, true, true, -2 * r, 0f); close()
    }

    val Close: ImageVector by lazy { icon("Close") { line { moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f); moveTo(17.5f, 6.5f); lineTo(6.5f, 17.5f) } } }
    val Back: ImageVector by lazy { icon("Back") { line { moveTo(19f, 12f); lineTo(5.5f, 12f); moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f) } } }
    val Next: ImageVector by lazy { icon("Next") { line { moveTo(5f, 12f); lineTo(18.5f, 12f); moveTo(13f, 6f); lineTo(19f, 12f); lineTo(13f, 18f) } } }
    val More: ImageVector by lazy { icon("More") { solid { dot(5.5f, 12f, 1.7f); dot(12f, 12f, 1.7f); dot(18.5f, 12f, 1.7f) } } }
    val Play: ImageVector by lazy { icon("Play") { solid { moveTo(8f, 5.5f); lineTo(19f, 12f); lineTo(8f, 18.5f); close() } } }
    val Pause: ImageVector by lazy { icon("Pause") { solid { moveTo(7f, 5.5f); lineTo(10.5f, 5.5f); lineTo(10.5f, 18.5f); lineTo(7f, 18.5f); close(); moveTo(13.5f, 5.5f); lineTo(17f, 5.5f); lineTo(17f, 18.5f); lineTo(13.5f, 18.5f); close() } } }
    /** Back to the default (a circular arrow). */
    val Reset: ImageVector by lazy {
        icon("Reset") {
            line { moveTo(5.5f, 9f); arcTo(7.5f, 7.5f, 0f, true, true, 4.6f, 13.5f) }
            line { moveTo(5f, 4.5f); lineTo(5.5f, 9f); lineTo(10f, 8.5f) }
        }
    }
    val Stop: ImageVector by lazy { icon("Stop") { solid { moveTo(6.5f, 6.5f); lineTo(17.5f, 6.5f); lineTo(17.5f, 17.5f); lineTo(6.5f, 17.5f); close() } } }
    val HangUp: ImageVector by lazy {
        icon("HangUp") {
            line {
                moveTo(3.5f, 14.5f); curveTo(8.5f, 9.5f, 15.5f, 9.5f, 20.5f, 14.5f)
                lineTo(18.5f, 17f); lineTo(15.5f, 15.2f); lineTo(15.5f, 13f)
                curveTo(13.2f, 12.2f, 10.8f, 12.2f, 8.5f, 13f); lineTo(8.5f, 15.2f); lineTo(5.5f, 17f); close()
            }
        }
    }
}

/**
 * Text where every emoji or symbol that names a button ("📎", "⋯", "✓✓") is drawn as that
 * button's line icon, inline: the guide shows exactly what to look for.
 */
@Composable
fun IconText(text: String, color: Color = TextSecondary, style: TextStyle = MaterialTheme.typography.bodyMedium, modifier: Modifier = Modifier) {
    val used = LinkedHashMap<String, ImageVector>()
    val annotated = androidx.compose.ui.text.buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            val token = INLINE_TOKENS.firstOrNull { text.startsWith(it, i) }
                ?: text.codePointAt(i).let { cp -> String(Character.toChars(cp)) }.let { s ->
                    // An emoji may be followed by the variation selector.
                    if (text.startsWith("️", i + s.length)) s + "️" else s
                }
            val icon = inlineIcon(token)
            if (icon != null) {
                used[token] = icon
                appendInlineContent(token, token)
            } else append(token)
            i += token.length
        }
    }
    val inline = used.mapValues { (token, icon) ->
        androidx.compose.foundation.text.InlineTextContent(
            androidx.compose.ui.text.Placeholder(1.25.em, 1.25.em, androidx.compose.ui.text.PlaceholderVerticalAlign.TextCenter),
        ) {
            // Ticks keep their own colors (grey, blue = read), as in the chat.
            Ic(icon, androidx.compose.ui.unit.Dp.Unspecified, if (token.startsWith("✓")) null else Accent, Modifier.fillMaxSize())
        }
    }
    Text(annotated, color = color, style = style, inlineContent = inline, modifier = modifier)
}

private val INLINE_TOKENS = listOf("✓✓", "✓", "⋯", "▶")

private fun inlineIcon(token: String): ImageVector? = when (token) {
    "✓✓" -> KumoIcons.TickRead
    "✓" -> KumoIcons.TickSent
    "⋯" -> DeskIcons.More
    "▶" -> DeskIcons.Play
    else -> if (token.first().isLetterOrDigit() || token.first().code < 0x2000) null else iconForEmoji(token)
}

/** The line icon for an emoji: the phone's table plus the few the desktop also needs. */
fun iconForEmoji(emoji: String): ImageVector? = when (emoji.replace("️", "")) {
    "🎤", "🎙" -> KumoIcons.Mic
    "🔇" -> KumoIcons.MicOff
    "🎬" -> KumoIcons.Video
    "📎" -> KumoIcons.Attach
    "🕓" -> KumoIcons.Scheduled
    "🔊" -> KumoIcons.Speaker
    "📱" -> KumoIcons.Smartphone
    "🖼" -> KumoIcons.Gallery
    "🛡" -> KumoIcons.Shield
    else -> KumoIcons.forEmoji(emoji)
}

/** As the phone's splitMenuLabel, with [iconForEmoji]: (icon or null, text without the emoji). */
fun splitIconLabel(label: String): Pair<ImageVector?, String> {
    val space = label.indexOf(' ')
    if (space <= 0 || space > 4) return null to label
    val head = label.substring(0, space)
    if (head.any { it.isLetterOrDigit() && it != 'ℹ' }) return null to label
    return iconForEmoji(head) to label.substring(space).trimStart()
}
