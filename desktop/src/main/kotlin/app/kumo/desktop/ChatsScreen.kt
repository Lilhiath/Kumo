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
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
    // As on the phone, archived chats don't count in the badge.
    val unread = chats?.filter { !it.archived }?.sumOf { it.unread } ?: 0
    LaunchedEffect(unread) { onUnread(unread) }
}

/** Colour of the phone's dot, and what it means (shown on hover). */
fun PhoneState.dot(phone: PhoneLink): Pair<Color, String> = when (this) {
    is PhoneState.Connected -> Online to t("Collegato a {0}", phoneName)
    PhoneState.Connecting -> Waiting to t("Connessione a {0}…", phone.name)
    is PhoneState.Unreachable -> Waiting to t("{0} non raggiungibile, riprovo…", phone.name)
    PhoneState.Removed -> Danger to t("{0} ha rimosso questo computer", phone.name)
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
                    else Text(t("Le chat compariranno quando il telefono è raggiungibile."), color = TextSecondary, modifier = Modifier.padding(24.dp))
                }
                // A 1.20.6 phone gets the list anyway: new chats and groups start from there.
                list.isEmpty() && (state as? PhoneState.Connected)?.caps?.contains(LinkProtocol.CAP_EXTRA) != true -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(t("Nessuna chat"), color = TextSecondary)
                }
                else -> {
                    val caps = (state as? PhoneState.Connected)?.caps.orEmpty()
                    val acts = LinkProtocol.CAP_ACT in caps
                    val extra = LinkProtocol.CAP_EXTRA in caps
                    var query by remember { mutableStateOf("") }
                    var starred by remember { mutableStateOf(false) }
                    var archive by remember { mutableStateOf(false) }
                    // Search and starred messages need a phone from 1.20.6.
                    if (extra) Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            query, { query = it.take(200) }, singleLine = true,
                            placeholder = { Text(t("Cerca chat e messaggi"), color = TextSecondary) },
                            leadingIcon = { Ic(com.example.tuio.ui.components.KumoIcons.Search, 18.dp, TextSecondary) },
                            trailingIcon = if (query.isNotEmpty()) ({ IconAction(DeskIcons.Close, t("Annulla la ricerca"), { query = "" }, tint = TextSecondary, size = 18.dp) }) else null,
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = Bar),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        )
                        IconAction(com.example.tuio.ui.components.KumoIcons.Star, t("Messaggi importanti"), { starred = true })
                        LinkedNewMenu(session, list) { session.chats.open(it) }
                    }
                    if (starred) LinkedFoundDialog(session, LinkProtocol.W_STARRED, "", list) { found -> starred = false; found?.let { session.chats.open(it.chat) } }
                    when {
                        query.trim().length >= 2 -> LinkedSearchResults(session, query.trim(), list) { session.chats.open(it); query = "" }
                        archive -> {
                            Row(Modifier.fillMaxWidth().clickable { archive = false }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Ic(DeskIcons.Back, 20.dp, Accent)
                                Spacer(Modifier.width(10.dp))
                                Text(t("Chat archiviate"), color = Accent, fontWeight = FontWeight.SemiBold)
                            }
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(list.filter { it.archived }, key = { it.id }) { c ->
                                    LinkedChatMenu(session, c, enabled = acts, extra = extra) { ChatRow(session, c, c.id == open) { session.chats.open(c.id) } }
                                }
                            }
                        }
                        else -> LazyColumn(Modifier.fillMaxSize()) {
                            if (extra) item(key = "invites") { Column { LinkedGroupInvites(session) } }
                            items(list.filter { !it.archived }, key = { it.id }) { c ->
                                LinkedChatMenu(session, c, enabled = acts, extra = extra) { ChatRow(session, c, c.id == open) { session.chats.open(c.id) } }
                            }
                            val archived = list.filter { it.archived }
                            if (archived.isNotEmpty()) item(key = "archive") {
                                Row(Modifier.fillMaxWidth().clickable { archive = true }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Ic(com.example.tuio.ui.components.KumoIcons.Archive, 20.dp, TextSecondary)
                                    Spacer(Modifier.width(14.dp))
                                    Text(t("Archiviate"), color = TextPrimary, modifier = Modifier.weight(1f))
                                    val unread = archived.sumOf { it.unread }
                                    Text(if (unread > 0) unread.toString() else archived.size.toString(), color = if (unread > 0) Accent else TextSecondary, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Bar))
        Box(Modifier.weight(1f).fillMaxHeight().background(ChatBackground)) {
            val chat = chats?.firstOrNull { it.id == open }
            if (chat == null) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(t("Kumo"), color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                    Text(t("Scegli una chat. I messaggi passano dal telefono, attraverso Tor."), color = TextSecondary)
                }
            } else Conversation(session, chat, connected = state is PhoneState.Connected)
        }
    }
    LinkedRefusals(session)
}

