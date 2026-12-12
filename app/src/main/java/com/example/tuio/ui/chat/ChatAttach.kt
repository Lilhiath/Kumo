package com.example.tuio.ui.chat


import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.height
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.Message
import com.example.tuio.ui.theme.TextSecondary

/** What is being attached: an image (gallery) or a document. */
enum class AttachKind {
    IMAGE, DOCUMENT,
    /** "View once" photo or video (just one, no caption). */
    ONCE,
}

/**
 * Chosen photo or video (gallery, camera, "view once") waiting for confirmation with the quality
 * choice. [captureFile] = temporary camera copy to delete.
 */
class PendingMedia(
    val uri: android.net.Uri,
    val video: Boolean,
    val viewOnce: Boolean,
    val captureFile: java.io.File? = null,
)

/**
 * Saver for [PendingMedia] (rotation, or Kumo killed by Android while the camera was open):
 * on return the send dialog reappears instead of losing the photo.
 */
val PendingMediaSaver: androidx.compose.runtime.saveable.Saver<PendingMedia?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { m -> m?.let { arrayListOf<Any>(it.uri.toString(), it.video, it.viewOnce, it.captureFile?.path.orEmpty()) } },
    restore = { v ->
        (v as? List<*>)?.let { l ->
            PendingMedia(
                android.net.Uri.parse(l[0] as String), l[1] as Boolean, l[2] as Boolean,
                (l[3] as String).takeIf { it.isNotEmpty() }?.let { path -> java.io.File(path) },
            )
        }
    },
)

/** Saver for the pending camera photo/video (temporary file + its Uri). */
val CaptureSaver: androidx.compose.runtime.saveable.Saver<Pair<java.io.File, android.net.Uri>?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { c -> c?.let { arrayListOf(it.first.path, it.second.toString()) } },
    restore = { v -> (v as? List<*>)?.let { l -> java.io.File(l[0] as String) to android.net.Uri.parse(l[1] as String) } },
)

/**
 * Sending a photo or video: the preview fills the screen, below it the HD switch (right) and the
 * optional caption in a rounded box next to the send button. Without HD Kumo sends a downscaled
 * copy (much faster over Tor); with HD, the original (explained in the guide).
 * [defaultHd] = "HD by default" setting. "View once": no caption (it would remain).
 */
@Composable
fun SendMediaDialog(media: PendingMedia, defaultHd: Boolean, onSend: (hd: Boolean, caption: String?) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val preview by produceState<android.graphics.Bitmap?>(null, media) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { mediaPreview(context, media, LARGE_PREVIEW_PX) }
    }
    MediaSendScaffold(
        // View once: the title says so, so it is not mistaken for a normal send.
        title = stringResource(when {
            media.viewOnce && media.video -> R.string.view_once_video
            media.viewOnce -> R.string.view_once_photo
            media.video -> R.string.send_media_video
            else -> R.string.send_media_photo
        }),
        stateKey = media.uri.toString(),
        withCaption = !media.viewOnce,
        defaultHd = defaultHd,
        onSend = onSend,
        onCancel = onCancel,
    ) {
        val bmp = preview
        if (bmp != null) {
            androidx.compose.foundation.Image(
                bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)),
            )
            if (media.video) PlayBadge()
        } else {
            CircularProgressIndicator(color = Color.White)
        }
    }
}

/**
 * Common layout for sending photos/videos: top bar (back + title), the preview as large as
 * possible, then the HD switch on the right just above the caption box (rounded, optional) with
 * the round send button beside it. The keyboard pushes the bottom part up.
 */
