package com.example.tuio.ui.chat

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.tuio.R
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.ui.components.StatusTicks
import com.example.tuio.ui.components.sameDay
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.AccentDark
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.TextPrimary
import java.text.DateFormat
import java.util.Date

/**
 * Album: photos and videos sent in a row (as in other apps) are grouped into a single bubble with
 * a few previews, instead of filling the chat. The grouping is computed only here, at draw time:
 * no protocol change, it also works with photos received from someone with an old Kumo version.
 *
 * [anchors] = first message of the album → all its items (in order);
 * [hidden] = the other items, which are not drawn on their own.
 */
class AlbumLayout(val anchors: Map<Long, List<Message>>, val hidden: Set<Long>) {
    companion object {
        val EMPTY = AlbumLayout(emptyMap(), emptySet())
    }
}

/** Almeno tanti elementi per fare un album: foto/video inviati insieme compaiono raggruppati. */
const val ALBUM_MIN = 2
/** Maximum gap between two consecutive items of the same album. */
const val ALBUM_GAP_MS = 3 * 60_000L

/** Can be part of an album: "normal" photo or video (not GIF, not "once", not a reply). */
fun isAlbumMedia(m: Message): Boolean =
    m.kind == MessageKind.FILE && (m.isImage || m.isVideo) && !m.isAnimatable && !m.isViewOnce &&
        m.replyTo == null && m.state != MessageState.PENDING_APPROVAL &&
        // Timed: on its own, except photos/videos sent together (same batch, same timer).
        // The caption goes under the album.
        (m.expireMs == null || m.timedGroup != null)

/** Groups runs of consecutive photos/videos from the same sender (see [AlbumLayout]). */
fun buildAlbums(messages: List<Message>): AlbumLayout {
    val anchors = HashMap<Long, List<Message>>()
    val hidden = HashSet<Long>()
    var run = ArrayList<Message>()
    fun flush() {
        if (run.size >= ALBUM_MIN) {
            anchors[run.first().id] = run
            run.drop(1).forEach { hidden += it.id }
        }
        run = ArrayList()
    }
    for (m in messages) {
        val last = run.lastOrNull()
        val fits = isAlbumMedia(m) && (
            last == null || (
                last.outgoing == m.outgoing && last.senderId == m.senderId &&
                    // Timed only with those of its batch (and normal ones only with normal ones).
                    last.timedGroup == m.timedGroup && (
                        // Same timed batch: together even if they arrived minutes apart.
                        m.timedGroup != null ||
                            m.timestamp - last.timestamp in 0..ALBUM_GAP_MS && sameDay(last.timestamp, m.timestamp)
                        )
                )
            )
        if (!fits) flush()
        if (isAlbumMedia(m)) run.add(m)
    }
    flush()
    return if (anchors.isEmpty()) AlbumLayout.EMPTY else AlbumLayout(anchors, hidden)
}