@Composable
private fun PhoneHeader(state: PhoneState, phone: PhoneLink, onUnlink: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val (dot, meaning) = state.dot(phone)
        StatusDot(dot, meaning)
        Spacer(Modifier.width(10.dp))
        Text((state as? PhoneState.Connected)?.phoneName ?: phone.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        TextButton({ confirm = true }) { Text(t("Scollega"), color = TextSecondary) }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(t("Scollegare questo computer?")) },
        text = { Text(t("Il computer dimentica il telefono e le chat spariscono da qui. Rimuovilo anche dal telefono (Impostazioni → Computer collegati).")) },
        confirmButton = { TextButton({ confirm = false; forgetPhoneAvatars(); onUnlink() }) { Text(t("Scollega"), color = Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text(t("Annulla")) } },
    )
}

@Composable
private fun ChatRow(session: PhoneSession, c: ChatItem, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(ChatRowShape)
            .background(if (selected) Bar else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp)) {
            PhoneAvatar(session, c, 44.dp)
            if (c.online == true) Box(
                Modifier.align(Alignment.BottomEnd).size(13.dp).background(SurfaceColor, CircleShape).padding(2.dp)
                    .background(Online, CircleShape),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (c.muted) Ic(com.example.tuio.ui.components.KumoIcons.Mute, 15.dp, TextSecondary, Modifier.padding(end = 4.dp))
                if (c.pinned) Ic(com.example.tuio.ui.components.KumoIcons.Pin, 15.dp, TextSecondary, Modifier.padding(end = 4.dp))
                Text(shortTime(c.at), color = if (c.unread > 0) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val plain = c.kind == null || c.kind == LinkProtocol.K_NOTE
                PreviewLine(
                    c.kind?.let { label(it, c.text) } ?: "",
                    state = c.state.takeIf { !plain && c.outgoing },
                    prefix = if (!plain && !c.outgoing && c.group && c.sender != null) "${c.sender}: " else "",
                    modifier = Modifier.weight(1f),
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
    // The draft of each chat stays while Kumo runs (memory only), as on the phone.
    var draft by remember(chat.id) { mutableStateOf(session.chats.drafts[chat.id] ?: chat.draft.orEmpty()) }
    LaunchedEffect(chat.id, draft) { if (draft.isBlank()) session.chats.drafts.remove(chat.id) else session.chats.drafts[chat.id] = draft }
    // With a 1.20.6 phone the draft is kept there too (after a pause in typing, and when leaving
    // the chat): turning this computer off loses nothing, and it can be finished on the phone.
    val keepsDrafts = (session.state.collectAsState().value as? PhoneState.Connected)?.caps.orEmpty().contains(LinkProtocol.CAP_EXTRA)
    val phoneDraft by rememberUpdatedState(chat.draft)
    val current by rememberUpdatedState(draft)
    val keeps by rememberUpdatedState(keepsDrafts)
    fun saveDraft() {
        if (keeps && current.ifBlank { null } != phoneDraft) session.chats.chatAction(chat.id, LinkProtocol.A_DRAFT, mapOf("text" to current))
    }
    LaunchedEffect(chat.id, draft, keepsDrafts) { delay(800); saveDraft() }
    DisposableEffect(chat.id) { onDispose { saveDraft() } }
    var failed by remember(chat.id) { mutableStateOf(false) }
    LaunchedEffect(errors) { if (errors > 0) failed = true }
    // Messages seen here count as read on the phone (with receipts, if enabled there).
    LaunchedEffect(messages, focused, connected) {
        if (focused && connected && messages != null && chat.unread > 0) session.chats.markSeen()
    }
    Column(Modifier.fillMaxSize()) {
        var details by remember(chat.id) { mutableStateOf(false) }
        // Click on the header = the chat's card, as on the phone.
        Row(
            Modifier.fillMaxWidth().background(Bar).clickable { details = true }.padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PhoneAvatar(session, chat, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(chat.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                val now by produceState(System.currentTimeMillis()) {
                    while (true) { delay(30_000); value = System.currentTimeMillis() }
                }
                presence(chat, now)?.let { (text, on) ->
                    Text(text, color = if (on) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
                }
            }
            IconAction(com.example.tuio.ui.components.KumoIcons.Info, if (chat.group) t("Info gruppo") else t("Info contatto"), { details = true })
        }
        if (details) PhoneInfoDialog(session, chat) { details = false }
        val list = messages
        val phoneCaps = (session.state.collectAsState().value as? PhoneState.Connected)?.caps.orEmpty()
        val canActCap = LinkProtocol.CAP_ACT in phoneCaps
        // Forward, pin, star, message info, downloads (phone 1.20.6).
        val extra = connected && LinkProtocol.CAP_EXTRA in phoneCaps
        val canAct by session.chats.canAct.collectAsState()
        val pinned by session.chats.pinned.collectAsState()
        var forwarding by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        var infoFor by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        var rescheduling by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        rescheduling?.let { m ->
            ScheduleDialog(onPick = { at ->
                rescheduling = null
                session.chats.messageAction(m.id, LinkProtocol.A_RESCHEDULE, mapOf("at" to at.toString()))
            }, onClose = { rescheduling = null })
        }
        forwarding?.let { f ->
            val all by session.chats.chats.collectAsState()
            LinkedForwardDialog(all.orEmpty(), chat.id, onPick = { target ->
                forwarding = null
                session.chats.messageAction(f.id, LinkProtocol.A_FORWARD, mapOf("to" to target.id.toString()))
            }) { forwarding = null }
        }
        infoFor?.let { m ->
            LaunchedEffect(m.id) { session.chats.requestMsgInfo(m.id) }
            val info by session.chats.msgInfo.collectAsState()
            LinkedMessageInfoDialog(m, info?.takeIf { it.id == m.id }, chat.group, chat.name) { infoFor = null }
        }
        var replying by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        var editing by remember(chat.id) { mutableStateOf<MsgItem?>(null) }
        editing?.let { e ->
            LinkedEditDialog(e, onSave = { text -> editing = null; session.chats.messageAction(e.id, LinkProtocol.A_EDIT, mapOf("text" to text)) }) { editing = null }
        }
        val more by session.chats.more.collectAsState()
        val autoAccept by session.chats.autoAccept.collectAsState()
        var askAuto by remember(chat.id) { mutableStateOf(false) }
        if (askAuto) LinkedAutoAcceptDialog(chat.name, onAlways = { session.chats.chatAction(chat.id, LinkProtocol.A_ACCEPT_ALL) }) { askAuto = false }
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
        pinned?.let { p ->
            val index = p.id?.let { id -> list?.indexOfFirst { it.id == id }?.takeIf { it >= 0 } }
            val scope = rememberCoroutineScope()
            PinnedBar(
                label(p.kind, p.text).lineSequence().firstOrNull().orEmpty(),
                // +1: the "older messages" row comes first.
                onJump = { index?.let { scope.launch { stick = false; listState.animateScrollToItem(it + 1) } } },
                onUnpin = { if (extra && canAct) session.chats.chatAction(chat.id, LinkProtocol.A_UNPIN_MSG) },
            )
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
                                Text(t("Carica messaggi precedenti"), color = Accent)
                            }
                        }
                    }
                    items(list, key = { it.id }) { m ->
                        Bubble(
                            m, chat, session, connected, acts = connected && canActCap, canAct = canAct,
                            extra = extra, pinned = pinned?.id == m.id,
                            onView = { viewing = it }, onReply = { replying = it }, onEdit = { editing = it },
                            onForward = { forwarding = it }, onInfo = { infoFor = it }, onReschedule = { rescheduling = it },
                            // The first one accepted: offer to accept the next ones without asking.
                            onAccepted = { if (!chat.group && !autoAccept) askAuto = true },
                        )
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
        // A phone older than 1.20.5 takes no actions: say so instead of hiding them silently.
        if (connected && !canActCap) Text(
            t("Aggiorna Kumo sul telefono (1.20.5 o successiva) per reagire, modificare ed eliminare i messaggi da qui."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 20.dp, top = 4.dp),
        )
        if (failed) Text(
            t("Il telefono non ha accettato il messaggio."), color = Danger, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 20.dp, top = 4.dp),
        )
        val outgoing by session.chats.outgoing.collectAsState()
        for (o in outgoing.filter { it.chat == chat.id }) OutgoingRow(o, session)
        // Timed and scheduled messages, voice notes (phone 1.20.6).
        var timer by remember(chat.id) { mutableStateOf<Long?>(null) }
        var timerMenu by remember { mutableStateOf(false) }
        var scheduling by remember(chat.id) { mutableStateOf(false) }
        val recording by app.kumo.desktop.account.VoiceRecorder.state.collectAsState()
        DisposableEffect(chat.id) { onDispose { app.kumo.desktop.account.VoiceRecorder.cancel() } }
        (recording as? app.kumo.desktop.account.VoiceRecorder.State.Failed)?.message?.let {
            Text(it, color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 20.dp, top = 4.dp))
        }
        timer?.takeIf { extra }?.let { ms ->
            Row(Modifier.padding(start = 20.dp, top = 4.dp).clickable { timer = null }, verticalAlignment = Alignment.CenterVertically) {
                Ic(com.example.tuio.ui.components.KumoIcons.Timer, 15.dp, Accent)
                Spacer(Modifier.width(6.dp))
                Text(t("I prossimi messaggi spariscono {0} dopo la lettura", timerLabel(ms)), color = Accent, style = MaterialTheme.typography.bodySmall)
            }
        }
        val scope = rememberCoroutineScope()
        val caps = (session.state.collectAsState().value as? PhoneState.Connected)?.caps.orEmpty()
        val canPut = LinkProtocol.CAP_PUT in caps
        var sendingFile by remember(chat.id) { mutableStateOf<java.io.File?>(null) }
        var polling by remember(chat.id) { mutableStateOf(false) }
        var locating by remember(chat.id) { mutableStateOf(false) }
        val older = t("Aggiorna Kumo sul telefono (1.20.3 o successiva) per inviare file, posizioni e sondaggi da qui.")
        replying?.let { r ->
            Row(Modifier.fillMaxWidth().background(Bar).padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                LinkedQuote(
                    app.kumo.desktop.link.QuoteItem(missing = false, mine = r.outgoing, sender = r.sender, kind = r.kind, text = r.text),
                    chat.name, chat.group, Modifier.weight(1f),
                )
                IconAction(DeskIcons.Close, t("Annulla la risposta"), { replying = null }, tint = TextSecondary, size = 18.dp)
            }
        }
        val r = recording as? app.kumo.desktop.account.VoiceRecorder.State.Recording
        if (r != null) Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(Danger, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text("%d:%02d".format(r.seconds / 60, r.seconds % 60), color = TextPrimary, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f).height(6.dp).background(SurfaceColor, RoundedCornerShape(3.dp))) {
                Box(Modifier.fillMaxWidth(kotlin.math.sqrt(r.level).coerceIn(0.02f, 1f)).fillMaxHeight().background(Accent, RoundedCornerShape(3.dp)))
            }
            Spacer(Modifier.width(12.dp))
            if (r.seconds >= app.kumo.desktop.account.VoiceRecorder.MAX_SECONDS) Text(t("Durata massima  "), color = TextSecondary)
            TextButton({ app.kumo.desktop.account.VoiceRecorder.cancel() }) { Text(t("Annulla"), color = TextSecondary) }
            Button({
                val ogg = app.kumo.desktop.account.VoiceRecorder.finish()
                // In memory to the phone, then wiped: never a file on this computer.
                if (ogg != null) scope.launch {
                    try { if (!session.chats.sendVoice(chat.id, ogg)) failed = true } finally { ogg.fill(0) }
                }
            }, enabled = connected, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Invia")) }
        } else Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val send = {
                if (connected && session.chats.sendText(draft, replying?.id, expireMs = timer.takeIf { extra })) { draft = ""; failed = false; replying = null }
            }
            var emoji by remember { mutableStateOf(false) }
            Box {
                IconAction(com.example.tuio.ui.components.KumoIcons.Emoji, t("Emoji"), { emoji = !emoji }, enabled = connected, tint = if (emoji) Accent else null)
                if (emoji) EmojiPanel(onPick = { e -> draft = (draft + e).take(10_000) }, onClose = { emoji = false })
            }
            val kumoIcons = com.example.tuio.ui.components.KumoIcons
            IconAction(kumoIcons.Attach, if (connected && !canPut) older else t("Invia un file"), {
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, t("Invia un file"), java.awt.FileDialog.LOAD)
                dialog.isVisible = true
                sendingFile = dialog.files.firstOrNull()
            }, enabled = connected && canPut)
            if (chat.group) IconAction(kumoIcons.Poll, if (connected && !canPut) older else t("Sondaggio"), { polling = true }, enabled = connected && canPut)
            IconAction(kumoIcons.Location, if (connected && !canPut) older else t("Invia una posizione"), { locating = true }, enabled = connected && canPut)
            if (extra) Box {
                IconAction(kumoIcons.Timer, t("Timer e invio programmato"), { timerMenu = true }, tint = if (timer != null) Accent else null)
                androidx.compose.material3.DropdownMenu(timerMenu, { timerMenu = false }) {
                    androidx.compose.material3.DropdownMenuItem(text = { Text(t("Senza timer")) }, onClick = { timer = null; timerMenu = false })
                    TIMER_CHOICES.forEach { ms ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(t("Sparisce {0} dopo la lettura", timerLabel(ms)), color = if (timer == ms) Accent else TextPrimary) },
                            onClick = { timer = ms; timerMenu = false },
                        )
                    }
                    androidx.compose.material3.HorizontalDivider()
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(t("Programma l'invio…")) }, enabled = draft.isNotBlank(),
                        onClick = { timerMenu = false; scheduling = true },
                    )
                }
            }
            OutlinedTextField(
                value = draft, onValueChange = { draft = it.take(10_000) },
                placeholder = { Text(if (connected) t("Scrivi un messaggio") else t("Il telefono non è raggiungibile"), color = TextSecondary) },
                enabled = connected,
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = SurfaceColor),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).onPreviewKeyEvent { e ->
                    // Enter sends, Shift+Enter goes to a new line.
                    if (e.key == Key.Enter && e.type == KeyEventType.KeyDown && !e.isShiftPressed) { send(); true } else false
                },
            )
            Spacer(Modifier.width(10.dp))
            if (draft.isBlank() && extra && canPut) RoundAction(kumoIcons.MicWhite, t("Registra un vocale"), { app.kumo.desktop.account.VoiceRecorder.start() })
            else Button(send, enabled = connected && draft.isNotBlank(), colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text(t("Invia"))
            }
        }
        if (scheduling) ScheduleDialog(onPick = { at ->
            scheduling = false
            if (connected && session.chats.sendText(draft, replying?.id, at = at)) { draft = ""; failed = false; replying = null }
        }, onClose = { scheduling = false })
        sendingFile?.let { f ->
            FileSendDialog(f, options = extra, onSend = { opts ->
                sendingFile = null
                scope.launch { session.chats.sendFile(chat.id, f, opts.caption, opts.expireMs, opts.viewOnce) }
            }, onClose = { sendingFile = null })
        }
        if (polling) NewPollDialog(
            onSend = { q, opts, multi -> polling = false; if (!session.chats.sendPoll(chat.id, q, opts, multi)) failed = true },
            onClose = { polling = false },
        )
        if (locating) LocationPicker(session.http, session.geocoder, onSend = { lat, lon, label ->
            locating = false
            if (!session.chats.sendLocation(chat.id, lat, lon, label)) failed = true
        }, onClose = { locating = false })
    }
}

