package com.example.tuio.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.DISAPPEAR_OPTIONS
import com.example.tuio.data.GroupManager
import com.example.tuio.data.MessageState
import com.example.tuio.data.PollView
import com.example.tuio.data.Polls
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.TextPrimary
import com.example.tuio.ui.theme.TextSecondary

// ============================================================================ Messaggi a tempo

/** Nome di una durata dei messaggi a tempo ("1 giorno"...). */
@Composable
fun timerLabel(ms: Long): String = when (ms) {
    60_000L -> stringResource(R.string.timer_1m)
    300_000L -> stringResource(R.string.timer_5m)
    3_600_000L -> stringResource(R.string.timer_1h)
    86_400_000L -> stringResource(R.string.timer_1d)
    7 * 86_400_000L -> stringResource(R.string.timer_1w)
    28 * 86_400_000L -> stringResource(R.string.timer_4w)
    else -> {
        val minutes = ms / 60_000
        val hours = minutes / 60
        when {
            hours < 1 -> "${minutes.coerceAtLeast(1)} min"
            hours < 48 -> "$hours h"
            else -> "${hours / 24} d"
        }
    }
}

/** Durata proposta all'apertura del riquadro: 1 ora. */
private val DEFAULT_TIMED_MS = DISAPPEAR_OPTIONS[2]

/** Foto o video allegato al messaggio a tempo: dal telefono o già in Kumo. */
sealed interface TimedItem {
    val isVideo: Boolean
    data class Phone(val uri: android.net.Uri, override val isVideo: Boolean) : TimedItem
    data class Kumo(val message: com.example.tuio.data.Message) : TimedItem {
        override val isVideo get() = message.isVideo
    }
}

/** Miniatura di un allegato del messaggio a tempo (decodificata solo in memoria), con la "x". */
@Composable
private fun TimedThumb(
    item: TimedItem,
    thumbnail: suspend (com.example.tuio.data.Message) -> android.graphics.Bitmap?,
    size: androidx.compose.ui.unit.Dp,
    onRemove: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preview by produceState<android.graphics.Bitmap?>(null, item) {
        value = when (item) {
            is TimedItem.Kumo -> thumbnail(item.message)
            is TimedItem.Phone -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                smallMediaPreview(context, item.uri, item.isVideo)
            }
        }
    }
    Box(
        Modifier.size(size).clip(RoundedCornerShape(12.dp))
            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.3f)),
    ) {
        preview?.let {
            androidx.compose.foundation.Image(
                it.asImageBitmap(), null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        }
        if (item.isVideo) {
            com.example.tuio.ui.components.KumoIcon(
                com.example.tuio.ui.components.KumoIcons.Video, null, 18.dp,
                Modifier.align(Alignment.BottomStart).padding(6.dp),
            )
        }
        Box(
            Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp).clip(CircleShape)
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Close, stringResource(R.string.timed_remove_attachment), Modifier.size(15.dp), tint = TextPrimary)
        }
    }
}

/**
 * Graffetta → Messaggio a tempo, riquadro essenziale: lo spazio per il messaggio, e in basso il
 * pulsante per allegare foto o video (fino a [MAX_MEDIA_PICK], dal telefono o da Kumo), il piccolo
 * selettore della durata (DALLA LETTURA) e l'invio. Più foto/video si vedono raggruppati e hanno
 * un solo timer, che parte quando si legge il primo. Dopo quel tempo messaggio e allegati
 * spariscono per sempre da tutti i telefoni. Niente file: si leggono con altre app, che potrebbero
 * tenerne una copia. [onSend] riceve testo (con allegati diventa la didascalia), allegati in
 * ordine e durata.
 */
