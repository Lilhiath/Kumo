package com.example.tuio.ui.contacts

import com.example.tuio.ui.settings.noEmoji

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.ContactField
import com.example.tuio.data.Message
import com.example.tuio.ui.components.appContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Ritaglio della foto profilo (contatto o gruppo): l'immagine si sposta trascinandola e si
 * ingrandisce con due dita; ciò che sta nel cerchio diventa la foto. L'immagine copre sempre
 * tutto il cerchio (niente bordi vuoti). [onCrop] riceve il ritaglio quadrato.
 */
@Composable
fun AvatarCropDialog(source: Bitmap, onCrop: (Bitmap) -> Unit, onDismiss: () -> Unit) {
    val image = remember(source) { source.asImageBitmap() }
    val bw = source.width.toFloat()
    val bh = source.height.toFloat()
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Color.Black) {
            Column(Modifier.fillMaxSize().padding(vertical = 16.dp)) {
                Text(
                    stringResource(R.string.avatar_crop_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                Text(
                    stringResource(R.string.avatar_crop_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val w = constraints.maxWidth.toFloat()
                    val h = constraints.maxHeight.toFloat()
                    // Cerchio al centro; l'immagine parte "a riempimento" del cerchio, centrata.
                    val d = minOf(w, h) * 0.86f
                    val cx = w / 2
                    val cy = h / 2
                    val minScale = d / minOf(bw, bh)
                    var scale by remember(w, h) { androidx.compose.runtime.mutableFloatStateOf(minScale) }
                    var offset by remember(w, h) {
                        mutableStateOf(androidx.compose.ui.geometry.Offset(cx - bw * minScale / 2, cy - bh * minScale / 2))
                    }
                    // Il cerchio deve restare sempre coperto dall'immagine. Se su un asse l'immagine
                    // è grande quanto il cerchio (foto piccole o quadrate: per arrotondamento il
                    // minimo può superare il massimo di un soffio) resta centrata: coerceIn con
                    // limiti invertiti lancerebbe un'eccezione e farebbe chiudere l'app.
                    fun clamp(s: Float, o: androidx.compose.ui.geometry.Offset) = androidx.compose.ui.geometry.Offset(
                        cropAxis(o.x, cx, d, bw * s),
                        cropAxis(o.y, cy, d, bh * s),
                    )
                    androidx.compose.foundation.Canvas(
                        Modifier.fillMaxSize().pointerInput(w, h) {
                            detectTransformGestures { centroid, pan, zoom, _ ->
                                val newScale = (scale * zoom).coerceIn(minScale, minScale * MAX_CROP_ZOOM)
                                val f = newScale / scale
                                // Zoom attorno al punto tra le dita, poi lo spostamento.
                                val zoomed = androidx.compose.ui.geometry.Offset(
                                    centroid.x - (centroid.x - offset.x) * f,
                                    centroid.y - (centroid.y - offset.y) * f,
                                )
                                scale = newScale
                                offset = clamp(newScale, zoomed + pan)
                            }
                        },
                    ) {
                        drawImage(
                            image,
                            dstOffset = androidx.compose.ui.unit.IntOffset(offset.x.toInt(), offset.y.toInt()),
                            dstSize = androidx.compose.ui.unit.IntSize((bw * scale).toInt(), (bh * scale).toInt()),
                        )
                        // Fuori dal cerchio: scurito.
                        val circle = androidx.compose.ui.geometry.Rect(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2)
                        val mask = androidx.compose.ui.graphics.Path().apply {
                            fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
                            addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
                            addOval(circle)
                        }
                        drawPath(mask, Color.Black.copy(alpha = 0.62f))
                        drawCircle(
                            Color.White.copy(alpha = 0.9f), radius = d / 2, center = circle.center,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()),
                        )
                    }
                    // Conferma qui dentro: servono scala e posizione attuali per calcolare il ritaglio.
                    Row(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Color.White) }
                        androidx.compose.material3.Button(onClick = {
                            // Dal cerchio sullo schermo al quadrato nei pixel dell'immagine.
                            val side = (d / scale).toInt().coerceIn(1, minOf(source.width, source.height))
                            val left = ((cx - d / 2 - offset.x) / scale).toInt().coerceIn(0, source.width - side)
                            val top = ((cy - d / 2 - offset.y) / scale).toInt().coerceIn(0, source.height - side)
                            onCrop(Bitmap.createBitmap(source, left, top, side, side))
                        }) { Text(stringResource(R.string.avatar_crop_done)) }
                    }
                }
            }
        }
    }
}

/** Ingrandimento massimo nel ritaglio (rispetto all'immagine che riempie il cerchio). */
private const val MAX_CROP_ZOOM = 6f

