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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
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
 * Confirmation for sending a photo or video, with preview, optional caption and the HD checkbox:
 * without it Kumo sends a downscaled copy (much faster over Tor); with it, the original.
 * [defaultHd] = "HD by default" setting. "View once": no caption (it would remain).
 */
@Composable
fun SendMediaDialog(media: PendingMedia, defaultHd: Boolean, onSend: (hd: Boolean, caption: String?) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var hd by remember(media) { mutableStateOf(defaultHd) }
    var caption by androidx.compose.runtime.saveable.rememberSaveable(media.uri.toString()) { mutableStateOf("") }
    val preview by produceState<android.graphics.Bitmap?>(null, media) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { mediaPreview(context, media) }
    }
    AlertDialog(
        onDismissRequest = onCancel,
        // View once: the title says so, so it is not mistaken for a normal send.
        title = {
            Text(stringResource(when {
                media.viewOnce && media.video -> R.string.view_once_video
                media.viewOnce -> R.string.view_once_photo
                media.video -> R.string.send_media_video
                else -> R.string.send_media_photo
            }))
        },
        text = {
            // Scrollable: with the keyboard open or on small screens the caption stays reachable.
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = preview
                    if (bmp != null) {
                        androidx.compose.foundation.Image(
                            bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                        )
                        if (media.video) Text("▶", style = MaterialTheme.typography.displaySmall)
                    } else {
                        com.example.tuio.ui.components.KumoIcon(
                            if (media.video) com.example.tuio.ui.components.KumoIcons.Video else com.example.tuio.ui.components.KumoIcons.Gallery,
                            null, 48.dp,
                        )
                    }
                }
                if (!media.viewOnce) {
                    androidx.compose.material3.OutlinedTextField(
                        value = caption,
                        onValueChange = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
                        label = { Text(stringResource(R.string.caption_hint)) },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().clickable { hd = !hd },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(checked = hd, onCheckedChange = { hd = it })
                    Text(stringResource(R.string.send_media_hd), fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                }
                Text(stringResource(R.string.send_media_hd_hint), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = { TextButton(onClick = { onSend(hd, caption.trim().takeIf { it.isNotEmpty() && !media.viewOnce }) }) { Text(stringResource(R.string.chat_send)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Saver for the multiple selection awaiting confirmation (rotation, Kumo killed by Android). */
val UriListSaver: androidx.compose.runtime.saveable.Saver<List<android.net.Uri>?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { l -> l?.let { ArrayList(it.map(android.net.Uri::toString)) } },
    restore = { v -> (v as? List<*>)?.mapNotNull { (it as? String)?.let(android.net.Uri::parse) } },
)

/**
 * Confirmation for sending several photos and videos together: small previews and the same HD
 * checkbox as for a single photo (applies to all). In the chat they arrive grouped in an album.
 */
@Composable
fun SendAlbumDialog(uris: List<android.net.Uri>, defaultHd: Boolean, onSend: (hd: Boolean, caption: String?) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var hd by remember(uris) { mutableStateOf(defaultHd) }
    var caption by androidx.compose.runtime.saveable.rememberSaveable(uris.firstOrNull()?.toString()) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(androidx.compose.ui.res.pluralStringResource(R.plurals.send_album_title, uris.size, uris.size)) },
        text = {
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                ) {
                    items(uris.size) { i ->
                        val uri = uris[i]
                        val isVideo = remember(uri) { context.contentResolver.getType(uri)?.startsWith("video/") == true }
                        val bmp by produceState<android.graphics.Bitmap?>(null, uri) {
                            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                mediaPreview(context, PendingMedia(uri, isVideo, viewOnce = false), SMALL_PREVIEW_PX)
                            }
                        }
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(1f).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.3f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            bmp?.let {
                                androidx.compose.foundation.Image(
                                    it.asImageBitmap(), contentDescription = null,
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                    modifier = Modifier.matchParentSize(),
                                )
                            }
                            if (isVideo) Text("▶", color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
                // Album caption: shown under the photos.
                androidx.compose.material3.OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
                    label = { Text(stringResource(R.string.caption_hint)) },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().clickable { hd = !hd },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(checked = hd, onCheckedChange = { hd = it })
                    Text(stringResource(R.string.send_media_hd), fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                }
                Text(stringResource(R.string.send_media_hd_hint), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = { TextButton(onClick = { onSend(hd, caption.trim().takeIf { it.isNotEmpty() }) }) { Text(stringResource(R.string.chat_send)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) } },
    )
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.kumo_media_title)) },
        text = {
            val list = images
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                list.isEmpty() -> Text(
                    stringResource(R.string.avatar_no_images),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                else -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (max > 1) Text(stringResource(R.string.pick_up_to, max), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                        columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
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
                    if (withCaption) androidx.compose.material3.OutlinedTextField(
                        value = caption,
                        onValueChange = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
                        label = { Text(stringResource(R.string.caption_hint)) },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = chosen.isNotEmpty(),
                onClick = { onSend(chosen.toList(), caption.trim().takeIf { withCaption && it.isNotEmpty() }) },
            ) {
                Text(
                    when {
                        confirmText != null -> confirmText
                        chosen.size > 1 -> stringResource(R.string.send_count, chosen.size)
                        else -> stringResource(R.string.chat_send)
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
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