@Composable
fun TimedMessageDialog(
    onSend: (text: String, items: List<TimedItem>, ms: Long) -> Unit,
    onDismiss: () -> Unit,
    loadMedia: suspend () -> List<com.example.tuio.data.Message>,
    thumbnail: suspend (com.example.tuio.data.Message) -> android.graphics.Bitmap?,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    val items = remember { mutableStateListOf<TimedItem>() }
    var duration by rememberSaveable { mutableStateOf(DEFAULT_TIMED_MS) }
    var source by remember { mutableStateOf<AttachKind?>(null) }
    val room = MAX_MEDIA_PICK - items.size
    val limitToast = {
        android.widget.Toast.makeText(
            context, context.resources.getString(R.string.pick_limit, MAX_MEDIA_PICK), android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
    val pickMedia = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(MAX_MEDIA_PICK),
    ) { uris ->
        val free = MAX_MEDIA_PICK - items.size
        if (uris.size > free) limitToast()
        uris.take(free).forEach { uri ->
            if (items.none { it is TimedItem.Phone && it.uri == uri }) {
                items += TimedItem.Phone(uri, context.contentResolver.getType(uri)?.startsWith("video/") == true)
            }
        }
    }
    // Come per gli altri allegati: telefono o Kumo (solo foto e video).
    AttachSourceFlow(
        kind = source,
        onClose = { source = null },
        onFromPhone = {
            pickMedia.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        },
        loadImages = loadMedia,
        loadDocuments = { emptyList() },
        thumbnail = thumbnail,
        onPick = {},
        onPickMany = { list, _ ->
            list.forEach { m ->
                if (items.size < MAX_MEDIA_PICK && items.none { it is TimedItem.Kumo && it.message.id == m.id }) items += TimedItem.Kumo(m)
            }
        },
        maxMedia = room.coerceAtLeast(1),
        mediaCaption = false,
        confirmText = stringResource(android.R.string.ok),
    )
    val hasAttachment = items.isNotEmpty()
    val maxChars = if (!hasAttachment) com.example.tuio.data.TuIoRepository.MAX_TEXT_CHARS else com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS
    val canSend = text.isNotBlank() || hasAttachment
    val title = stringResource(R.string.timed_title)
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = androidx.compose.material3.AlertDialogDefaults.shape,
            color = androidx.compose.material3.AlertDialogDefaults.containerColor,
            tonalElevation = androidx.compose.material3.AlertDialogDefaults.TonalElevation,
            modifier = Modifier.semantics { paneTitle = title },
        ) {
            Column(Modifier.padding(16.dp)) {
                // Allegati scelti: miniature in fila (si scorre), ognuna con la "x" per toglierla.
                if (items.isNotEmpty()) {
                    androidx.compose.foundation.lazy.LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    ) {
                        items(items.size, key = { i -> items[i].let { if (it is TimedItem.Kumo) "k${it.message.id}" else "p${(it as TimedItem.Phone).uri}" } }) { i ->
                            val item = items[i]
                            TimedThumb(item, thumbnail, size = if (items.size == 1) 96.dp else 76.dp) { items.remove(item) }
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(maxChars) },
                    placeholder = { Text(stringResource(if (!hasAttachment) R.string.timed_hint else R.string.caption_hint), color = TextSecondary) },
                    minLines = 4,
                    maxLines = 8,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    // Allega foto o video (fino a MAX_MEDIA_PICK in tutto).
                    IconButton(onClick = { if (room > 0) source = AttachKind.IMAGE else limitToast() }) {
                        com.example.tuio.ui.components.KumoIcon(
                            com.example.tuio.ui.components.KumoIcons.Gallery, stringResource(R.string.timed_add_media), 24.dp,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    // Durata (dalla lettura): piccolo selettore a tendina.
                    var durationMenu by remember { mutableStateOf(false) }
                    val durationLabel = stringResource(R.string.timed_duration)
                    Box {
                        Surface(
                            onClick = { durationMenu = true },
                            shape = RoundedCornerShape(50),
                            color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.07f),
                            modifier = Modifier.semantics { contentDescription = durationLabel },
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Timer, null, 18.dp)
                                Spacer(Modifier.width(6.dp))
                                Text(timerLabel(duration), style = MaterialTheme.typography.labelLarge, color = TextPrimary, maxLines = 1)
                            }
                        }
                        androidx.compose.material3.DropdownMenu(expanded = durationMenu, onDismissRequest = { durationMenu = false }) {
                            DISAPPEAR_OPTIONS.forEach { ms ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(timerLabel(ms)) },
                                    onClick = { duration = ms; durationMenu = false },
                                    trailingIcon = if (ms == duration) ({ Icon(Icons.Default.Check, null, tint = Accent) }) else null,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    // Invia: il pulsante tondo come nella chat.
                    Box(
                        Modifier.size(48.dp).clip(CircleShape)
                            .background(
                                if (canSend) com.example.tuio.ui.components.KumoIcons.ActionGradient
                                else androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.12f)),
                            )
                            .clickable(enabled = canSend, role = androidx.compose.ui.semantics.Role.Button) {
                                onSend(text.trim(), items.toList(), duration)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        com.example.tuio.ui.components.KumoIcon(
                            com.example.tuio.ui.components.KumoIcons.SendPlane, stringResource(R.string.chat_send), 22.dp,
                            Modifier.alpha(if (canSend) 1f else 0.4f),
                        )
                    }
                }
            }
        }
    }
}

