package com.example.tuio.ui.chat

import com.example.tuio.ui.settings.noEmoji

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
import androidx.compose.material3.OutlinedButton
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

/** Cosa si sta allegando: un'immagine (galleria) o un documento. */
enum class AttachKind { IMAGE, DOCUMENT }

/**
 * Foto o video scelto (galleria, fotocamera, "visualizza una volta") in attesa della conferma
 * con la scelta della qualità. [captureFile] = copia temporanea della fotocamera da cancellare.
 */
class PendingMedia(
    val uri: android.net.Uri,
    val video: Boolean,
    val viewOnce: Boolean,
    val captureFile: java.io.File? = null,
)

/**
 * Salvataggio di [PendingMedia] (rotazione, o Kumo chiusa da Android mentre era aperta la
 * fotocamera): al ritorno la finestra di invio ricompare invece di perdere la foto.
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

/** Salvataggio della foto/video della fotocamera in attesa (file temporaneo + suo Uri). */
val CaptureSaver: androidx.compose.runtime.saveable.Saver<Pair<java.io.File, android.net.Uri>?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { c -> c?.let { arrayListOf(it.first.path, it.second.toString()) } },
    restore = { v -> (v as? List<*>)?.let { l -> java.io.File(l[0] as String) to android.net.Uri.parse(l[1] as String) } },
)

/**
 * Conferma dell'invio di una foto o un video, con l'anteprima, la didascalia facoltativa e la
 * spunta HD: senza, Kumo invia una copia ridotta (molto più veloce via Tor); con, l'originale.
 * [defaultHd] = impostazione "HD di default". "Visualizza una volta": niente didascalia (resterebbe).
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
        title = { Text(stringResource(if (media.video) R.string.send_media_video else R.string.send_media_photo)) },
        text = {
            // Scorrevole: con la tastiera aperta o su schermi piccoli la didascalia resta raggiungibile.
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

/** Salvataggio della scelta multipla in attesa di conferma (rotazione, Kumo chiusa da Android). */
val UriListSaver: androidx.compose.runtime.saveable.Saver<List<android.net.Uri>?, Any> = androidx.compose.runtime.saveable.Saver(
    save = { l -> l?.let { ArrayList(it.map(android.net.Uri::toString)) } },
    restore = { v -> (v as? List<*>)?.mapNotNull { (it as? String)?.let(android.net.Uri::parse) } },
)

/**
 * Conferma dell'invio di più foto e video insieme: anteprime piccole e la stessa spunta HD della
 * foto singola (vale per tutti). In chat arriveranno raggruppati in un album.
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
                // Didascalia dell'album: compare sotto le foto.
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

/** Anteprima piccola (solo in memoria) della foto o del primo fotogramma del video scelto. */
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
 * Allegato dal telefono o da Kumo. "Da Kumo" = un file già nell'archivio cifrato (ricevuto o
 * inviato in un'altra chat): viene inoltrato qui senza mai uscire dall'archivio.
 */
@Composable
fun AttachSourceFlow(
    kind: AttachKind?,
    onClose: () -> Unit,
    onFromPhone: (AttachKind) -> Unit,
    loadImages: suspend () -> List<Message>,
    loadDocuments: suspend () -> List<Message>,
    onPick: (Message) -> Unit,
    /** Immagini già in Kumo scelte insieme (fino a [MAX_MEDIA_PICK]) con la didascalia. */
    onPickMany: (List<Message>, String?) -> Unit,
) {
    var fromKumo by remember(kind) { mutableStateOf(false) }
    if (kind == null) return
    val close = { fromKumo = false; onClose() }
    when {
        !fromKumo -> AlertDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.attach_source_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { close(); onFromPhone(kind) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.attach_from_phone).noEmoji())
                    }
                    OutlinedButton(onClick = { fromKumo = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.attach_from_kumo).noEmoji())
                    }
                    Text(stringResource(R.string.attach_from_kumo_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) } },
        )
        kind == AttachKind.IMAGE -> KumoMediaMultiPicker(
            loadImages = loadImages,
            onSend = { list, caption -> close(); onPickMany(list, caption) },
            onDismiss = close,
        )
        else -> KumoFilePickerDialog(
            loadFiles = loadDocuments,
            onPick = { m -> close(); onPick(m) },
            onDismiss = close,
        )
    }
}

/** Foto e video da inviare in una volta sola: al massimo tanti (dalla galleria e da Kumo). */
const val MAX_MEDIA_PICK = 10

/**
 * Immagini già in Kumo (anteprime decifrate solo in memoria): se ne scelgono fino a
 * [MAX_MEDIA_PICK] toccandole (il numero indica l'ordine di invio), si aggiunge se si vuole una
 * didascalia e si inviano tutte insieme: in chat compaiono raggruppate.
 */
@Composable
private fun KumoMediaMultiPicker(
    loadImages: suspend () -> List<Message>,
    onSend: (List<Message>, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val images by produceState<List<Message>?>(null) { value = loadImages() }
    val chosen = remember { androidx.compose.runtime.mutableStateListOf<Message>() }
    var caption by remember { mutableStateOf("") }
    val store = com.example.tuio.ui.components.appContainer().attachments
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.avatar_from_kumo).noEmoji()) },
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
                    Text(stringResource(R.string.pick_up_to, MAX_MEDIA_PICK), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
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
                                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.thumbnail(m.storageKey, 240) }
                            }
                            Box(
                                Modifier.fillMaxWidth().aspectRatio(1f).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.3f))
                                    .clickable {
                                        when {
                                            order >= 0 -> chosen.remove(m)
                                            chosen.size >= MAX_MEDIA_PICK -> android.widget.Toast.makeText(
                                                context, context.resources.getString(R.string.pick_limit, MAX_MEDIA_PICK), android.widget.Toast.LENGTH_SHORT,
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
                                // Scelta: bordo e numero d'ordine; non scelta: cerchio vuoto.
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
                    androidx.compose.material3.OutlinedTextField(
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
            TextButton(enabled = chosen.isNotEmpty(), onClick = { onSend(chosen.toList(), caption.trim().takeIf { it.isNotEmpty() }) }) {
                Text(if (chosen.isEmpty()) stringResource(R.string.chat_send) else stringResource(R.string.send_count, chosen.size))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Elenco dei documenti (e video) già in Kumo, i più recenti per primi. */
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
