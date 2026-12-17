package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.AccountState
import app.kumo.desktop.link.Notice
import app.kumo.desktop.peer.ChatMessage
import app.kumo.desktop.peer.ChatSummary
import app.kumo.desktop.peer.PeerInvite
import com.example.tuio.crypto.SafetyCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/** The desktop account: its own contacts and 1:1 chats, over Tor. */
@Composable
fun AccountChats(
    service: AccountService,
    notify: (Notice) -> Unit, notificationClicks: SharedFlow<Unit>, onUnread: (Int) -> Unit,
) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val chats by produceState<List<ChatSummary>?>(null, changes) { value = withContext(Dispatchers.IO) { store.chats() } }
    val connected by service.node.connected.collectAsState()
    val state by service.state.collectAsState()
    var open by remember { mutableStateOf<Long?>(null) }
    var inviting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }

    val focused = LocalWindowInfo.current.isWindowFocused
    val focusedNow by rememberUpdatedState(focused)
    val openNow by rememberUpdatedState(open)
    var lastNotified by remember { mutableStateOf<Long?>(null) }
    // Notifications: the contact's name only, never the text (desktop notifications are visible
    // on the screen and kept by the OS notification center).
    LaunchedEffect(service) {
        service.node.incoming.collect { chat ->
            if (focusedNow && openNow == chat) return@collect
            val name = withContext(Dispatchers.IO) { store.contact(chat)?.name } ?: return@collect
            lastNotified = chat
            notify(Notice(chat, name, "Nuovo messaggio"))
        }
    }
    LaunchedEffect(service) { notificationClicks.collect { lastNotified?.let { open = it } } }
    val unread = chats?.sumOf { it.unread } ?: 0
    LaunchedEffect(unread) { onUnread(unread) }
    DisposableEffect(Unit) { onDispose { onUnread(0) } }

    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(360.dp).fillMaxHeight().background(SurfaceColor)) {
            Column(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (dot, text) = when (val s = state) {
                        AccountState.Reachable -> Online to "Raggiungibile"
                        is AccountState.Error -> Danger to s.message
                        else -> Waiting to "Connessione a Tor…"
                    }
                    Box(Modifier.size(10.dp).background(dot, CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(service.identity.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text, color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    TextButton({ info = true }) { Text("Info", color = TextSecondary) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ inviting = true }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text("Invita") }
                    TextButton({ adding = true }) { Text("Ho un invito", color = Accent) }
                }
            }
            HorizontalDivider(color = Bar)
            val list = chats
            when {
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                list.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text("Nessun contatto. Usa \"Invita\" per mandare un invito, oppure \"Ho un invito\" per incollare quello che hai ricevuto.", color = TextSecondary)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.contact.id }) { c -> AccountChatRow(c, c.contact.id == open, c.contact.id in connected) { open = c.contact.id } }
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Bar))
        Box(Modifier.weight(1f).fillMaxHeight().background(ChatBackground)) {
            val chat = chats?.firstOrNull { it.contact.id == open }
            if (chat == null) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Kumo", color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                    Text("Messaggi cifrati da un capo all'altro, solo attraverso Tor.", color = TextSecondary)
                }
            } else AccountConversation(service, chat, chat.contact.id in connected, changes)
        }
    }
    if (inviting) InviteDialog(service) { inviting = false }
    if (adding) AddInviteDialog(service, onAdded = { id -> adding = false; open = id }) { adding = false }
    if (info) AlertDialog(
        onDismissRequest = { info = false },
        title = { Text("Questo account") },
        text = {
            Column {
                Text("Indirizzo onion", color = TextSecondary, style = MaterialTheme.typography.labelMedium)
                SelectionContainer { Text(service.identity.onionAddress, fontFamily = FontFamily.Monospace) }
                Spacer(Modifier.height(12.dp))
                Text("Chiavi e messaggi sono cifrati su disco. Il computer è raggiungibile solo attraverso Tor: il suo indirizzo IP non arriva mai ai contatti.", color = TextSecondary)
                Spacer(Modifier.height(16.dp))
                val receipts by produceState<Boolean?>(null, changes) { value = withContext(Dispatchers.IO) { store.readReceipts() } }
                val infoScope = androidx.compose.runtime.rememberCoroutineScope()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Conferme di lettura", color = TextPrimary)
                        Text("Se attive, i contatti vedono quando hai letto i loro messaggi. Spente di base.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                    androidx.compose.material3.Switch(
                        checked = receipts == true, enabled = receipts != null,
                        onCheckedChange = { on -> infoScope.launch { withContext(Dispatchers.IO) { store.setReadReceipts(on) } } },
                        colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Accent),
                    )
                }
            }
        },
        confirmButton = { TextButton({ info = false }) { Text("Chiudi") } },
    )
}

