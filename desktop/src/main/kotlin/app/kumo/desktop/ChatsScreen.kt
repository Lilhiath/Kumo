package app.kumo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import app.kumo.desktop.link.Notice
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kumo.desktop.link.ChatItem
import app.kumo.desktop.link.MsgItem
import app.kumo.desktop.link.PhoneLink
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import com.example.tuio.link.LinkProtocol
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

internal val Online = Color(0xFF4CAF50)
internal val Waiting = Color(0xFFE0A030)
internal val ReadBlue = Color(0xFF53BDEB)

/**
 * Runs while the phone is linked, its tab shown or not. [notify] shows a system notification (not
 * for the chat already in front of the user); [notificationClicks] = the user clicked one (opens
 * the last notified chat).
 */
@Composable
fun PhoneWatcher(
    session: PhoneSession, shown: Boolean,
    notify: (Notice) -> Unit, notificationClicks: Flow<Unit>, onUnread: (Int) -> Unit,
) {
    val chats by session.chats.chats.collectAsState()
    val open by session.chats.openChat.collectAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    val inFront by rememberUpdatedState(focused && shown)
    val openNow by rememberUpdatedState(open)
    var lastNotified by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(session) {
        session.chats.notices.collect { n ->
            if (!(inFront && openNow == n.chat)) { lastNotified = n.chat; notify(n) }
        }
    }
    LaunchedEffect(session) { notificationClicks.collect { lastNotified?.let(session.chats::open) } }
    val unread = chats?.sumOf { it.unread } ?: 0
    LaunchedEffect(unread) { onUnread(unread) }
}

/** Colour of the phone's dot, and what it means (shown on hover). */
fun PhoneState.dot(phone: PhoneLink): Pair<Color, String> = when (this) {
    is PhoneState.Connected -> Online to "Collegato a $phoneName"
    PhoneState.Connecting -> Waiting to "Connessione a ${phone.name}…"
    is PhoneState.Unreachable -> Waiting to "${phone.name} non raggiungibile, riprovo…"
    PhoneState.Removed -> Danger to "${phone.name} ha rimosso questo computer"
}

/** Linked mode: the phone's chats on the left, the open conversation on the right. */
@Composable
fun ChatsScreen(session: PhoneSession, phone: PhoneLink, onUnlink: () -> Unit) {
    val state by session.state.collectAsState()
    if (state == PhoneState.Removed) {
        LinkedScreen(session, phone, onUnlink)
        return
    }
    val chats by session.chats.chats.collectAsState()
    val open by session.chats.openChat.collectAsState()
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(360.dp).fillMaxHeight().background(SurfaceColor)) {
            PhoneHeader(state, phone, onUnlink)
            HorizontalDivider(color = Bar)
            val list = chats
            when {
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (state is PhoneState.Connected) CircularProgressIndicator(color = Accent)
                    else Text("Le chat compariranno quando il telefono è raggiungibile.", color = TextSecondary, modifier = Modifier.padding(24.dp))
                }
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Nessuna chat", color = TextSecondary)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.id }) { c -> ChatRow(c, c.id == open) { session.chats.open(c.id) } }
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Bar))
        Box(Modifier.weight(1f).fillMaxHeight().background(ChatBackground)) {
            val chat = chats?.firstOrNull { it.id == open }
            if (chat == null) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Kumo", color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                    Text("Scegli una chat. I messaggi passano dal telefono, attraverso Tor.", color = TextSecondary)
                }
            } else Conversation(session, chat, connected = state is PhoneState.Connected)
        }
    }
}