@Composable
private fun MediaSendScaffold(
    title: String,
    stateKey: String,
    withCaption: Boolean,
    defaultHd: Boolean,
    onSend: (hd: Boolean, caption: String?) -> Unit,
    onCancel: () -> Unit,
    preview: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    var hd by androidx.compose.runtime.saveable.rememberSaveable(stateKey) { mutableStateOf(defaultHd) }
    var caption by androidx.compose.runtime.saveable.rememberSaveable(stateKey) { mutableStateOf("") }
    SendScreen(
        title = title,
        onCancel = onCancel,
        text = if (withCaption) caption else null,
        onText = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
        textHint = stringResource(R.string.caption_hint),
        controls = { HdSwitch(hd) { hd = it } },
        onSend = { onSend(hd, caption.trim().takeIf { withCaption && it.isNotEmpty() }) },
        content = preview,
    )
}

/**
 * The full-screen "send" layout shared by every photo/video send (single, album, from Kumo,
 * timed message): dark background, back + [title] at the top, [content] as large as possible,
 * then a row of [controls] aligned right just above the rounded text box ([text], null = no box)
 * with the round send button beside it ([sendCount] > 1 shows how many). The keyboard pushes the
 * bottom part up.
 */
@Composable
internal fun SendScreen(
    title: String,
    onCancel: () -> Unit,
    text: String?,
    onText: (String) -> Unit,
    textHint: String,
    onSend: () -> Unit,
    textMaxLines: Int = 4,
    sendEnabled: Boolean = true,
    sendCount: Int = 0,
    /** Confirm instead of send (picking attachments for something else): a check mark. */
    confirmOnly: Boolean = false,
    controls: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onCancel,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SecureDialogWindow()
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize().semantics { paneTitle = title }) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onCancel) {
                        Icon(com.example.tuio.ui.components.BarIcons.Back, stringResource(R.string.action_cancel), tint = Color.White)
                    }
                    Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                    content = content,
                )
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                    content = controls,
                )
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    if (text != null) {
                        TextField(
                            value = text,
                            onValueChange = onText,
                            placeholder = { Text(textHint) },
                            maxLines = textMaxLines,
                            shape = RoundedCornerShape(24.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.White.copy(alpha = 0.12f),
                                unfocusedContainerColor = Color.White.copy(alpha = 0.12f),
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedPlaceholderColor = Color.White.copy(alpha = 0.6f),
                                unfocusedPlaceholderColor = Color.White.copy(alpha = 0.6f),
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.width(10.dp))
                    val send = stringResource(R.string.chat_send)
                    Box {
                        Surface(
                            color = if (sendEnabled) com.example.tuio.ui.theme.Accent else Color.White.copy(alpha = 0.12f),
                            shape = CircleShape,
                            modifier = Modifier.size(56.dp).clip(CircleShape)
                                .clickable(enabled = sendEnabled, onClickLabel = send, onClick = onSend),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (confirmOnly) {
                                    Text("✓", color = Color.White.copy(alpha = if (sendEnabled) 1f else 0.4f), style = MaterialTheme.typography.headlineSmall)
                                } else {
                                    com.example.tuio.ui.components.KumoIcon(
                                        com.example.tuio.ui.components.KumoIcons.SendPlane, send, 26.dp,
                                        Modifier.alpha(if (sendEnabled) 1f else 0.4f),
                                    )
                                }
                            }
                        }
                        if (sendCount > 1) {
                            Surface(
                                color = Color.White, shape = CircleShape,
                                modifier = Modifier.align(Alignment.TopEnd).size(22.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("$sendCount", color = Color.Black, style = MaterialTheme.typography.labelSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Dark rounded chip for the controls row of [SendScreen] (e.g. "add photos", timer). */
@Composable
internal fun SendChip(onClick: () -> Unit, label: String, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Surface(
        color = Color.White.copy(alpha = 0.12f),
        shape = RoundedCornerShape(16.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
        modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClickLabel = label, onClick = onClick).semantics { contentDescription = label },
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/** "HD" switch: highlighted with a check when on (original quality). */
@Composable
private fun HdSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    val label = stringResource(R.string.send_media_hd)
    Surface(
        color = if (on) com.example.tuio.ui.theme.Accent else Color.White.copy(alpha = 0.12f),
        shape = RoundedCornerShape(16.dp),
        border = if (on) null else androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
        modifier = Modifier.clip(RoundedCornerShape(16.dp))
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = label },
    ) {
        Text(
            if (on) "✓ HD" else "HD",
            color = Color.White,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

/** ▶ on video previews. */
@Composable
internal fun PlayBadge() {
    Surface(color = Color.Black.copy(alpha = 0.45f), shape = CircleShape) {
        Text("▶", color = Color.White, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
    }
}

/** Saver for the multiple selection awaiting confirmation (rotation, Kumo killed by Android). */
val UriListSaver: androidx.compose.runtime.saveable.Saver<List<android.net.Uri>?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { l -> l?.let { ArrayList(it.map(android.net.Uri::toString)) } },
    restore = { v -> (v as? List<*>)?.mapNotNull { (it as? String)?.let(android.net.Uri::parse) } },
)

/**
 * Sending several photos and videos together: the same screen as for a single one, with a grid of
 * previews filling the space; the HD switch applies to all. In the chat they arrive as an album.
 */
@Composable
fun SendAlbumDialog(uris: List<android.net.Uri>, defaultHd: Boolean, onSend: (hd: Boolean, caption: String?) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    MediaSendScaffold(
        title = androidx.compose.ui.res.pluralStringResource(R.plurals.send_album_title, uris.size, uris.size),
        stateKey = uris.firstOrNull()?.toString().orEmpty(),
        withCaption = true,
        defaultHd = defaultHd,
        onSend = onSend,
        onCancel = onCancel,
    ) {
        // Few items: two large columns; more: three.
        val columns = if (uris.size <= 4) 2 else 3
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
            columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(columns),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(uris.size) { i ->
                val uri = uris[i]
                val isVideo = remember(uri) { context.contentResolver.getType(uri)?.startsWith("video/") == true }
                val bmp by produceState<android.graphics.Bitmap?>(null, uri) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        mediaPreview(context, PendingMedia(uri, isVideo, viewOnce = false), if (columns == 2) PREVIEW_PX / 2 else SMALL_PREVIEW_PX)
                    }
                }
                Box(
                    Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.08f)),
                    contentAlignment = Alignment.Center,
                ) {
                    bmp?.let {
                        androidx.compose.foundation.Image(
                            it.asImageBitmap(), contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                    if (isVideo) PlayBadge()
                }
            }
        }
    }
}

private const val SMALL_PREVIEW_PX = 240

/** Small preview (memory only) of a photo or video picked from the phone. */
internal fun smallMediaPreview(context: android.content.Context, uri: android.net.Uri, video: Boolean): android.graphics.Bitmap? =
    mediaPreview(context, PendingMedia(uri, video, viewOnce = false), SMALL_PREVIEW_PX)

/** Small preview (memory only) of the chosen photo or the first frame of the video. */
private fun mediaPreview(context: android.content.Context, media: PendingMedia, px: Int = PREVIEW_PX): android.graphics.Bitmap? = runCatching {
    if (media.video) {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(context, media.uri)
            r.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, px, px)
        } finally {
            r.release()
        }
    } else {
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver, media.uri)) { d, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            var sample = 1
            while (longest / (sample * 2) >= px) sample *= 2
            d.setTargetSampleSize(sample)
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
}.getOrNull()

private const val PREVIEW_PX = 720
/** Full-screen preview before sending (still only in memory). */
private const val LARGE_PREVIEW_PX = 1280

/**
 * Attachment from the phone or from Kumo. "From Kumo" = a file already in the encrypted storage
 * (received or sent in another chat): it is forwarded here without ever leaving the storage.
 */
@Composable
fun AttachSourceFlow(
    kind: AttachKind?,
    onClose: () -> Unit,
    onFromPhone: (AttachKind) -> Unit,
    loadImages: suspend () -> List<Message>,
    loadDocuments: suspend () -> List<Message>,
    /** Preview (downscaled photo or video frame), decrypted only in memory. */
    thumbnail: suspend (Message) -> android.graphics.Bitmap?,
    onPick: (Message) -> Unit,
    /** Photos/videos already in Kumo picked together (up to [maxMedia]) with the caption. */
    onPickMany: (List<Message>, String?) -> Unit,
    /** How many photos/videos can be picked from Kumo ([AttachKind.ONCE]: always one). */
    maxMedia: Int = MAX_MEDIA_PICK,
    /** Caption field in the Kumo picker (not for the timed message, which already has its own text). */
    mediaCaption: Boolean = true,
    /** Label of the Kumo picker's confirm button (null = "Send"). */
    confirmText: String? = null,
) {
    var fromKumo by remember(kind) { mutableStateOf(false) }
    if (kind == null) return
    val close = { fromKumo = false; onClose() }
    when {
        !fromKumo -> AttachSourceDialog(
            onPhone = { close(); onFromPhone(kind) },
            onKumo = { fromKumo = true },
            onDismiss = close,
        )
        kind == AttachKind.IMAGE || kind == AttachKind.ONCE -> KumoMediaMultiPicker(
            loadImages = loadImages,
            thumbnail = thumbnail,
            max = if (kind == AttachKind.ONCE) 1 else maxMedia,
            withCaption = mediaCaption && kind != AttachKind.ONCE,
            confirmText = confirmText,
            // Choice first, then dismissal: the receiver can still read the type ([kind]).
            onSend = { list, caption -> onPickMany(list, caption); close() },
            onDismiss = close,
        )
        else -> KumoFilePickerDialog(
            loadFiles = loadDocuments,
            onPick = { m -> onPick(m); close() },
            onDismiss = close,
        )
    }
}

/**
 * Where to attach from: two large buttons (phone / Kumo) with icon and name below, and a small
 * "Cancel". No other text: understated like the rest of the app.
 */
@Composable
private fun AttachSourceDialog(onPhone: () -> Unit, onKumo: () -> Unit, onDismiss: () -> Unit) {
    val title = stringResource(R.string.attach_source_title)
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        androidx.compose.material3.Surface(
            shape = androidx.compose.material3.AlertDialogDefaults.shape,
            color = androidx.compose.material3.AlertDialogDefaults.containerColor,
            tonalElevation = androidx.compose.material3.AlertDialogDefaults.TonalElevation,
            modifier = Modifier.semantics { paneTitle = title },
        ) {
            Column(
                Modifier.padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    SourceTile(com.example.tuio.ui.components.KumoIcons.Smartphone, stringResource(R.string.attach_from_phone), onPhone)
                    SourceTile(com.example.tuio.ui.components.KumoIcons.KumoMark, stringResource(R.string.attach_from_kumo), onKumo)
                }
                Spacer(Modifier.height(14.dp))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** Square button of the "from where" box: large icon and name below. */
@Composable
private fun SourceTile(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp)
    Column(
        Modifier
            .size(116.dp)
            .clip(shape)
            .background(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.05f))
            .border(1.dp, androidx.compose.ui.graphics.Color.White.copy(alpha = 0.10f), shape)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        com.example.tuio.ui.components.KumoIcon(icon, null, 40.dp)
        Spacer(Modifier.height(10.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = com.example.tuio.ui.theme.TextPrimary, maxLines = 1)
    }
}

/** Photos and videos to send at once: at most this many (from the gallery and from Kumo). */
const val MAX_MEDIA_PICK = 10

/**
 * Photos and videos already in Kumo (previews decrypted only in memory): pick up to [max] by
 * tapping them (the number shows the send order), optionally add a caption and send them all
 * together: in the chat they appear grouped. With [max] = 1 a tap changes the choice.
 */
@Composable
private fun KumoMediaMultiPicker(
    loadImages: suspend () -> List<Message>,
    thumbnail: suspend (Message) -> android.graphics.Bitmap?,
    max: Int,
    withCaption: Boolean,
    confirmText: String?,
    onSend: (List<Message>, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val images by produceState<List<Message>?>(null) { value = loadImages() }
    val chosen = remember { androidx.compose.runtime.mutableStateListOf<Message>() }
    var caption by remember { mutableStateOf("") }
    SendScreen(
        title = stringResource(R.string.kumo_media_title),
        onCancel = onDismiss,
        text = if (withCaption) caption else null,
        onText = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
        textHint = stringResource(R.string.caption_hint),
        sendEnabled = chosen.isNotEmpty(),
        sendCount = chosen.size,
        confirmOnly = confirmText != null,
        onSend = { onSend(chosen.toList(), caption.trim().takeIf { withCaption && it.isNotEmpty() }) },
    ) {
            val list = images
            when {
                list == null -> CircularProgressIndicator(color = Color.White)
                list.isEmpty() -> Text(
                    stringResource(R.string.avatar_no_images),
                    color = Color.White.copy(alpha = 0.7f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                else -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (max > 1) Text(stringResource(R.string.pick_up_to, max), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(horizontal = 4.dp))
                    androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                        columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    ) {
                        items(list.size, key = { list[it].id }) { i ->
                            val m = list[i]
                            val order = chosen.indexOf(m)
                            val bmp by produceState<android.graphics.Bitmap?>(null, m.id) {
                                value = thumbnail(m)
                            }
                            Box(
                                Modifier.fillMaxWidth().aspectRatio(1f).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.3f))
                                    .clickable {
                                        when {
                                            order >= 0 -> chosen.remove(m)
                                            max == 1 -> { chosen.clear(); chosen.add(m) }
                                            chosen.size >= max -> android.widget.Toast.makeText(
                                                context, context.resources.getString(R.string.pick_limit, max), android.widget.Toast.LENGTH_SHORT,
                                            ).show()
                                            else -> chosen.add(m)
                                        }
                                    },
                            ) {
                                bmp?.let {
                                    androidx.compose.foundation.Image(
                                        it.asImageBitmap(), contentDescription = m.body,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                }
                                if (m.isVideo) {
                                    com.example.tuio.ui.components.KumoIcon(
                                        com.example.tuio.ui.components.KumoIcons.Video, null, 20.dp,
                                        modifier = Modifier.align(Alignment.BottomStart).padding(5.dp),
                                    )
                                }
                                // Selected: border and order number; not selected: empty circle.
                                Box(
                                    Modifier.align(Alignment.TopEnd).padding(5.dp).size(24.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(if (order >= 0) com.example.tuio.ui.theme.Accent else androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.35f))
                                        .border(2.dp, androidx.compose.ui.graphics.Color.White, androidx.compose.foundation.shape.CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (order >= 0) Text("${order + 1}", color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
    }
}

/** List of documents (and videos) already in Kumo, newest first. */
@Composable
private fun KumoFilePickerDialog(
    loadFiles: suspend () -> List<Message>,
    onPick: (Message) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val files by produceState<List<Message>?>(null) { value = loadFiles() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.kumo_files_title)) },
        text = {
            val list = files
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                list.isEmpty() -> Text(
                    stringResource(R.string.kumo_files_empty),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                else -> LazyColumn(Modifier.heightIn(max = 460.dp)) {
                    items(list, key = { it.id }) { m ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(m) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            com.example.tuio.ui.components.KumoIcon(
                                if (m.isVideo) com.example.tuio.ui.components.KumoIcons.Video else com.example.tuio.ui.components.KumoIcons.Document,
                                null, 28.dp,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    Formatter.formatShortFileSize(context, m.fileSize) + " · " +
                                        DateUtils.formatDateTime(context, m.timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