@Composable
private fun AccountChatRow(c: ChatSummary, selected: Boolean, online: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(if (selected) Bar else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp)) {
            Box(Modifier.fillMaxSize().background(AccentDark, CircleShape), contentAlignment = Alignment.Center) {
                Text(c.contact.name.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold)
            }
            if (online) Box(
                Modifier.align(Alignment.BottomEnd).size(13.dp).background(SurfaceColor, CircleShape).padding(2.dp).background(Online, CircleShape),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.contact.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(shortTime(c.last?.timestamp ?: 0), color = if (c.unread > 0) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val preview = when {
                    !c.contact.active -> "In attesa del primo collegamento…"
                    c.last == null -> ""
                    c.last.outgoing -> (ticks(c.last.state)?.let { "$it " } ?: "") + preview(c.last)
                    else -> preview(c.last)
                }
                Text(preview, color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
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
private fun AccountConversation(service: AccountService, chat: ChatSummary, online: Boolean, changes: Long) {
    val store = service.store
    val id = chat.contact.id
    val messages by produceState<List<ChatMessage>?>(null, id, changes) { value = withContext(Dispatchers.IO) { store.messages(id) } }
    val focused = LocalWindowInfo.current.isWindowFocused
    var draft by remember(id) { mutableStateOf("") }
    var safety by remember(id) { mutableStateOf(false) }
    var deleting by remember(id) { mutableStateOf(false) }
    var sendError by remember(id) { mutableStateOf<String?>(null) }
    var viewing by remember(id) { mutableStateOf<ChatMessage?>(null) }
    var replying by remember(id) { mutableStateOf<ChatMessage?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Seen while in front of the user: disappearing messages start their countdown now (and,
    // only if the user opted in, a read receipt is sent).
    LaunchedEffect(id, focused, chat.unread) {
        if (focused && chat.unread > 0) { withContext(Dispatchers.IO) { store.markSeen(id) }; service.node.wake(id) }
    }
    DisposableEffect(id) { onDispose { app.kumo.desktop.account.VoicePlayer.stop() } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(chat.contact.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        !chat.contact.active -> "In attesa del primo collegamento"
                        online -> "collegato"
                        else -> "i messaggi partono quando è raggiungibile"
                    },
                    color = if (online) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall,
                )
            }
            TextButton({ safety = true }) { Text("Codice di sicurezza", color = Accent) }
            TextButton({ deleting = true }) { Text("Elimina", color = TextSecondary) }
        }
        val list = messages
        val listState = rememberLazyListState()
        LaunchedEffect(list?.lastOrNull()?.id) { if (!list.isNullOrEmpty()) listState.scrollToItem(list.size) }
        val byUuid = remember(list) { list?.associateBy { it.uuid } ?: emptyMap() }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (list == null) CircularProgressIndicator(color = Accent, modifier = Modifier.align(Alignment.Center))
            else SelectionContainer {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item(key = "top") { Spacer(Modifier.height(8.dp)) }
                    items(list, key = { it.id }) { m ->
                        AccountBubble(
                            m, service, chat.contact.name, quoted = m.replyTo?.let { byUuid[it] ?: MISSING },
                            onView = { viewing = it }, onReply = { replying = it },
                            onReact = { e ->
                                scope.launch { withContext(Dispatchers.IO) { store.setReaction(m.id, e) }; service.node.wake(id) }
                            },
                        )
                    }
                    item(key = "bottom") { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
        sendError?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 20.dp, top = 4.dp)) }
        replying?.let { r ->
            Row(Modifier.fillMaxWidth().background(Bar).padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Quote(r, chat.contact.name, Modifier.weight(1f))
                TextButton({ replying = null }) { Text("✕", color = TextSecondary) }
            }
        }
        Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val send = {
                if (draft.isNotBlank() && store.sendText(id, draft, replying?.uuid)) { draft = ""; replying = null; service.node.wake(id) }
            }
            TextButton({
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Invia un file", java.awt.FileDialog.LOAD)
                dialog.isVisible = true
                val picked = dialog.files.firstOrNull()
                if (picked != null) scope.launch {
                    sendError = withContext(Dispatchers.IO) {
                        runCatching { app.kumo.desktop.account.AccountFiles.send(store, id, picked) }
                            .fold({ null }, { "Il file non è stato inviato (massimo 100 MB)." })
                    }
                    service.node.wake(id)
                }
            }) { Text("📎", fontSize = 20.sp) }
            OutlinedTextField(
                value = draft, onValueChange = { draft = it.take(10_000) },
                placeholder = { Text("Scrivi un messaggio", color = TextSecondary) },
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = SurfaceColor),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).onPreviewKeyEvent { e ->
                    if (e.key == Key.Enter && e.type == KeyEventType.KeyDown && !e.isShiftPressed) { send(); true } else false
                },
            )
            Spacer(Modifier.width(10.dp))
            Button(send, enabled = draft.isNotBlank(), colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text("Invia") }
        }
    }
    viewing?.let { v -> PhotoViewer(service, v) { viewing = null } }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Eliminare ${chat.contact.name}?") },
        text = { Text("La chat e i file spariscono da questo computer e il contatto non potrà più collegarsi (servirebbe un nuovo invito).") },
        confirmButton = { TextButton({
            deleting = false
            scope.launch { withContext(Dispatchers.IO) { store.deleteContact(id) } }
        }) { Text("Elimina", color = Danger) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Annulla") } },
    )
    if (safety) AlertDialog(
        onDismissRequest = { safety = false },
        title = { Text("Codice di sicurezza con ${chat.contact.name}") },
        text = {
            Column {
                val code = remember(id) { SafetyCode.compute(service.identity.noise.publicKey, chat.contact.noiseKey) }
                Text(code.joinToString("  ") { it.emoji }, fontSize = 34.sp)
                Spacer(Modifier.height(12.dp))
                Text(
                    "Confrontatelo a voce (telefonata o di persona): sul telefono di ${chat.contact.name} deve comparire lo stesso " +
                        "codice, nella scheda del contatto. Se è diverso qualcuno si è messo in mezzo: non scrivete nulla di riservato.",
                    color = TextSecondary,
                )
            }
        },
        confirmButton = { TextButton({ safety = false }) { Text("Chiudi") } },
    )
}