@Composable
private fun PhoneHeader(state: PhoneState, phone: PhoneLink, onUnlink: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val (dot, meaning) = state.dot(phone)
        StatusDot(dot, meaning)
        Spacer(Modifier.width(10.dp))
        Text((state as? PhoneState.Connected)?.phoneName ?: phone.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        TextButton({ confirm = true }) { Text("Scollega", color = TextSecondary) }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Scollegare questo computer?") },
        text = { Text("Il computer dimentica il telefono e le chat spariscono da qui. Rimuovilo anche dal telefono (Impostazioni → Computer collegati).") },
        confirmButton = { TextButton({ confirm = false; onUnlink() }) { Text("Scollega", color = Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Annulla") } },
    )
}

@Composable
private fun ChatRow(c: ChatItem, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(if (selected) Bar else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp)) {
            Box(Modifier.fillMaxSize().background(AccentDark, CircleShape), contentAlignment = Alignment.Center) {
                Text(c.name.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold)
            }
            if (c.online == true) Box(
                Modifier.align(Alignment.BottomEnd).size(13.dp).background(SurfaceColor, CircleShape).padding(2.dp)
                    .background(Online, CircleShape),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(shortTime(c.at), color = if (c.unread > 0) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val prefix = when {
                    c.kind == null || c.kind == LinkProtocol.K_NOTE -> ""
                    c.outgoing -> ticks(c.state)?.let { "$it " } ?: ""
                    c.group && c.sender != null -> "${c.sender}: "
                    else -> ""
                }
                Text(
                    prefix + (c.kind?.let { label(it, c.text) } ?: ""),
                    color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                )
                if (c.unread > 0) {
                    Box(Modifier.padding(start = 6.dp).background(Accent, CircleShape).padding(horizontal = 7.dp, vertical = 1.dp)) {
                        Text(c.unread.toString(), color = ChatBackground, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun Conversation(session: PhoneSession, chat: ChatItem, connected: Boolean) {
    val messages by session.chats.messages.collectAsState()
    val errors by session.chats.errors.collectAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    var draft by remember(chat.id) { mutableStateOf("") }
    var failed by remember(chat.id) { mutableStateOf(false) }
    LaunchedEffect(errors) { if (errors > 0) failed = true }
    // Messages seen here count as read on the phone (with receipts, if enabled there).
    LaunchedEffect(messages, focused, connected) {
        if (focused && connected && messages != null && chat.unread > 0) session.chats.markSeen()
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 10.dp)) {
            Text(chat.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
            val now by produceState(System.currentTimeMillis()) {
                while (true) { delay(30_000); value = System.currentTimeMillis() }
            }
            presence(chat, now)?.let { (text, on) ->
                Text(text, color = if (on) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
        }
        val list = messages
        val more by session.chats.more.collectAsState()
        var viewing by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        val listState = rememberLazyListState()
        // Stays on the newest message while the user is at the bottom: photos arriving later make
        // bubbles taller and would push it out of view. Older messages loaded above keep the position.
        var stick by remember(chat.id) { mutableStateOf(true) }
        LaunchedEffect(list?.lastOrNull()?.id) {
            if (!list.isNullOrEmpty()) { stick = true; listState.scrollToItem(list.size + 1) }
        }
        LaunchedEffect(listState) {
            // Only after a scroll (the first value is the idle state at start).
            snapshotFlow { listState.isScrollInProgress }.drop(1).collect { scrolling ->
                if (!scrolling) stick = !listState.canScrollForward
            }
        }
        LaunchedEffect(listState, stick) {
            if (stick) snapshotFlow { listState.canScrollForward }.collect { behind ->
                if (behind && !listState.isScrollInProgress) listState.scrollToItem(listState.layoutInfo.totalItemsCount - 1)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (list == null) CircularProgressIndicator(color = Accent, modifier = Modifier.align(Alignment.Center))
            else SelectionContainer {
                LazyColumn(
                    state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item(key = "top") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            if (more) TextButton({ session.chats.loadMore() }, enabled = connected) {
                                Text("Carica messaggi precedenti", color = Accent)
                            }
                        }
                    }
                    items(list, key = { it.id }) { m ->
                        Bubble(m, chat.group, chat.id, session, connected, onView = { viewing = it })
                    }
                    item(key = "bottom") { Spacer(Modifier.size(8.dp)) }
                }
            }
            viewing?.let { v ->
                if (v.kind == LinkProtocol.K_VIDEO) VideoViewer(
                    Saves.displayName(v),
                    // The original from the phone, in memory only (never a file here).
                    open = { session.chats.fetchBytes(v.id, LinkProtocol.W_FILE, MAX_VIDEO_BYTES)?.let { app.kumo.desktop.media.BytesSource(it) } },
                    onClose = { viewing = null },
                ) else Viewer(session, chat.id, v) { viewing = null }
            }
        }
        if (failed) Text(
            "Il telefono non ha accettato il messaggio.", color = Danger, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 20.dp, top = 4.dp),
        )
        Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val send = {
                if (connected && session.chats.sendText(draft)) { draft = ""; failed = false }
            }
            OutlinedTextField(
                value = draft, onValueChange = { draft = it.take(10_000) },
                placeholder = { Text(if (connected) "Scrivi un messaggio" else "Il telefono non è raggiungibile", color = TextSecondary) },
                enabled = connected,
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = SurfaceColor),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).onPreviewKeyEvent { e ->
                    // Enter sends, Shift+Enter goes to a new line.
                    if (e.key == Key.Enter && e.type == KeyEventType.KeyDown && !e.isShiftPressed) { send(); true } else false
                },
            )
            Spacer(Modifier.width(10.dp))
            Button(send, enabled = connected && draft.isNotBlank(), colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Invia")
            }
        }
    }
}

@Composable
private fun Bubble(m: MsgItem, group: Boolean, chat: Long, session: PhoneSession, connected: Boolean, onView: (MsgItem) -> Unit) {
    if (m.kind == LinkProtocol.K_EVENT) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(label(m.kind, m.text), color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.background(Bar, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
        }
        return
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = if (m.outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier.widthIn(max = 560.dp)
                .background(if (m.outgoing) AccentDark else Bar, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            if (group && !m.outgoing && m.sender != null) {
                Text(m.sender, color = Accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            }
            val place = remember(m.text) { if (m.kind == LinkProtocol.K_LOCATION) app.kumo.desktop.peer.parsePlainLocation(m.text) else null }
            var showPlace by remember(m.id) { mutableStateOf(false) }
            if (showPlace && place != null) LocationViewer(place, session.http) { showPlace = false }
            when {
                place != null -> LocationBody(place, session.http) { showPlace = true }
                !isAttachment(m.kind) -> Text(label(m.kind, m.text), color = TextPrimary)
                else -> Attachment(m, chat, session, connected, onView)
            }
            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (m.edited) Text("modificato  ", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                Text(time(m.at), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                if (m.outgoing) ticks(m.state)?.let {
                    Text(" $it", color = if (m.state == "READ") ReadBlue else TextSecondary, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/** Videos from the phone are played from memory: larger ones can only be saved. */
private const val MAX_VIDEO_BYTES = 300 shl 20

private fun isAttachment(kind: String) = kind == LinkProtocol.K_PHOTO || kind == LinkProtocol.K_VIDEO ||
    kind == LinkProtocol.K_VOICE || kind == LinkProtocol.K_FILE

/** Photo / video thumbnail, voice note player or file, fetched from the phone on demand (memory only). */
@Composable
private fun Attachment(m: MsgItem, chat: Long, session: PhoneSession, connected: Boolean, onView: (MsgItem) -> Unit) {
    val chats = session.chats
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (m.kind) {
            LinkProtocol.K_PHOTO, LinkProtocol.K_VIDEO -> {
                val video = m.kind == LinkProtocol.K_VIDEO
                if (!m.media) Text(label(m.kind, "") + " · non ancora sul telefono", color = TextSecondary)
                else {
                    var missing by remember(m.id) { mutableStateOf(false) }
                    val img by produceState(MediaCache.get("$chat:${m.id}:${LinkProtocol.W_THUMB}"), m.id, connected) {
                        if (value == null && connected) {
                            value = MediaCache.image(chats, chat, m.id, LinkProtocol.W_THUMB)
                            missing = value == null
                        }
                    }
                    val open: () -> Unit = { if (!video || (connected && m.size in 1L..MAX_VIDEO_BYTES.toLong())) onView(m) else if (m.save && connected) Saves.save(chats, m) }
                    val shape = RoundedCornerShape(8.dp)
                    val image = img
                    if (image != null) Box(contentAlignment = Alignment.Center) {
                        Image(
                            image, contentDescription = null, contentScale = ContentScale.Crop,
                            modifier = Modifier.width(300.dp)
                                .aspectRatio((image.width.toFloat() / image.height).coerceIn(0.5f, 2.5f))
                                .clip(shape).clickable(onClick = open),
                        )
                        if (video) Text("▶", color = Color.White, style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier.background(Color(0x99000000), CircleShape).padding(horizontal = 16.dp, vertical = 6.dp))
                    } else Box(
                        Modifier.size(300.dp, 180.dp).background(SurfaceColor, shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (missing || !connected) Text(label(m.kind, ""), color = TextSecondary)
                        else CircularProgressIndicator(color = Accent, modifier = Modifier.size(28.dp))
                    }
                }
                if (m.text.isNotBlank()) LinkText(m.text, color = TextPrimary)
            }
            LinkProtocol.K_VOICE -> {
                val playing by VoicePlayer.playing.collectAsState()
                val progress by VoicePlayer.progress.collectAsState()
                var loading by remember(m.id) { mutableStateOf(false) }
                var failed by remember(m.id) { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                val mine = playing == m.id
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = {
                            if (mine) VoicePlayer.stop()
                            else scope.launch {
                                loading = true; failed = false
                                val pcm = chats.fetchBytes(m.id, LinkProtocol.W_AUDIO, MAX_VOICE_PCM)
                                loading = false
                                if (pcm == null) failed = true else VoicePlayer.play(m.id, pcm)
                            }
                        },
                        enabled = mine || (m.media && connected && !loading),
                    ) { Text(if (mine) "■" else "▶", color = Accent, style = MaterialTheme.typography.titleLarge) }
                    Column(Modifier.width(220.dp)) {
                        Text("🎤 Messaggio vocale", color = TextPrimary)
                        when {
                            loading -> LinearProgressIndicator(color = Accent, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            mine -> LinearProgressIndicator(progress = { progress }, color = Accent, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            failed -> Text("Non riproducibile", color = Danger, style = MaterialTheme.typography.labelSmall)
                            !m.media -> Text("Non ancora sul telefono", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                m.transcript?.let { Text(it, color = TextSecondary, fontStyle = FontStyle.Italic) }
            }
            else -> Text("📄 ${Saves.displayName(m)}" + humanSize(m.size).let { if (it.isEmpty()) "" else "  ·  $it" }, color = TextPrimary)
        }
        if (m.media && m.save) SaveRow(m, chats, connected)
    }
}

@Composable
private fun SaveRow(m: MsgItem, chats: app.kumo.desktop.link.LinkedChats, connected: Boolean) {
    val progress by Saves.progress.collectAsState()
    val failed by Saves.failed.collectAsState()
    val p = progress[m.id]
    var riskyConfirm by remember(m.id) { mutableStateOf(false) }
    if (riskyConfirm) androidx.compose.material3.AlertDialog(
        onDismissRequest = { riskyConfirm = false },
        title = { Text("File eseguibile") },
        text = { Text("\"${Saves.displayName(m)}\" è un programma o uno script: se lo apri può controllare questo computer. Salvalo solo se sai esattamente che cos'è e lo aspettavi.") },
        confirmButton = { TextButton({ riskyConfirm = false; Saves.save(chats, m) }) { Text("Salva comunque", color = Danger) } },
        dismissButton = { TextButton({ riskyConfirm = false }) { Text("Annulla") } },
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (p != null) {
            LinearProgressIndicator(progress = { p }, color = Accent, modifier = Modifier.width(140.dp))
            Text("  Salvataggio…", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        } else {
            OutlinedButton({ if (Saves.isRisky(m)) riskyConfirm = true else Saves.save(chats, m) }, enabled = connected) {
                Text(if (m.kind == LinkProtocol.K_VIDEO) "Salva il video…" else "Salva…", color = TextPrimary)
            }
            if (m.kind != LinkProtocol.K_FILE && m.size > 0) Text("  ${humanSize(m.size)}", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            if (m.id in failed) Text("  Non salvato", color = Danger, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** A photo in large size (re-encoded by the phone at most 1600 px), over the conversation. */
@Composable
private fun Viewer(session: PhoneSession, chat: Long, m: MsgItem, onClose: () -> Unit) {
    var missing by remember(m.id) { mutableStateOf(false) }
    val img by produceState(MediaCache.get("$chat:${m.id}:${LinkProtocol.W_VIEW}"), m.id) {
        if (value == null) {
            value = MediaCache.image(session.chats, chat, m.id, LinkProtocol.W_VIEW)
            missing = value == null
        }
    }
    Box(
        Modifier.fillMaxSize().background(Color(0xEE000000)).clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        val image = img
        when {
            image != null -> Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(24.dp))
            missing -> Text("Foto non disponibile", color = TextSecondary)
            else -> CircularProgressIndicator(color = Accent)
        }
        Text("Clic per chiudere", color = TextSecondary, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp))
    }
}

/** 16 kHz mono 16-bit: about 20 minutes. */
private const val MAX_VOICE_PCM = 40 shl 20

/** Text shown for a message kind (chat list previews and non-attachment bubbles). */
private fun label(kind: String, text: String): String = when (kind) {
    LinkProtocol.K_PHOTO -> "📷 Foto" + text.prefixIfAny()
    LinkProtocol.K_VIDEO -> "🎬 Video" + text.prefixIfAny()
    LinkProtocol.K_VOICE -> "🎤 Messaggio vocale"
    LinkProtocol.K_FILE -> "📄 $text"
    LinkProtocol.K_POLL -> "📊 $text"
    LinkProtocol.K_LOCATION -> "📍 $text"
    // Written by the phone, in its language (calls, group notices, chat states).
    LinkProtocol.K_EVENT, LinkProtocol.K_NOTE -> text
    else -> text
}

/** Header subtitle as on the phone: "online" or when last seen (1:1 chats only). */
private fun presence(c: ChatItem, now: Long): Pair<String, Boolean>? {
    if (c.online == null) return null
    if (c.online) return "online" to true
    val seen = c.seen ?: return "mai visto online" to false
    val minutes = ((now - seen) / 60_000).coerceAtLeast(0)
    val text = when {
        minutes < 1 -> "ultimo accesso ora"
        minutes < 60 -> "ultimo accesso $minutes min fa"
        minutes < 24 * 60 -> "ultimo accesso ${minutes / 60} h fa"
        else -> "ultimo accesso " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(seen))
    }
    return text to false
}

private fun String.prefixIfAny() = if (isBlank()) "" else " · $this"

/** Same meaning as on the phone: one tick = sent or delivered, blue = read, clock = still queued. */
internal fun ticks(state: String?): String? = when (state) {
    "QUEUED", "SCHEDULED" -> "🕓"
    "SENT", "DELIVERED" -> "✓"
    "READ" -> "✓✓"
    "FAILED" -> "!"
    else -> null
}

internal fun time(at: Long) = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))

internal fun shortTime(at: Long): String {
    if (at <= 0) return ""
    val then = Calendar.getInstance().apply { timeInMillis = at }
    val now = Calendar.getInstance()
    val sameDay = then.get(Calendar.YEAR) == now.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) time(at) else DateFormat.getDateInstance(DateFormat.SHORT).format(Date(at))
}