/** A file going to the phone: progress and Cancel, or the failure with Close. */
@Composable
private fun OutgoingRow(o: app.kumo.desktop.link.Outgoing, session: PhoneSession) {
    Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (o.failed) Text(t("«{0}» non è stato inviato: il telefono non l'ha accettato o la connessione si è interrotta (massimo 100 MB).", o.name), color = Danger, style = MaterialTheme.typography.bodySmall)
            else {
                Text(t("Invio di «{0}» al telefono…", o.name), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(
                    progress = { if (o.size > 0) (o.sent.toFloat() / o.size).coerceIn(0f, 1f) else 0f },
                    color = Accent, modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        if (o.failed) TextButton({ session.chats.dismiss(o.req) }) { Text(t("Chiudi"), color = Accent) }
        else TextButton({ session.chats.cancelSend(o.req) }) { Text(t("Annulla"), color = Accent) }
    }
}

/**
 * A message of the linked chat. [acts] = the phone takes actions (1.20.4 or later, connected);
 * [canAct] = I can still write in this chat (react, edit, delete for everyone, vote).
 */
@Composable
private fun Bubble(
    m: MsgItem, chatItem: ChatItem, session: PhoneSession, connected: Boolean, acts: Boolean, canAct: Boolean,
    extra: Boolean, pinned: Boolean,
    onView: (MsgItem) -> Unit, onReply: (MsgItem) -> Unit, onEdit: (MsgItem) -> Unit,
    onForward: (MsgItem) -> Unit, onInfo: (MsgItem) -> Unit, onReschedule: (MsgItem) -> Unit, onAccepted: () -> Unit,
) {
    val group = chatItem.group
    val chat = chatItem.id
    if (m.pending) {
        LinkedPending(
            m, m.sender ?: chatItem.name, enabled = connected,
            onAccept = { if (session.chats.messageAction(m.id, LinkProtocol.A_ACCEPT)) onAccepted() },
            onReject = { session.chats.messageAction(m.id, LinkProtocol.A_REJECT) },
        )
        return
    }
    if (m.kind == LinkProtocol.K_EVENT) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(label(m.kind, m.text), color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.background(Bar, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
        }
        return
    }
    val hover = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val actions = @Composable {
        if (acts) LinkedMessageActions(
            m, session.chats, visible = hovered, canAct = canAct, onReply = onReply, onEdit = onEdit,
            extra = extra, pinned = pinned, onForward = onForward, onInfo = onInfo, onReschedule = onReschedule,
        )
    }
    Row(
        Modifier.fillMaxWidth().hoverable(hover),
        horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (m.outgoing) actions()
        Column(horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start) {
        Column(
            Modifier.widthIn(max = 560.dp)
                .background(if (m.outgoing) AccentDark else Bar, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            if (group && !m.outgoing && m.sender != null) {
                Text(m.sender, color = Accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            }
            m.quote?.let { LinkedQuote(it, chatItem.name, group, Modifier.padding(bottom = 4.dp)) }
            val place = remember(m.text) { if (m.kind == LinkProtocol.K_LOCATION) app.kumo.desktop.peer.parsePlainLocation(m.text) else null }
            var showPlace by remember(m.id) { mutableStateOf(false) }
            if (showPlace && place != null) LocationViewer(place, session.http) { showPlace = false }
            when {
                m.poll != null -> LinkedPoll(m.text, m.poll, canVote = acts && canAct) { choices ->
                    session.chats.messageAction(m.id, LinkProtocol.A_VOTE, mapOf("c" to choices.joinToString(",")))
                }
                place != null -> LocationBody(place, session.http) { showPlace = true }
                !isAttachment(m.kind) -> IconLabel(label(m.kind, m.text), color = TextPrimary)
                else -> Attachment(m, chat, session, connected, extra, onView)
            }
            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (m.starred) Ic(com.example.tuio.ui.components.KumoIcons.Star, 13.dp, TextSecondary, Modifier.padding(end = 4.dp), t("Importante"))
                m.expireMs?.let { ms ->
                    Ic(com.example.tuio.ui.components.KumoIcons.Timer, 13.dp, TextSecondary, Modifier.padding(end = 4.dp), t("Sparisce {0} dopo la lettura", timerLabel(ms)))
                }
                // A click shows the earlier versions (phone 1.20.6).
                if (m.edited) Text(
                    t("modificato  "), color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                    modifier = if (extra) Modifier.clickable { onInfo(m) } else Modifier,
                )
                Text(time(m.at), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                if (m.outgoing) TickMark(m.state, 16.dp, Modifier.padding(start = 4.dp))
            }
        }
            // A click shows who reacted (phone 1.20.6).
            Box(if (extra) Modifier.clickable { onInfo(m) } else Modifier) { LinkedReactions(m) }
        }
        if (!m.outgoing) actions()
    }
}

/** Videos from the phone are played from memory: larger ones can only be saved. */
private const val MAX_VIDEO_BYTES = 300 shl 20

private fun isAttachment(kind: String) = kind == LinkProtocol.K_PHOTO || kind == LinkProtocol.K_VIDEO ||
    kind == LinkProtocol.K_VOICE || kind == LinkProtocol.K_FILE

/** Photo / video thumbnail, voice note player or file, fetched from the phone on demand (memory only). */
@Composable
private fun Attachment(m: MsgItem, chat: Long, session: PhoneSession, connected: Boolean, extra: Boolean, onView: (MsgItem) -> Unit) {
    val chats = session.chats
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (m.kind) {
            LinkProtocol.K_PHOTO, LinkProtocol.K_VIDEO -> {
                val video = m.kind == LinkProtocol.K_VIDEO
                if (!m.media) IconLabel(t("{0} · non ancora sul telefono", label(m.kind, "")), color = TextSecondary)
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
                        if (video) Box(Modifier.size(52.dp).background(Color(0x99000000), CircleShape), contentAlignment = Alignment.Center) {
                            Ic(DeskIcons.Play, 26.dp, Color.White, contentDescription = t("Guarda"))
                        }
                    } else Box(
                        Modifier.size(300.dp, 180.dp).background(SurfaceColor, shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (missing || !connected) IconLabel(label(m.kind, ""), color = TextSecondary)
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
                    ) { Ic(if (mine) DeskIcons.Stop else DeskIcons.Play, 24.dp, Accent, contentDescription = if (mine) t("Ferma") else t("Ascolta")) }
                    Column(Modifier.width(220.dp)) {
                        IconLabel(t("🎤 Messaggio vocale"), color = TextPrimary)
                        when {
                            loading -> LinearProgressIndicator(color = Accent, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            mine -> LinearProgressIndicator(progress = { progress }, color = Accent, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            failed -> Text(t("Non riproducibile"), color = Danger, style = MaterialTheme.typography.labelSmall)
                            !m.media -> Text(t("Non ancora sul telefono"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                m.transcript?.let { Text(it, color = TextSecondary, fontStyle = FontStyle.Italic) }
            }
            else -> IconLabel("📄 ${Saves.displayName(m)}" + humanSize(m.size).let { if (it.isEmpty()) "" else "  ·  $it" }, color = TextPrimary)
        }
        if (m.media && m.save) SaveRow(m, chats, connected)
        if (!m.outgoing) PhoneDownloadRow(m, chats, connected && extra)
    }
}

/** A file the contact offered and the phone hasn't downloaded: fetched there, then shown here. */
@Composable
private fun PhoneDownloadRow(m: MsgItem, chats: app.kumo.desktop.link.LinkedChats, canAsk: Boolean) {
    when (m.state) {
        "OFFERED", "NO_SPACE" -> Row(verticalAlignment = Alignment.CenterVertically) {
            if (canAsk) OutlinedButton({ chats.messageAction(m.id, LinkProtocol.A_DOWNLOAD) }) {
                Text(t("Scarica sul telefono"), color = TextPrimary)
            }
            if (m.size > 0) Text("  ${humanSize(m.size)}", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            if (m.state == "NO_SPACE") Text(t("  Spazio esaurito sul telefono"), color = Danger, style = MaterialTheme.typography.labelSmall)
        }
        "REQUESTED", "RECEIVING" -> Text(t("Download sul telefono…"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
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
        title = { Text(t("File eseguibile")) },
        text = { Text(t("\"{0}\" è un programma o uno script: se lo apri può controllare questo computer. Salvalo solo se sai esattamente che cos'è e lo aspettavi.", Saves.displayName(m))) },
        confirmButton = { TextButton({ riskyConfirm = false; Saves.save(chats, m) }) { Text(t("Salva comunque"), color = Danger) } },
        dismissButton = { TextButton({ riskyConfirm = false }) { Text(t("Annulla")) } },
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (p != null) {
            LinearProgressIndicator(progress = { p }, color = Accent, modifier = Modifier.width(140.dp))
            Text(t("  Salvataggio…"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        } else {
            OutlinedButton({ if (Saves.isRisky(m)) riskyConfirm = true else Saves.save(chats, m) }, enabled = connected) {
                Text(if (m.kind == LinkProtocol.K_VIDEO) t("Salva il video…") else t("Salva…"), color = TextPrimary)
            }
            if (m.kind != LinkProtocol.K_FILE && m.size > 0) Text("  ${humanSize(m.size)}", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            if (m.id in failed) Text(t("  Non salvato"), color = Danger, style = MaterialTheme.typography.labelSmall)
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
            missing -> Text(t("Foto non disponibile"), color = TextSecondary)
            else -> CircularProgressIndicator(color = Accent)
        }
        Text(t("Clic per chiudere"), color = TextSecondary, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp))
    }
}

/** 16 kHz mono 16-bit: about 20 minutes. */
private const val MAX_VOICE_PCM = 40 shl 20

/** Text shown for a message kind (chat list previews and non-attachment bubbles). */
internal fun label(kind: String, text: String): String = when (kind) {
    LinkProtocol.K_PHOTO -> "📷 " + t("Foto") + text.prefixIfAny()
    LinkProtocol.K_VIDEO -> "🎬 " + t("Video") + text.prefixIfAny()
    LinkProtocol.K_VOICE -> "🎤 " + t("Messaggio vocale")
    LinkProtocol.K_FILE -> "📄 $text"
    LinkProtocol.K_POLL -> "📊 $text"
    LinkProtocol.K_LOCATION -> "📍 $text"
    // Written by the phone, in its language (calls, group notices, chat states).
    LinkProtocol.K_EVENT, LinkProtocol.K_NOTE -> text
    else -> text
}

/** Header subtitle as on the phone: "online" or when last seen (1:1 chats only). */
internal fun presence(c: ChatItem, now: Long): Pair<String, Boolean>? {
    if (c.online == null) return null
    if (c.online) return t("online") to true
    val seen = c.seen ?: return t("mai visto online") to false
    val minutes = ((now - seen) / 60_000).coerceAtLeast(0)
    val text = when {
        minutes < 1 -> t("ultimo accesso ora")
        minutes < 60 -> t("ultimo accesso {0} min fa", minutes)
        minutes < 24 * 60 -> t("ultimo accesso {0} h fa", minutes / 60)
        else -> t("ultimo accesso {0}", DateFormat.getDateInstance(DateFormat.SHORT, Lang.locale).format(Date(seen)))
    }
    return text to false
}

private fun String.prefixIfAny() = if (isBlank()) "" else " · $this"

internal fun time(at: Long) = DateFormat.getTimeInstance(DateFormat.SHORT, Lang.locale).format(Date(at))

internal fun shortTime(at: Long): String {
    if (at <= 0) return ""
    val then = Calendar.getInstance().apply { timeInMillis = at }
    val now = Calendar.getInstance()
    val sameDay = then.get(Calendar.YEAR) == now.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) time(at) else DateFormat.getDateInstance(DateFormat.SHORT).format(Date(at))
}