// ============================================================================ Silenzia

@Composable
fun MuteDialog(onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    val hour = 3_600_000L
    val options = listOf(
        R.string.mute_8h to { System.currentTimeMillis() + 8 * hour },
        R.string.mute_1w to { System.currentTimeMillis() + 7 * 24 * hour },
        R.string.mute_always to { Long.MAX_VALUE },
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mute_title)) },
        text = {
            Column {
                Text(stringResource(R.string.mute_text), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                options.forEach { (label, until) ->
                    Text(
                        stringResource(label),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { onPick(until()) }.padding(vertical = 12.dp, horizontal = 8.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

// ============================================================================ Messaggio fissato

@Composable
fun PinnedBar(text: String, onClick: () -> Unit, onRemove: (() -> Unit)?) {
    Surface(color = Bar) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(3.dp).height(32.dp).background(Accent))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Pin, null, 14.dp)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.pinned_label), color = Accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                }
                Text(text, color = TextPrimary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onRemove != null) {
                IconButton(onClick = onRemove) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.pinned_remove), tint = TextSecondary)
                }
            }
        }
    }
}

// ============================================================================ Ricerca nella chat

@Composable
fun ChatSearchBar(
    query: String,
    onQuery: (String) -> Unit,
    position: Int,
    total: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Surface(color = Bar) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back)) }
            TextField(
                value = query,
                onValueChange = { onQuery(it.take(100)) },
                placeholder = { Text(stringResource(R.string.search_hint), color = TextSecondary) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = Accent,
                ),
                modifier = Modifier.weight(1f).focusRequester(focus),
            )
            if (query.isNotBlank()) {
                Text(
                    if (total == 0) stringResource(R.string.search_none) else stringResource(R.string.search_count, position + 1, total),
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary,
                )
            }
            // Risultati dal più recente: ▲ va indietro nel tempo, ▼ avanti.
            TextButton(onClick = onPrev, enabled = total > 0) { Text("▲") }
            TextButton(onClick = onNext, enabled = total > 0) { Text("▼") }
        }
    }
}

// ============================================================================ Sondaggi