/**
 * Album bubble: 2×2 grid with the first four previews; "+N" on the fourth if there are more.
 * Tap a preview to open it, "+N" to see them all. Long press = select the whole album (forward,
 * delete, star...).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumBubble(
    items: List<Message>,
    tail: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    showTicks: Boolean,
    senderName: String?,
    senderColor: Color,
    thumbnail: suspend (Message) -> Bitmap?,
    onSelectAll: () -> Unit,
    onOpenItem: (Message) -> Unit,
    onOpenAll: () -> Unit,
    onDownload: (Message) -> Unit,
    onShowHistory: (Message) -> Unit = {},
) {
    val first = items.first()
    val last = items.last()
    val big = 12.dp
    val small = if (tail) 2.dp else big
    val shape = if (first.outgoing) RoundedCornerShape(topStart = big, topEnd = small, bottomEnd = big, bottomStart = big)
    else RoundedCornerShape(topStart = small, topEnd = big, bottomEnd = big, bottomStart = big)
    Box(
        Modifier
            .fillMaxWidth()
            .background(if (selected) Accent.copy(alpha = 0.25f) else Color.Transparent, RoundedCornerShape(6.dp))
            .padding(start = if (first.outgoing) 48.dp else 0.dp, end = if (first.outgoing) 0.dp else 48.dp),
        contentAlignment = if (first.outgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Surface(shape = shape, color = if (first.outgoing) AccentDark else Bar) {
            Column(
                Modifier
                    // Also between the previews and on the bottom row: long press = select the album.
                    .combinedClickable(
                        interactionSource = null,
                        indication = null,
                        onClick = { if (selectionMode) onSelectAll() },
                        onLongClick = onSelectAll,
                    )
                    .padding(4.dp)
                    .width(258.dp),
            ) {
                if (senderName != null) {
                    Text(
                        senderName,
                        color = senderColor,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 6.dp, top = 2.dp, bottom = 4.dp),
                    )
                }
                val shown = items.take(4)
                val extra = items.size - shown.size
                shown.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.padding(bottom = 3.dp)) {
                        row.forEach { m ->
                            val isLastTile = m === shown.last() && extra > 0
                            AlbumTile(
                                m = m,
                                thumbnail = thumbnail,
                                overlay = if (isLastTile) "+$extra" else null,
                                // With 3 items the last one is alone in its row: wide and short.
                                modifier = Modifier.weight(1f).aspectRatio(if (row.size == 1) 2f else 1f),
                                onClick = {
                                    when {
                                        selectionMode -> onSelectAll()
                                        isLastTile -> onOpenAll()
                                        m.state == MessageState.OFFERED || m.state == MessageState.NO_SPACE -> onDownload(m)
                                        else -> onOpenItem(m)
                                    }
                                },
                                onLongClick = onSelectAll,
                            )
                        }
                    }
                }
                // Album caption (usually on the first item), under the grid.
                val caption = items.mapNotNull { it.caption }.distinct().joinToString("\n")
                if (caption.isNotEmpty()) {
                    Text(
                        caption,
                        color = TextPrimary,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    // Edited caption: tapping "edited" shows the previous versions.
                    items.firstOrNull { it.isEdited }?.let { edited ->
                        EditedLabel { onShowHistory(edited) }
                        Spacer(Modifier.width(4.dp))
                    }
                    // Timed: the same clock as single messages (one timer for the whole album).
                    if (first.expireMs != null) {
                        com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Timer, null, 14.dp)
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        pluralStringResource(R.plurals.album_count, items.size, items.size) + " · " +
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(last.timestamp)),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextPrimary.copy(alpha = 0.6f),
                    )
                    if (first.outgoing && showTicks) {
                        Spacer(Modifier.width(4.dp))
                        // Ticks of the "furthest behind" item: the album is delivered when all of them are.
                        StatusTicks(items.minBy { it.state.ordinal }.state, group = last.groupTotal > 0)
                    }
                }
            }
        }
    }
}

/** Preview of an album item (photo, video frame, or to download). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumTile(
    m: Message,
    thumbnail: suspend (Message) -> Bitmap?,
    overlay: String?,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val notDownloaded = m.state == MessageState.OFFERED || m.state == MessageState.REQUESTED || m.state == MessageState.NO_SPACE
    val receiving = m.state == MessageState.RECEIVING
    val available = !notDownloaded && !receiving
    // Reloaded when the file arrives (the state changes).
    val bmp by produceState<Bitmap?>(null, m.uuid, available) { value = if (available) thumbnail(m) else null }
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.3f))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), contentDescription = m.body, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        when {
            m.state == MessageState.OFFERED || m.state == MessageState.NO_SPACE -> Text("⬇️", style = MaterialTheme.typography.headlineSmall)
            m.state == MessageState.REQUESTED || receiving -> CircularProgressIndicator(color = Accent, modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            b == null -> CircularProgressIndicator(color = Accent, modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            m.isVideo && overlay == null -> Text("▶", color = Color.White, style = MaterialTheme.typography.headlineMedium)
        }
        // Invio in corso: avanzamento sopra l'anteprima.
        if (m.outgoing && m.transferred > 0 && m.transferred < m.fileSize) {
            CircularProgressIndicator(
                progress = { (m.transferred.toFloat() / m.fileSize).coerceIn(0f, 1f) },
                color = Accent,
                modifier = Modifier.size(34.dp),
                strokeWidth = 3.dp,
            )
        }
        if (overlay != null) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                Text(overlay, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** All photos and videos of the album, full screen in a grid: tap to open. */
@Composable
fun AlbumGridDialog(
    items: List<Message>,
    thumbnail: suspend (Message) -> Bitmap?,
    onOpenItem: (Message) -> Unit,
    onDownload: (Message) -> Unit,
    onClose: () -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SecureDialogWindow()
        BackHandler(onBack = onClose)
        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "✕",
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onClose).padding(12.dp),
                )
                Text(
                    pluralStringResource(R.plurals.album_count, items.size, items.size),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { it.id }) { m ->
                    AlbumTile(
                        m = m,
                        thumbnail = thumbnail,
                        overlay = null,
                        modifier = Modifier.aspectRatio(1f),
                        onClick = {
                            if (m.state == MessageState.OFFERED || m.state == MessageState.NO_SPACE) onDownload(m)
                            else if (m.state != MessageState.RECEIVING && m.state != MessageState.REQUESTED) onOpenItem(m)
                        },
                        onLongClick = {},
                    )
                }
            }
        }
    }
}