/**
 * Posizione (bordo sinistro o superiore) dell'immagine lunga [len] su un asse, perché copra
 * sempre il cerchio di diametro [d] centrato in [c]. Se l'immagine non è più grande del cerchio
 * (anche solo per arrotondamento) resta centrata, invece di chiamare coerceIn con limiti invertiti.
 */
internal fun cropAxis(o: Float, c: Float, d: Float, len: Float): Float {
    val lo = c + d / 2 - len
    val hi = c - d / 2
    return if (lo >= hi) (lo + hi) / 2 else o.coerceIn(lo, hi)
}

/**
 * Scelta della foto di un contatto: da un'immagine già in Kumo o importata dal telefono.
 * Resta solo su questo telefono: il contatto non la riceve mai.
 */
@Composable
fun AvatarOptionsDialog(
    hasAvatar: Boolean,
    onFromKumo: () -> Unit,
    onFromPhone: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
    /** Scatto con la fotocamera (null = opzione non mostrata). */
    onCamera: (() -> Unit)? = null,
    /** Nota sotto il titolo (di default: la foto resta solo su questo telefono). */
    note: String? = null,
    /** Titolo (di default: foto del contatto). */
    title: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title ?: stringResource(R.string.avatar_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(note ?: stringResource(R.string.avatar_private_note), style = MaterialTheme.typography.bodySmall)
                if (onCamera != null) {
                    OutlinedButton(onClick = onCamera, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.avatar_take_photo).noEmoji())
                    }
                }
                OutlinedButton(onClick = onFromKumo, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.avatar_from_kumo).noEmoji())
                }
                OutlinedButton(onClick = onFromPhone, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.avatar_from_phone).noEmoji())
                }
                if (hasAvatar) {
                    TextButton(onClick = onRemove, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.avatar_remove), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Griglia di tutte le immagini presenti in Kumo (chat e Cassaforte), decifrate solo in memoria. */
@Composable
fun KumoImagePickerDialog(
    loadImages: suspend () -> List<Message>,
    onPick: (Message) -> Unit,
    onDismiss: () -> Unit,
) {
    val images by produceState<List<Message>?>(null) { value = loadImages() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.avatar_from_kumo).noEmoji()) },
        text = {
            val list = images
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                list.isEmpty() -> Text(
                    stringResource(R.string.avatar_no_images),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.heightIn(max = 460.dp),
                ) {
                    items(list, key = { it.id }) { m -> ImageTile(m) { onPick(m) } }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun ImageTile(m: Message, onClick: () -> Unit) {
    val store = appContainer().attachments
    val bmp by produceState<Bitmap?>(null, m.id) {
        value = withContext(Dispatchers.IO) { store.thumbnail(m.storageKey, 240) }
    }
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.3f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        bmp?.let {
            Image(it.asImageBitmap(), contentDescription = m.body, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

/**
 * Le mie info sul contatto (compleanno, indirizzo, note...): solo su questo telefono, mai
 * inviate. Il testo non è selezionabile/copiabile e le schermate sono protette da screenshot.
 */
@Composable
fun ExtraInfoCard(fields: List<ContactField>, onChange: (List<ContactField>) -> Unit) {
    // Campo in modifica: indice (-1 = nuovo) e contenuto.
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.extra_title), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.extra_private_note), style = MaterialTheme.typography.bodySmall)
            fields.forEachIndexed { i, f ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { editing = i }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        if (f.label.isNotBlank()) {
                            Text(f.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(f.value, style = MaterialTheme.typography.bodyMedium)
                    }
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = stringResource(R.string.extra_edit),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            TextButton(onClick = { editing = -1 }) { Text(stringResource(R.string.extra_add)) }
        }
    }

    editing?.let { index ->
        val current = fields.getOrNull(index)
        ExtraFieldDialog(
            initial = current ?: ContactField("", ""),
            canDelete = current != null,
            onDismiss = { editing = null },
            onDelete = {
                onChange(fields.filterIndexed { i, _ -> i != index })
                editing = null
            },
            onSave = { field ->
                onChange(if (current == null) fields + field else fields.mapIndexed { i, f -> if (i == index) field else f })
                editing = null
            },
        )
    }
}

@Composable
private fun ExtraFieldDialog(
    initial: ContactField,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (ContactField) -> Unit,
) {
    var label by rememberSaveable { mutableStateOf(initial.label) }
    var value by rememberSaveable { mutableStateOf(initial.value) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (canDelete) R.string.extra_edit else R.string.extra_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(40) },
                    label = { Text(stringResource(R.string.extra_label)) },
                    placeholder = { Text(stringResource(R.string.extra_label_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it.take(1000) },
                    label = { Text(stringResource(R.string.extra_value)) },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (canDelete) {
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = label.isNotBlank() || value.isNotBlank(),
                onClick = { onSave(ContactField(label.trim(), value.trim())) },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