private fun preview(m: ChatMessage) = m.file?.let { (if (it.mime == "audio/mp4") "🎤 " else "📎 ") + (it.caption ?: it.name) } ?: m.body

/** Stand-in for a quoted message that is not (or no longer) on this computer. */
private val MISSING = ChatMessage(-1, "", false, "NOTICE", "Messaggio non disponibile", 0, "", false, null)

/** The quoted message of a reply: author and the start of its text. */
@Composable
private fun Quote(q: ChatMessage, contactName: String, modifier: Modifier = Modifier) {
    Row(modifier.background(ChatBackground.copy(alpha = 0.5f), RoundedCornerShape(6.dp))) {
        Box(Modifier.width(3.dp).height(38.dp).background(Accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
            if (q.id >= 0) Text(if (q.outgoing) "Tu" else contactName, color = Accent, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Text(preview(q).lineSequence().firstOrNull().orEmpty().take(120), color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Thumbnails decoded with the memory-safe decoder, kept in memory only (never written to disk). */
private object Thumbs {
    private val cache = object : LinkedHashMap<Long, androidx.compose.ui.graphics.ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, androidx.compose.ui.graphics.ImageBitmap>) = size > 80
    }
    @Synchronized fun get(id: Long) = cache[id]
    @Synchronized fun put(id: Long, b: androidx.compose.ui.graphics.ImageBitmap) { cache[id] = b }
}

@Composable
private fun FileBody(m: ChatMessage, service: AccountService, onView: (ChatMessage) -> Unit) {
    val f = m.file ?: return
    val store = service.store
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val thumb by produceState<ImageBitmap?>(Thumbs.get(m.id), m.id, f.state) {
        if (value == null && f.available) value = withContext(Dispatchers.IO) {
            app.kumo.desktop.account.AccountFiles.decodePhoto(store, f, 480)?.toComposeImageBitmap()
        }?.also { Thumbs.put(m.id, it) }
    }
    var riskyConfirm by remember(m.id) { mutableStateOf(false) }
    var saveError by remember(m.id) { mutableStateOf<String?>(null) }
    val save = {
        val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Salva", java.awt.FileDialog.SAVE).apply { file = f.name }
        dialog.isVisible = true
        val target = dialog.files.firstOrNull()
        if (target != null) scope.launch {
            saveError = withContext(Dispatchers.IO) {
                runCatching { app.kumo.desktop.account.AccountFiles.export(store, f, target) }.fold({ null }, { "Salvataggio non riuscito." })
            }
        }
    }
    Column {
        val t = thumb
        if (t != null) {
            androidx.compose.foundation.Image(
                t, contentDescription = f.name,
                modifier = Modifier.widthIn(max = 320.dp).heightIn(max = 320.dp).clickable { onView(m) },
            )
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (f.mime == "audio/mp4") "🎤" else "📄", fontSize = 26.sp)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(f.name, color = TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val status = when {
                    m.outgoing -> humanSize(f.size)
                    f.state == "REQUESTED" -> humanSize(f.size) + " · in arrivo…"
                    f.state == "FAILED" -> humanSize(f.size) + " · non riuscito"
                    else -> humanSize(f.size)
                }
                Text(status, color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (f.mime == "audio/mp4" && f.available) {
            val playing by app.kumo.desktop.account.VoicePlayer.playing.collectAsState()
            val failed by app.kumo.desktop.account.VoicePlayer.failed.collectAsState()
            if (m.id in failed) Text("Vocale non riproducibile su questo computer", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            else TextButton({ app.kumo.desktop.account.VoicePlayer.toggle(store.files, m.id, f) }) {
                Text(if (playing == m.id) "⏹  Ferma" else "▶  Ascolta", color = Accent)
            }
        }
        f.caption?.let { Text(it, color = TextPrimary, modifier = Modifier.padding(top = 4.dp)) }
        Row {
            if (!m.outgoing && f.state in setOf("OFFERED", "FAILED")) TextButton({
                scope.launch { withContext(Dispatchers.IO) { store.requestDownload(m.id) }; service.node.wake(store.contactOf(m.id)) }
            }) { Text(if (f.state == "FAILED") "Riprova" else "Scarica", color = Accent) }
            if (f.available) TextButton({ if (app.kumo.desktop.account.AccountFiles.isRisky(f.name)) riskyConfirm = true else save() }) {
                Text("Salva…", color = Accent)
            }
        }
        saveError?.let { Text(it, color = Danger, style = MaterialTheme.typography.labelSmall) }
    }
    if (riskyConfirm) AlertDialog(
        onDismissRequest = { riskyConfirm = false },
        title = { Text("File eseguibile") },
        text = { Text("\"${f.name}\" è un programma o uno script: se lo apri può controllare questo computer. Salvalo solo se sai esattamente che cos'è e lo aspettavi.") },
        confirmButton = { TextButton({ riskyConfirm = false; save() }) { Text("Salva comunque", color = Danger) } },
        dismissButton = { TextButton({ riskyConfirm = false }) { Text("Annulla") } },
    )
}

@Composable
private fun PhotoViewer(service: AccountService, m: ChatMessage, onClose: () -> Unit) {
    val big by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, m.id) {
        value = withContext(Dispatchers.IO) {
            m.file?.let { app.kumo.desktop.account.AccountFiles.decodePhoto(service.store, it, 1600) }?.toComposeImageBitmap()
        }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose) {
        Box(Modifier.background(ChatBackground).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
            val b = big
            if (b == null) CircularProgressIndicator(color = Accent, modifier = Modifier.padding(40.dp))
            else androidx.compose.foundation.Image(b, contentDescription = m.file?.name, modifier = Modifier.widthIn(max = 1000.dp).heightIn(max = 700.dp))
        }
    }
}

@Composable
private fun AccountBubble(
    m: ChatMessage, service: AccountService, contactName: String, quoted: ChatMessage?,
    onView: (ChatMessage) -> Unit, onReply: (ChatMessage) -> Unit, onReact: (String?) -> Unit,
) {
    if (m.kind == "NOTICE") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(m.body, color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.background(Bar, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
        }
        return
    }
    val hover = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    // Reply and reactions appear next to the bubble under the mouse (always laid out: no jumps).
    val actions = @Composable {
        Row(Modifier.padding(horizontal = 6.dp).alpha(if (hovered) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
            app.kumo.desktop.peer.PeerWire.QUICK_REACTIONS.forEach { e ->
                Text(e, fontSize = 16.sp, modifier = Modifier
                    .background(if (m.myReaction == e) AccentDark else Color.Transparent, CircleShape)
                    .clickable(enabled = hovered) { onReact(if (m.myReaction == e) null else e) }.padding(3.dp))
            }
            Text("↩", color = TextSecondary, fontSize = 18.sp, modifier = Modifier.clickable(enabled = hovered) { onReply(m) }.padding(horizontal = 6.dp))
        }
    }
    Row(
        Modifier.fillMaxWidth().hoverable(hover),
        horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (m.outgoing) actions()
        Column(horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start) {
        Column(
            Modifier.widthIn(max = 560.dp).background(if (m.outgoing) AccentDark else Bar, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            quoted?.let { Quote(it, contactName, Modifier.padding(bottom = 4.dp)) }
            if (m.file != null) FileBody(m, service, onView) else Text(m.body, color = TextPrimary)
            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (m.expiresAt != null) Text("⏱  ", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                if (m.edited) Text("modificato  ", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                Text(time(m.timestamp), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                if (m.outgoing) ticks(m.state)?.let {
                    Text(" $it", color = if (m.state == "READ") ReadBlue else TextSecondary, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
            val reactions = listOfNotNull(m.peerReaction, m.myReaction)
            if (reactions.isNotEmpty()) Text(
                reactions.joinToString(" "), fontSize = 15.sp,
                modifier = Modifier.padding(horizontal = 8.dp).background(Bar, RoundedCornerShape(10.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        if (!m.outgoing) actions()
    }
}

/** A new one-time invite (48 h): QR to scan with the phone, or text to send. */
@Composable
private fun InviteDialog(service: AccountService, onClose: () -> Unit) {
    val invite by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) {
            val token = service.store.createInviteToken()
            PeerInvite(true, service.identity.noise.publicKey, token, service.identity.onionPublicKey, postQuantum = true).toText()
        }
    }
    var copied by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Invita un contatto") },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                val text = invite
                if (text == null) CircularProgressIndicator(color = Accent) else QrImage(text, 240.dp)
                Column(Modifier.width(300.dp)) {
                    Text("Dal telefono: Kumo → Aggiungi contatto → scansiona questo QR, oppure incolla il testo dell'invito.", color = TextSecondary)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "L'invito vale una sola volta e scade tra 48 ore. Contiene solo dati pubblici: chi lo intercetta non legge " +
                            "nulla, ma per esserne certi confrontate poi il codice di sicurezza.",
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(10.dp))
                    TextButton({
                        invite?.let { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null); copied = true }
                    }, enabled = invite != null) { Text(if (copied) "Copiato" else "Copia il testo dell'invito", color = Accent) }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Fatto") } },
    )
}

/** Pastes an invite received from a phone (kumo://i/… or the https link). */
@Composable
private fun AddInviteDialog(service: AccountService, onAdded: (Long) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val parsed = remember(text) { PeerInvite.parse(text) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Aggiungi da un invito") },
        text = {
            Column(Modifier.width(420.dp)) {
                OutlinedTextField(text, { text = it.take(2_000); error = null }, label = { Text("Incolla qui l'invito") }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it.take(40) }, label = { Text("Nome del contatto") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                when {
                    error != null -> Text(error!!, color = Danger)
                    text.isNotBlank() && parsed == null -> Text("Non è un invito Kumo valido.", color = Danger)
                    else -> Text("Il computer si collegherà al contatto attraverso Tor.", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton({
                val inv = parsed ?: return@TextButton
                if (inv.publicKey.contentEquals(service.identity.noise.publicKey)) { error = "È l'invito di questo stesso account."; return@TextButton }
                scope.launch {
                    val id = withContext(Dispatchers.IO) { runCatching { service.store.addFromInvite(inv, name) }.getOrNull() }
                    if (id == null) error = "Non è stato possibile aggiungere il contatto."
                    else { service.node.wake(id); onAdded(id) }
                }
            }, enabled = parsed != null && name.isNotBlank()) { Text("Aggiungi", color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text("Annulla") } },
    )
}