@Composable
fun PollDialog(onSend: (String, List<String>, Boolean) -> Unit, onDismiss: () -> Unit) {
    var question by rememberSaveable { mutableStateOf("") }
    val options = remember { mutableStateListOf("", "") }
    var multi by rememberSaveable { mutableStateOf(false) }
    val valid = question.isNotBlank() && options.count { it.isNotBlank() } >= Polls.MIN_OPTIONS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.poll_title)) },
        text = {
            SecureDialogWindow()
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it.replace('\n', ' ').take(Polls.MAX_QUESTION) },
                    label = { Text(stringResource(R.string.poll_question)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                options.forEachIndexed { i, opt ->
                    OutlinedTextField(
                        value = opt,
                        onValueChange = { options[i] = it.replace('\n', ' ').take(Polls.MAX_OPTION) },
                        label = { Text(stringResource(R.string.poll_option, i + 1)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (options.size < Polls.MAX_OPTIONS) {
                    TextButton(onClick = { options.add("") }) { Text(stringResource(R.string.poll_add_option)) }
                }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { multi = !multi },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = multi, onCheckedChange = { multi = it })
                    Text(stringResource(R.string.poll_multi))
                }
                Text(stringResource(R.string.poll_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onSend(question, options.toList(), multi) }) { Text(stringResource(R.string.poll_send)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Sondaggio nella bolla: domanda, opzioni con barra dei voti e chi ha votato. Tocca per votare. */
@Composable
fun PollContent(view: PollView, you: String, canVote: Boolean, onVote: (Set<Int>) -> Unit) {
    val poll = view.poll
    Column(Modifier.widthIn(min = 230.dp, max = 300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(poll.question, color = TextPrimary, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
        Text(
            stringResource(if (poll.multi) R.string.poll_hint_multi else R.string.poll_hint_single),
            color = TextPrimary.copy(alpha = 0.6f),
            style = MaterialTheme.typography.labelSmall,
        )
        val max = (0 until poll.options.size).maxOfOrNull { count(view, it) }?.coerceAtLeast(1) ?: 1
        poll.options.forEachIndexed { i, option ->
            val chosen = i in view.mine
            val n = count(view, i)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = canVote) {
                        val next = when {
                            poll.multi && chosen -> view.mine - i
                            poll.multi -> view.mine + i
                            chosen -> emptySet() // un secondo tocco toglie il voto
                            else -> setOf(i)
                        }
                        onVote(next)
                    }
                    .padding(vertical = 4.dp, horizontal = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            poll.multi -> if (chosen) "☑" else "☐"
                            else -> if (chosen) "◉" else "○"
                        },
                        color = if (chosen) Accent else TextPrimary.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(option, color = TextPrimary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("$n", color = TextPrimary.copy(alpha = 0.7f), style = MaterialTheme.typography.labelMedium)
                }
                LinearProgressIndicator(
                    progress = { n.toFloat() / max },
                    color = Accent,
                    trackColor = Color.Black.copy(alpha = 0.25f),
                    modifier = Modifier.fillMaxWidth().padding(start = 26.dp, top = 3.dp).height(4.dp),
                )
                val names = (if (chosen) listOf(you) else emptyList()) + view.voters[i]
                if (names.isNotEmpty()) {
                    Text(
                        names.joinToString(", "),
                        color = TextPrimary.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                    )
                }
            }
        }
        Text(
            pluralStringResource(R.plurals.poll_votes, view.totalVoters, view.totalVoters),
            color = TextPrimary.copy(alpha = 0.6f),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

private fun count(view: PollView, i: Int) = view.voters[i].size + if (i in view.mine) 1 else 0

// ============================================================================ Info messaggio

/**
 * Dati della finestra "Info" di un mio messaggio: quando è partito e, in una chat singola, quando
 * è stato consegnato e letto; in un gruppo, per ogni membro ([members]) stato e ora.
 */
class MessageInfoData(
    val sent: Long?,
    val delivered: Long?,
    val read: Long?,
    val members: List<GroupManager.DeliveryInfo>?,
)

/** Ora di un evento: solo l'ora se è oggi, altrimenti anche il giorno. */
private fun infoTime(context: android.content.Context, ms: Long): String =
    android.text.format.DateUtils.formatDateTime(
        context, ms,
        android.text.format.DateUtils.FORMAT_SHOW_TIME or
            if (android.text.format.DateUtils.isToday(ms)) 0
            else android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH,
    )

/**
 * Info di un mio messaggio (qualunque tipo: testo, foto, video, file, vocale). [contactName] =
 * nome del contatto in una chat singola (per la nota sulle conferme di lettura).
 */
@Composable
fun MessageInfoDialog(contactName: String?, load: suspend () -> MessageInfoData, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val info by produceState<MessageInfoData?>(null) { value = load() }
    val notYet = stringResource(R.string.msg_info_not_yet)
    val time: (Long?) -> String = { ms -> ms?.let { infoTime(context, it) } ?: notYet }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.msg_info_title)) },
        text = {
            val data = info
            if (data == null) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
            } else {
                Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    InfoLine(stringResource(R.string.msg_info_sent_at), time(data.sent))
                    val list = data.members
                    if (list == null) {
                        // Chat singola: consegna e lettura con l'ora.
                        InfoLine(stringResource(R.string.msg_info_delivered_at), time(data.delivered))
                        InfoLine(stringResource(R.string.msg_info_read_at), time(data.read))
                        Text(stringResource(R.string.msg_info_note_private, contactName.orEmpty()), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    } else {
                        // Gruppo: chi l'ha letto, chi l'ha ricevuto (con l'ora), a chi è partito, chi aspetta.
                        val sections = listOf(
                            Triple(R.string.msg_info_read, list.filter { it.state == MessageState.READ }) { d: GroupManager.DeliveryInfo -> d.readAt },
                            Triple(R.string.msg_info_delivered, list.filter { it.state == MessageState.DELIVERED }) { d: GroupManager.DeliveryInfo -> d.deliveredAt },
                            Triple(R.string.msg_info_sent, list.filter { it.state == MessageState.SENT }) { _: GroupManager.DeliveryInfo -> null },
                            Triple(R.string.msg_info_waiting, list.filter { it.state == MessageState.QUEUED }) { _: GroupManager.DeliveryInfo -> null },
                        )
                        sections.filter { it.second.isNotEmpty() }.forEach { (title, people, at) ->
                            Column {
                                Text(stringResource(title), color = Accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                people.forEach { d ->
                                    val whenText = at(d)?.let { " · " + infoTime(context, it) }.orEmpty()
                                    Text(d.name + whenText, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp, top = 2.dp))
                                }
                            }
                        }
                        Text(stringResource(R.string.msg_info_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

// ============================================================================ Visualizza una volta

/**
 * Foto/video "visualizza una volta" nella bolla: nessuna anteprima. Chi lo riceve lo apre una
 * volta (dentro Kumo, senza salva/inoltra/apri con); chi lo ha inviato non può riaprirlo.
 * Una volta visto resta solo l'indicazione "visualizzata · rimossa dalla chat": a chi l'ha
 * inviato si ricorda che l'originale sul suo telefono non è stato toccato.
 * [state] = Message.viewOnce (1 da aprire, 2 rimosso, 3 mio e visto da chi l'ha ricevuto).
 */
@Composable
fun ViewOnceCard(video: Boolean, outgoing: Boolean, state: Int, ready: Boolean, onOpen: () -> Unit) {
    val removed = state != 1
    val enabled = !outgoing && !removed && ready
    val title = when {
        !removed -> stringResource(if (video) R.string.view_once_video else R.string.view_once_photo)
        // Mio, scaduto senza conferma di apertura (chi l'ha ricevuto ha spento le conferme di lettura).
        outgoing && state == 2 -> stringResource(R.string.view_once_gone)
        else -> stringResource(if (video) R.string.view_once_viewed_video else R.string.view_once_viewed_photo)
    }
    val subtitle = when {
        !removed -> stringResource(if (outgoing) R.string.view_once_sent else R.string.view_once_tap)
        outgoing -> stringResource(R.string.view_once_original_kept)
        else -> null
    }
    if (outgoing) {
        // Chi l'ha inviato: solo una riga piccola con il simbolo "una volta" (①), niente anteprima.
        Row(Modifier.widthIn(max = 260.dp).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            com.example.tuio.ui.components.KumoIcon(
                com.example.tuio.ui.components.KumoIcons.ViewOnce, null, 22.dp,
                Modifier.graphicsLayer { alpha = if (removed) 0.45f else 1f },
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    title.removePrefix("👁 "),
                    color = TextPrimary.copy(alpha = if (removed) 0.75f else 0.9f),
                    style = MaterialTheme.typography.bodySmall,
                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                )
                if (removed && subtitle != null) {
                    Text(subtitle, color = TextPrimary.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        return
    }
    Surface(
        color = Color.Black.copy(alpha = 0.25f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.width(250.dp).clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, onClick = onOpen),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            com.example.tuio.ui.components.KumoIcon(
                if (removed) com.example.tuio.ui.components.KumoIcons.Check
                else if (video) com.example.tuio.ui.components.KumoIcons.Video
                else com.example.tuio.ui.components.KumoIcons.ViewOnce,
                null, 40.dp,
                Modifier.graphicsLayer { alpha = if (enabled || removed) 1f else 0.5f },
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = if (removed) TextPrimary.copy(alpha = 0.75f) else TextPrimary,
                    fontWeight = FontWeight.Medium,
                    fontStyle = if (removed) androidx.compose.ui.text.font.FontStyle.Italic else null,
                )
                if (subtitle != null) {
                    Text(subtitle, color = TextPrimary.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

