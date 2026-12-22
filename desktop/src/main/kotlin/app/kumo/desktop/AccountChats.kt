package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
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
import com.example.tuio.ui.components.KumoIcons
import androidx.compose.foundation.border
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/** What the account's screen remembers while another tab is in front (the open chat). */
class AccountUi {
    var open by mutableStateOf<Long?>(null)
    var lastNotified: Long? = null
}

/**
 * Runs for every account, shown or not: notifications, unread count, clicks on a notification.
 * Notifications carry the contact's name only, never the text (desktop notifications are visible
 * on the screen and kept by the OS notification center).
 */
@Composable
fun AccountWatcher(
    service: AccountService, ui: AccountUi, shown: Boolean,
    notify: (Notice) -> Unit, notificationClicks: Flow<Unit>, onUnread: (Int) -> Unit,
) {
    val store = service.store
    val focused = LocalWindowInfo.current.isWindowFocused
    val inFront by rememberUpdatedState(focused && shown)
    LaunchedEffect(service) {
        service.node.incoming.collect { chat ->
            if (inFront && ui.open == chat) return@collect
            val contact = withContext(Dispatchers.IO) { store.contact(chat) } ?: return@collect
            if (contact.muted) return@collect
            // A hidden chat: no name, and a click doesn't open it.
            if (contact.hidden) { notify(Notice(chat, t("Kumo"), t("Nuovo messaggio"))); return@collect }
            ui.lastNotified = chat
            notify(Notice(chat, contact.name, t("Nuovo messaggio")))
        }
    }
    LaunchedEffect(service) {
        service.node.invites.collect { from ->
            val name = withContext(Dispatchers.IO) { store.contact(from)?.name } ?: return@collect
            notify(Notice(from, name, t("Invito a un gruppo")))
        }
    }
    LaunchedEffect(service) {
        service.node.peerRequests.collect { from ->
            val name = withContext(Dispatchers.IO) { store.contact(from)?.name } ?: return@collect
            notify(Notice(from, name, t("Richiesta di contatto da un gruppo")))
        }
    }
    LaunchedEffect(service) { notificationClicks.collect { ui.lastNotified?.let { ui.open = it } } }
    val changes by store.changes.collectAsState()
    val unread by produceState(0, changes) { value = withContext(Dispatchers.IO) { store.chats().sumOf { it.unread } } }
    LaunchedEffect(unread) { onUnread(unread) }
}

/** Colour of the account's dot, and what it means (shown on hover, never as text in the header). */
fun AccountState.dot(): Pair<Color, String> = when (this) {
    AccountState.Reachable -> Online to t("Raggiungibile attraverso Tor")
    is AccountState.Error -> Danger to message
    AccountState.WaitingTor -> Waiting to t("In attesa di Tor")
    AccountState.Publishing -> Waiting to t("Pubblicazione dell'indirizzo")
    AccountState.Checking -> Waiting to t("Verifica che l'indirizzo sia raggiungibile")
}

/** The desktop account: its own contacts and 1:1 chats, over Tor. */
@Composable
fun AccountChats(service: AccountService, ui: AccountUi, lock: app.kumo.desktop.lock.AppLock) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val hiddenShown by lock.hiddenShown.collectAsState()
    val pinSet by lock.pin.isSet.collectAsState()
    // The list and the archived chats: an archived chat can stay open while it is archived.
    // Hidden chats only after the Kumo PIN in the search (until Kumo locks).
    val all by produceState<List<ChatSummary>?>(null, changes, hiddenShown) {
        value = withContext(Dispatchers.IO) {
            store.chats() + store.chats(archived = true) + listOfNotNull(store.vaultChat()) +
                if (hiddenShown) store.chats(hidden = true) else emptyList()
        }
    }
    var showArchived by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var starredOpen by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Long?>(null) }
    val chats = all?.filter { !it.contact.isVault && if (hiddenShown) it.contact.hidden else !it.contact.hidden && it.contact.archived == showArchived }
    val archivedCount = all?.count { it.contact.archived && !it.contact.hidden } ?: 0
    // The Kumo PIN typed in the search shows the hidden chats (nothing tells that it was a PIN otherwise).
    LaunchedEffect(query) {
        val typed = query.trim()
        if (!pinSet || !app.kumo.desktop.lock.KumoPin.isValid(typed)) return@LaunchedEffect
        kotlinx.coroutines.delay(400)
        if (lock.revealHidden(typed)) query = ""
    }
    val connected by service.node.connected.collectAsState()
    val state by service.state.collectAsState()
    var open by ui::open
    var inviting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var newGroup by remember { mutableStateOf(false) }

    val groupInvites by produceState<List<app.kumo.desktop.peer.GroupInvite>>(emptyList(), changes) {
        value = withContext(Dispatchers.IO) { service.node.groups.invites() }
    }
    val peerRequests by produceState<List<app.kumo.desktop.peer.GroupStore.PeerRequest>>(emptyList(), changes) {
        value = withContext(Dispatchers.IO) { service.node.groups.peerRequests() }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(360.dp).fillMaxHeight().background(SurfaceColor)) {
            Column(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (dot, meaning) = state.dot()
                    StatusDot(dot, meaning)
                    Spacer(Modifier.width(10.dp))
                    val name by service.name.collectAsState()
                    Text(
                        name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ inviting = true }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Invita")) }
                    TextButton({ adding = true }) { Text(t("Ho un invito"), color = Accent) }
                    TextButton({ newGroup = true }) { Text(t("Nuovo gruppo"), color = Accent) }
                }
                SearchField(query, t("Cerca nelle chat")) { query = it }
            }
            HorizontalDivider(color = Bar)
            if (query.trim().length >= 2) {
                SearchResults(store, query, contactId = null, chats = all.orEmpty(), includeHidden = hiddenShown) { m -> open = m.contactId; showArchived = all?.firstOrNull { it.contact.id == m.contactId }?.contact?.archived == true; query = "" }
                return@Column
            }
            if (hiddenShown) ListLink(t("←  Chat nascoste (chiudi)")) { lock.hideHidden() }
            else if (showArchived) ListLink(t("←  Chat archiviate ({0})", archivedCount)) { showArchived = false }
            else {
                if (archivedCount > 0) ListLink(t("Archiviate ({0})", archivedCount)) { showArchived = true }
                ListLink(t("Messaggi importanti"), KumoIcons.Star) { starredOpen = true }
                ListLink(t("Cassaforte"), KumoIcons.Lock) { scope.launch { open = withContext(Dispatchers.IO) { store.vaultId() }; store.changed() } }
            }
            groupInvites.forEach { inv ->
                GroupInviteRow(inv,
                    onAccept = { scope.launch { withContext(Dispatchers.IO) { service.node.groups.acceptInvite(inv.id) }?.let { service.node.wake(it) } } },
                    onDecline = { scope.launch { withContext(Dispatchers.IO) { service.node.groups.declineInvite(inv.id) }?.let { service.node.wake(it) } } },
                )
                HorizontalDivider(color = Bar)
            }
            peerRequests.forEach { req ->
                PeerRequestRow(req,
                    onAccept = {
                        scope.launch {
                            if (withContext(Dispatchers.IO) { service.node.groups.acceptPeerRequest(req.contactId) }) {
                                service.node.wake(req.contactId); open = req.contactId
                            }
                        }
                    },
                    onDecline = { scope.launch { withContext(Dispatchers.IO) { service.node.groups.declinePeerRequest(req.contactId) } } },
                )
                HorizontalDivider(color = Bar)
            }
            val list = chats
            Box(Modifier.fillMaxSize()) {
            when {
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                list.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(t("Nessun contatto. Usa \"Invita\" per mandare un invito, oppure \"Ho un invito\" per incollare quello che hai ricevuto."), color = TextSecondary)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.contact.id }) { c ->
                        ChatRowMenu(service, c, canHide = pinSet, onDetails = { details = c.contact.id }) {
                            AccountChatRow(store, c, c.contact.id == open, c.contact.id in connected) { open = c.contact.id }
                        }
                    }
                }
            }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Bar))
        Box(Modifier.weight(1f).fillMaxHeight().background(ChatBackground)) {
            val chat = all?.firstOrNull { it.contact.id == open }
            if (chat == null) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(t("Kumo"), color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                    Text(t("Messaggi cifrati da un capo all'altro, solo attraverso Tor."), color = TextSecondary)
                }
            } else AccountConversation(service, chat, chat.contact.id in connected, changes, onDetails = { details = chat.contact.id })
        }
    }
    details?.let { id -> ContactDetailsDialog(service, id, onDeleted = { if (open == id) open = null }) { details = null } }
    if (starredOpen) StarredDialog(store, all.orEmpty(), hiddenShown, onOpen = { m -> starredOpen = false; open = m.contactId }) { starredOpen = false }
    if (inviting) InviteDialog(service) { inviting = false }
    if (newGroup) NewGroupDialog(service, onCreated = { id -> newGroup = false; open = id }) { newGroup = false }
    if (adding) AddInviteDialog(service, onAdded = { id -> adding = false; open = id }) { adding = false }
}

/** My contacts to choose from, at most [room] of them. */
@Composable
private fun ContactChecklist(
    candidates: List<app.kumo.desktop.peer.GroupStore.Candidate>?, chosen: Set<Long>, room: Int, onToggle: (Long) -> Unit,
) {
    when {
        candidates == null -> CircularProgressIndicator(color = Accent)
        candidates.isEmpty() -> Text(t("Nessun contatto da invitare."), color = TextSecondary)
        else -> Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            candidates.forEach { c ->
                val on = c.id in chosen
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = on || chosen.size < room) { onToggle(c.id) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Checkbox(
                        on, { onToggle(c.id) }, enabled = on || chosen.size < room,
                        colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = Accent),
                    )
                    Text(c.name, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ContactPicker(
    title: String, confirm: String, room: Int,
    load: () -> List<app.kumo.desktop.peer.GroupStore.Candidate>, onDone: (List<Long>) -> Unit,
) {
    val candidates by produceState<List<app.kumo.desktop.peer.GroupStore.Candidate>?>(null) { value = withContext(Dispatchers.IO) { load() } }
    var chosen by remember { mutableStateOf(emptySet<Long>()) }
    AlertDialog(
        onDismissRequest = { onDone(emptyList()) },
        title = { Text(title) },
        text = {
            Column(Modifier.width(380.dp)) {
                ContactChecklist(candidates, chosen, room) { id -> chosen = if (id in chosen) chosen - id else chosen + id }
                Spacer(Modifier.height(8.dp))
                Text(t("Entrano quando accettano l'invito. Possono invitare solo gli amministratori."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ onDone(chosen.toList()) }, enabled = chosen.isNotEmpty()) { Text(confirm, color = Accent) } },
        dismissButton = { TextButton({ onDone(emptyList()) }) { Text(t("Annulla")) } },
    )
}

/** A new group with me as admin: name and the contacts to invite. */
@Composable
private fun NewGroupDialog(service: AccountService, onCreated: (Long) -> Unit, onClose: () -> Unit) {
    val groups = service.node.groups
    val candidates by produceState<List<app.kumo.desktop.peer.GroupStore.Candidate>?>(null) { value = withContext(Dispatchers.IO) { groups.invitable(-1) } }
    var name by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(emptySet<Long>()) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Nuovo gruppo")) },
        text = {
            Column(Modifier.width(400.dp)) {
                OutlinedTextField(name, { name = it.take(40) }, label = { Text(t("Nome del gruppo")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text(t("Invita (fino a {0})", app.kumo.desktop.peer.GroupStore.MAX_MEMBERS - 1), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
                ContactChecklist(candidates, chosen, app.kumo.desktop.peer.GroupStore.MAX_MEMBERS - 1) { id -> chosen = if (id in chosen) chosen - id else chosen + id }
                Spacer(Modifier.height(8.dp))
                Text(
                    t("Sarai l'amministratore. Il gruppo non ha server: ogni messaggio va, firmato e cifrato, direttamente a ogni membro attraverso Tor."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton({
                scope.launch {
                    val id = withContext(Dispatchers.IO) { runCatching { groups.createGroup(name, chosen.toList()) }.getOrNull() }
                    if (id != null) { service.node.wakeAll(); onCreated(id) }
                }
            }, enabled = name.isNotBlank() && chosen.isNotEmpty()) { Text(t("Crea"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** A group invite from a contact: joining only sends my keys to the members; nothing is shared before "Accetta". */
@Composable
private fun GroupInviteRow(inv: app.kumo.desktop.peer.GroupInvite, onAccept: () -> Unit, onDecline: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Bar.copy(alpha = 0.5f)).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Ic(KumoIcons.Group, 24.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(inv.groupName, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (inv.accepted) t("Accettato: in attesa della lista dei membri…")
                else t("Invito da {0} · {1} membri", inv.fromName, inv.members),
                color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!inv.accepted) {
            TextButton(onDecline) { Text(t("Rifiuta"), color = TextSecondary) }
            TextButton(onAccept) { Text(t("Accetta"), color = Accent) }
        } else TextButton(onDecline) { Text(t("Annulla"), color = TextSecondary) }
    }
}

/** A group member (not my contact) asks to add each other: accepting makes them an unverified contact. */
@Composable
private fun PeerRequestRow(req: app.kumo.desktop.peer.GroupStore.PeerRequest, onAccept: () -> Unit, onDecline: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Bar.copy(alpha = 0.5f)).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Ic(KumoIcons.PersonAdd, 24.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(req.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                req.groupName?.takeIf { it.isNotBlank() }?.let { t("Vuole aggiungerti ai contatti · dal gruppo «{0}»", it) }
                    ?: t("Vuole aggiungerti ai contatti"),
                color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onDecline) { Text(t("Rifiuta"), color = TextSecondary) }
        TextButton(onAccept) { Text(t("Accetta"), color = Accent) }
    }
}

/**
 * Decoded profile photos, in memory only, keyed by account, contact and photo version (contact ids
 * restart from 1 in every account: without the store, one account would show another's photos).
 */
private object Avatars {
    private val cache = object : LinkedHashMap<Triple<Any, Long, Long>, ImageBitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Triple<Any, Long, Long>, ImageBitmap>) = size > 64
    }
    @Synchronized fun get(k: Triple<Any, Long, Long>) = cache[k]
    @Synchronized fun put(k: Triple<Any, Long, Long>, b: ImageBitmap) { cache[k] = b }
}

/** The contact's photo if they shared one, else their initial (groups and the Vault: an icon). */
@Composable
private fun ContactAvatar(store: app.kumo.desktop.peer.PeerStore, contact: app.kumo.desktop.peer.Contact, modifier: Modifier) {
    val key = Triple<Any, Long, Long>(store, contact.id, contact.photoTs)
    val photo by produceState(Avatars.get(key), key) {
        value = Avatars.get(key) // a new version (or none) replaces the old picture at once
        if (value == null && contact.photoTs > 0) value = withContext(Dispatchers.IO) {
            store.contactPhoto(contact.id)?.let(app.kumo.desktop.account.ProfilePhoto::toImage)?.toComposeImageBitmap()
        }?.also { Avatars.put(key, it) }
    }
    Box(modifier.clip(CircleShape).background(AccentDark, CircleShape), contentAlignment = Alignment.Center) {
        val p = photo
        when {
            p != null -> androidx.compose.foundation.Image(
                p, contentDescription = contact.name, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize(),
            )
            contact.isGroup -> Ic(KumoIcons.Group, 24.dp)
            contact.isVault -> Ic(KumoIcons.Lock, 22.dp)
            else -> Text(contact.name.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun AccountChatRow(store: app.kumo.desktop.peer.PeerStore, c: ChatSummary, selected: Boolean, online: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(ChatRowShape)
            .background(if (selected) Bar else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp)) {
            ContactAvatar(store, c.contact, Modifier.fillMaxSize())
            if (online && !c.contact.isGroup) Box(
                Modifier.align(Alignment.BottomEnd).size(13.dp).background(SurfaceColor, CircleShape).padding(2.dp).background(Online, CircleShape),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.contact.name, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (c.contact.muted) Ic(KumoIcons.Mute, 15.dp, TextSecondary, Modifier.padding(end = 4.dp))
                if (c.contact.pinned) Ic(KumoIcons.Pin, 15.dp, TextSecondary, Modifier.padding(end = 4.dp))
                Text(shortTime(c.last?.timestamp ?: 0), color = if (c.unread > 0) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val draft = c.contact.draft?.takeIf { !selected }
                val last = c.last
                val mod = Modifier.weight(1f)
                when {
                    draft != null -> PreviewLine(t("Bozza: {0}", draft.lineSequence().first()), modifier = mod)
                    !c.contact.isGroup && !c.contact.active -> PreviewLine(t("In attesa del primo collegamento…"), modifier = mod)
                    last == null -> Spacer(mod)
                    last.outgoing && last.kind != "NOTICE" -> PreviewLine(preview(last), state = last.state, modifier = mod)
                    last.senderName != null && last.kind != "NOTICE" -> PreviewLine(preview(last), prefix = last.senderName + ": ", modifier = mod)
                    else -> PreviewLine(preview(last), modifier = mod)
                }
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
private fun AccountConversation(service: AccountService, chat: ChatSummary, online: Boolean, changes: Long, onDetails: () -> Unit) {
    val store = service.store
    val id = chat.contact.id
    val messages by produceState<List<ChatMessage>?>(null, id, changes) { value = withContext(Dispatchers.IO) { store.messages(id) } }
    val focused = LocalWindowInfo.current.isWindowFocused
    // The draft is kept in the encrypted database: it is still there after closing Kumo.
    var draft by remember(id) { mutableStateOf(chat.contact.draft.orEmpty()) }
    LaunchedEffect(id, draft) {
        kotlinx.coroutines.delay(700)
        withContext(Dispatchers.IO) { store.saveDraft(id, draft) }
    }
    val vault = chat.contact.isVault
    val oneToOne = !chat.contact.isGroup && !vault
    var timer by remember(id) { mutableStateOf<Long?>(null) }
    var timerMenu by remember(id) { mutableStateOf(false) }
    var scheduling by remember(id) { mutableStateOf(false) }
    var editing by remember(id) { mutableStateOf<ChatMessage?>(null) }
    var forwarding by remember(id) { mutableStateOf<ChatMessage?>(null) }
    var sendingFile by remember(id) { mutableStateOf<java.io.File?>(null) }
    var info by remember(id) { mutableStateOf<String?>(null) }
    var safety by remember(id) { mutableStateOf(false) }
    var searching by remember(id) { mutableStateOf(false) }
    var chatQuery by remember(id) { mutableStateOf("") }
    var deleting by remember(id) { mutableStateOf(false) }
    var sendError by remember(id) { mutableStateOf<String?>(null) }
    var viewing by remember(id) { mutableStateOf<ChatMessage?>(null) }
    var replying by remember(id) { mutableStateOf<ChatMessage?>(null) }
    var choosingWall by remember(id) { mutableStateOf(false) }
    var locating by remember(id) { mutableStateOf(false) }
    var wallPhoto by remember(id) { mutableStateOf<ChatMessage?>(null) }
    val wallSpec by produceState("", id, changes) { value = withContext(Dispatchers.IO) { app.kumo.desktop.account.Wallpapers.forChat(store, id) } }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val groups = service.node.groups
    val isGroup = chat.contact.isGroup
    val group by produceState<app.kumo.desktop.peer.GroupInfo?>(null, id, changes) {
        value = if (isGroup) withContext(Dispatchers.IO) { groups.group(id) } else null
    }
    val names by produceState(emptyMap<String, String>(), id, changes) {
        value = if (isGroup) withContext(Dispatchers.IO) { groups.mentionNames(id) } else emptyMap()
    }
    val groupReactions by produceState(emptyMap<Long, List<String>>(), id, changes) {
        value = if (isGroup) withContext(Dispatchers.IO) { groups.reactions(id) } else emptyMap()
    }
    val polls by produceState(emptyMap<Long, app.kumo.desktop.peer.PollView>(), id, changes) {
        value = if (isGroup) withContext(Dispatchers.IO) { groups.polls(id) } else emptyMap()
    }
    val canWrite = !isGroup || group?.isActive == true
    var members by remember(id) { mutableStateOf(false) }
    var polling by remember(id) { mutableStateOf(false) }
    var leaving by remember(id) { mutableStateOf(false) }
    // Seen while in front of the user: disappearing messages start their countdown now (and,
    // only if the user opted in, a read receipt is sent).
    LaunchedEffect(id, focused, chat.unread) {
        if (focused && chat.unread > 0) {
            withContext(Dispatchers.IO) { if (isGroup) groups.markSeen(id) else store.markSeen(id) }
            service.node.wake(id)
        }
    }
    // Leaving the chat stops the player and throws away an unsent recording (the microphone closes).
    DisposableEffect(id) { onDispose { app.kumo.desktop.account.VoicePlayer.stop(); app.kumo.desktop.account.VoiceRecorder.cancel() } }
    val recording by app.kumo.desktop.account.VoiceRecorder.state.collectAsState()
    val sendAt = { at: Long? ->
        val ok = draft.isNotBlank() && (
            if (isGroup) groups.sendText(id, draft, replying?.uuid)
            else store.sendText(id, draft, replying?.uuid, expireMs = timer.takeIf { oneToOne }, scheduledAt = at.takeIf { oneToOne })
        )
        if (ok) {
            draft = ""; replying = null; service.node.wake(id)
            if (at != null) info = t("Programmato per {0}.", dateTime(at))
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            ContactAvatar(store, chat.contact, Modifier.size(40.dp).clickable(onClick = onDetails))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).clickable(onClick = onDetails)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(chat.contact.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                    if (chat.contact.verified) {
                        Ic(KumoIcons.Shield, 16.dp, Accent, Modifier.padding(start = 8.dp, end = 3.dp))
                        Text(t("verificato"), color = Accent, style = MaterialTheme.typography.labelSmall)
                    }
                    if (chat.contact.muted) Ic(KumoIcons.Mute, 15.dp, TextSecondary, Modifier.padding(start = 8.dp))
                }
                if (vault) Text(t("solo su questo computer · mai inviata"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                else if (isGroup) Text(
                    group?.let { g -> if (g.isActive) t("{0} membri", g.members.size) else t("Non fai più parte del gruppo") }.orEmpty(),
                    color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                ) else Text(
                    when {
                        !chat.contact.active -> t("In attesa del primo collegamento")
                        online -> t("collegato")
                        else -> t("i messaggi partono quando è raggiungibile")
                    },
                    color = if (online) Accent else TextSecondary, style = MaterialTheme.typography.labelSmall,
                )
            }
            if (isGroup) {
                IconAction(KumoIcons.Search, t("Cerca nella chat"), { searching = !searching })
                IconAction(KumoIcons.Group, t("Membri"), { members = true }, enabled = group != null)
                if (group?.isActive == true) IconAction(KumoIcons.Exit, t("Esci dal gruppo"), { leaving = true })
                else IconAction(KumoIcons.Delete, t("Elimina"), { deleting = true })
            } else if (vault) {
                IconAction(KumoIcons.Search, t("Cerca nella chat"), { searching = !searching })
            } else {
                val callState by service.calls.state.collectAsState()
                val free = callState == app.kumo.desktop.call.CallState.Idle || callState is app.kumo.desktop.call.CallState.Ended
                if (chat.contact.kind == "CONTACT" && !chat.contact.callsOff) {
                    IconAction(KumoIcons.Phone, t("Chiama"), { service.calls.start(id) }, enabled = free)
                    // Only where this computer can show video (decoder and sandbox present).
                    if (service.calls.canVideo) IconAction(KumoIcons.Video, t("Videochiamata"), { service.calls.start(id, video = true) }, enabled = free)
                }
                IconAction(KumoIcons.Search, t("Cerca nella chat"), { searching = !searching })
                IconAction(KumoIcons.Shield, t("Codice di sicurezza"), { safety = true })
                IconAction(KumoIcons.Info, t("Scheda del contatto"), onDetails)
            }
            IconAction(KumoIcons.Palette, t("Sfondo"), { choosingWall = true })
        }
        if (vault) Text(
            t("La tua cassaforte: note, foto e file restano cifrati SOLO su questo computer e non vengono mai inviati a nessuno."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 4.dp),
        )
        if (searching) Box(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 20.dp, vertical = 4.dp)) {
            SearchField(chatQuery, t("Cerca in questa chat")) { chatQuery = it }
        }
        val list = messages
        val listState = rememberLazyListState()
        var jumpTo by remember(id) { mutableStateOf<Long?>(null) }
        LaunchedEffect(list?.lastOrNull()?.id) { if (!list.isNullOrEmpty() && jumpTo == null) listState.scrollToItem(list.size) }
        LaunchedEffect(jumpTo, list) {
            val target = jumpTo ?: return@LaunchedEffect
            val i = list?.indexOfFirst { it.id == target } ?: -1
            if (i >= 0) listState.scrollToItem(i + 1)
            jumpTo = null
        }
        val byUuid = remember(list) { list?.associateBy { it.uuid } ?: emptyMap() }
        chat.contact.pinnedMsg?.let { byUuid[it] }?.let { p ->
            PinnedBar(
                preview(p, names).lineSequence().firstOrNull().orEmpty(),
                onJump = { jumpTo = p.id },
                onUnpin = { scope.launch { withContext(Dispatchers.IO) { store.setPinnedMessage(id, null) }; service.node.wake(id) } },
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            ChatBackdrop(store, wallSpec, Modifier.matchParentSize())
            if (searching && chatQuery.trim().length >= 2) {
                SearchResults(store, chatQuery, contactId = id, chats = listOf(chat)) { m -> searching = false; chatQuery = ""; jumpTo = m.id }
            } else if (list == null) CircularProgressIndicator(color = Accent, modifier = Modifier.align(Alignment.Center))
            else SelectionContainer {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item(key = "top") { Spacer(Modifier.height(8.dp)) }
                    items(list, key = { it.id }) { m ->
                        AccountBubble(
                            m, service, chat.contact.name, quoted = m.replyTo?.let { byUuid[it] ?: MISSING },
                            names = names, others = if (isGroup) groupReactions[m.id].orEmpty() else listOfNotNull(m.peerReaction),
                            canAct = canWrite, poll = polls[m.id],
                            onVote = { choices ->
                                scope.launch { withContext(Dispatchers.IO) { groups.vote(m.id, choices) }; service.node.wake(id) }
                            },
                            onView = { viewing = it }, onReply = { replying = it },
                            pinned = m.uuid == chat.contact.pinnedMsg, oneToOne = oneToOne, vault = vault,
                            onAction = { a ->
                                when (a) {
                                    MessageAction.COPY -> java.awt.Toolkit.getDefaultToolkit().systemClipboard
                                        .setContents(java.awt.datatransfer.StringSelection(displayBody(m.body, names)), null)
                                    MessageAction.FORWARD -> forwarding = m
                                    MessageAction.EDIT -> editing = m
                                    MessageAction.WALLPAPER -> wallPhoto = m
                                    else -> scope.launch {
                                        withContext(Dispatchers.IO) {
                                            when (a) {
                                                MessageAction.PIN -> store.setPinnedMessage(id, m.uuid)
                                                MessageAction.UNPIN -> store.setPinnedMessage(id, null)
                                                MessageAction.SEND_NOW -> store.sendScheduledNow(m.id)
                                                MessageAction.DELETE_ME -> store.deleteForMe(m.id)
                                                MessageAction.DELETE_ALL -> store.deleteForEveryone(m.id)
                                                else -> Unit
                                            }
                                        }
                                        service.node.wake(id)
                                    }
                                }
                            },
                            onStar = { scope.launch { withContext(Dispatchers.IO) { store.setStarred(m.id, !m.starred) } } },
                            onReact = { e ->
                                scope.launch {
                                    withContext(Dispatchers.IO) { if (isGroup) groups.setReaction(m.id, e) else store.setReaction(m.id, e) }
                                    service.node.wake(id)
                                }
                            },
                        )
                    }
                    item(key = "bottom") { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
        (sendError ?: (recording as? app.kumo.desktop.account.VoiceRecorder.State.Failed)?.message)?.let {
            Text(it, color = Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 20.dp, top = 4.dp))
        }
        info?.let {
            LaunchedEffect(it) { kotlinx.coroutines.delay(4000); info = null }
            Text(it, color = Accent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 20.dp, top = 4.dp))
        }
        timer?.takeIf { oneToOne }?.let { t ->
            Row(Modifier.padding(start = 20.dp, top = 4.dp).clickable { timer = null }, verticalAlignment = Alignment.CenterVertically) {
                Ic(KumoIcons.Timer, 15.dp, Accent)
                Spacer(Modifier.width(6.dp))
                Text(t("I prossimi messaggi spariscono {0} dopo la lettura", timerLabel(t)), color = Accent, style = MaterialTheme.typography.bodySmall)
            }
        }
        replying?.let { r ->
            Row(Modifier.fillMaxWidth().background(Bar).padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Quote(r, chat.contact.name, Modifier.weight(1f), names)
                IconAction(DeskIcons.Close, t("Annulla la risposta"), { replying = null }, tint = TextSecondary, size = 18.dp)
            }
        }
        if (!canWrite) Text(
            t("Non fai più parte di questo gruppo: non puoi scrivere."), color = TextSecondary,
            modifier = Modifier.fillMaxWidth().background(Bar).padding(16.dp),
        ) else if (recording is app.kumo.desktop.account.VoiceRecorder.State.Recording) {
            val r = recording as app.kumo.desktop.account.VoiceRecorder.State.Recording
            Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(Danger, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text("%d:%02d".format(r.seconds / 60, r.seconds % 60), color = TextPrimary, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f).height(6.dp).background(SurfaceColor, RoundedCornerShape(3.dp))) {
                    Box(Modifier.fillMaxWidth(kotlin.math.sqrt(r.level).coerceIn(0.02f, 1f)).fillMaxHeight().background(Accent, RoundedCornerShape(3.dp)))
                }
                Spacer(Modifier.width(12.dp))
                if (r.seconds >= app.kumo.desktop.account.VoiceRecorder.MAX_SECONDS) Text(t("Durata massima  "), color = TextSecondary)
                TextButton({ app.kumo.desktop.account.VoiceRecorder.cancel() }) { Text(t("Annulla"), color = TextSecondary) }
                Button({
                    val ogg = app.kumo.desktop.account.VoiceRecorder.finish()
                    if (ogg != null) scope.launch {
                        sendError = withContext(Dispatchers.IO) {
                            runCatching { app.kumo.desktop.account.AccountFiles.sendVoice(store, id, ogg, groups.takeIf { isGroup }) }
                                .fold({ null }, { t("Il vocale non è stato inviato.") })
                        }
                        ogg.fill(0)
                        service.node.wake(id)
                    }
                }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Invia")) }
            }
        } else Row(Modifier.fillMaxWidth().background(Bar).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val send = { sendAt(null) }
            var emoji by remember { mutableStateOf(false) }
            Box {
                IconAction(KumoIcons.Emoji, t("Emoji"), { emoji = !emoji }, tint = if (emoji) Accent else null)
                if (emoji) EmojiPanel(onPick = { e -> draft = (draft + e).take(10_000) }, onClose = { emoji = false })
            }
            IconAction(KumoIcons.Attach, t("Invia un file"), {
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, t("Invia un file"), java.awt.FileDialog.LOAD)
                dialog.isVisible = true
                sendingFile = dialog.files.firstOrNull()
            })
            if (isGroup) IconAction(KumoIcons.Poll, t("Sondaggio"), { polling = true })
            IconAction(KumoIcons.Location, t("Invia una posizione"), { locating = true })
            if (oneToOne) Box {
                IconAction(KumoIcons.Timer, t("Timer e invio programmato"), { timerMenu = true }, tint = if (timer != null) Accent else null)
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
                placeholder = { Text(t("Scrivi un messaggio"), color = TextSecondary) },
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = SurfaceColor),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).onPreviewKeyEvent { e ->
                    if (e.key == Key.Enter && e.type == KeyEventType.KeyDown && !e.isShiftPressed) { send(); true } else false
                },
            )
            Spacer(Modifier.width(10.dp))
            if (draft.isBlank()) RoundAction(KumoIcons.MicWhite, t("Registra un vocale"), { app.kumo.desktop.account.VoiceRecorder.start() })
            else RoundAction(KumoIcons.SendPlane, t("Invia"), send)
        }
    }
    viewing?.let { v ->
        val close = {
            viewing = null
            // "View once": closed = gone (the file is deleted, the sender is told if receipts are on).
            if (v.viewOnce == 1 && !v.outgoing) scope.launch { withContext(Dispatchers.IO) { store.markViewOnceOpened(v.id) }; service.node.wake(id) }
        }
        val f = v.file
        if (f != null && isVideo(f.mime)) VideoViewer(
            if (v.viewOnce != 0) t("Video «visualizza una volta»") else f.name,
            open = { withContext(Dispatchers.IO) { app.kumo.desktop.account.AccountFiles.videoSource(store, f) } },
            onClose = close,
        ) else PhotoViewer(service, v, close)
    }
    if (scheduling) ScheduleDialog(onPick = { at -> scheduling = false; sendAt(at) }, onClose = { scheduling = false })
    editing?.let { m ->
        EditDialog(m, onSave = { t ->
            editing = null
            scope.launch { withContext(Dispatchers.IO) { store.editMyMessage(m.id, t) }; service.node.wake(id) }
        }, onClose = { editing = null })
    }
    forwarding?.let { m -> ForwardDialog(service, m, from = id) { r -> forwarding = null; r?.let { info = it } } }
    if (choosingWall) WallpaperDialog(store, id) { choosingWall = false }
    if (locating) LocationPicker(service.http, service.geocoder, onSend = { lat, lon, label ->
        locating = false
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (isGroup) groups.sendLocation(id, lat, lon, label, replying?.uuid)
                else app.kumo.desktop.peer.Locations.encode(lat, lon, label)?.let {
                    store.sendText(id, it, replying?.uuid, expireMs = timer.takeIf { oneToOne })
                } ?: false
            }
            if (ok) { replying = null; service.node.wake(id) } else sendError = t("La posizione non è stata inviata.")
        }
    }, onClose = { locating = false })
    wallPhoto?.let { m -> WallpaperDialog(store, id, fromPhoto = m) { wallPhoto = null } }
    sendingFile?.let { f ->
        FileSendDialog(f, options = oneToOne, onSend = { opts ->
            sendingFile = null
            scope.launch {
                sendError = withContext(Dispatchers.IO) {
                    runCatching { app.kumo.desktop.account.AccountFiles.send(store, id, f, groups.takeIf { isGroup }, opts) }
                        .fold({ null }, { t("Il file non è stato inviato (massimo 100 MB).") })
                }
                service.node.wake(id)
            }
        }, onClose = { sendingFile = null })
    }
    if (polling) NewPollDialog(
        onSend = { q, opts, multi ->
            polling = false
            scope.launch { if (withContext(Dispatchers.IO) { groups.sendPoll(id, q, opts, multi) }) service.node.wake(id) }
        },
        onClose = { polling = false },
    )
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(t("Eliminare {0}?", chat.contact.name)) },
        text = {
            Text(
                if (isGroup) t("La chat del gruppo e i suoi file spariscono da questo computer.")
                else t("La chat e i file spariscono da questo computer e il contatto non potrà più collegarsi (servirebbe un nuovo invito)."),
            )
        },
        confirmButton = { TextButton({
            deleting = false
            scope.launch { withContext(Dispatchers.IO) { if (isGroup) groups.deleteGroup(id) else store.deleteContact(id) } }
        }) { Text(t("Elimina"), color = Danger) } },
        dismissButton = { TextButton({ deleting = false }) { Text(t("Annulla")) } },
    )
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text(t("Uscire da {0}?", chat.contact.name)) },
        text = {
            Text(t("Gli altri membri vengono avvisati e non riceverai più i messaggi del gruppo. La chat resta su questo computer finché non la elimini."))
        },
        confirmButton = { TextButton({
            leaving = false
            scope.launch { withContext(Dispatchers.IO) { groups.leave(id) }; service.node.wake(id) }
        }) { Text(t("Esci"), color = Danger) } },
        dismissButton = { TextButton({ leaving = false }) { Text(t("Annulla")) } },
    )
    if (members) group?.let { g ->
        val admin = g.iAmAdmin
        val pendingList by produceState(emptyList<app.kumo.desktop.peer.GroupStore.Candidate>(), id, changes) {
            value = if (admin) withContext(Dispatchers.IO) { groups.pending(id) } else emptyList()
        }
        val relations by produceState(emptyMap<String, app.kumo.desktop.peer.GroupStore.Relation>(), id, changes) {
            value = withContext(Dispatchers.IO) { groups.relations(id) }
        }
        var inviting by remember(id) { mutableStateOf(false) }
        var newName by remember(id, g.name) { mutableStateOf(g.name) }
        var adminError by remember(id) { mutableStateOf<String?>(null) }
        fun act(block: () -> Unit) = scope.launch { withContext(Dispatchers.IO) { block() }; service.node.wakeAll() }
        AlertDialog(
            onDismissRequest = { members = false },
            title = { Text(g.name) },
            text = {
                Column(Modifier.width(440.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                    if (admin) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(newName, { newName = it.take(40) }, label = { Text(t("Nome del gruppo")) }, singleLine = true, modifier = Modifier.weight(1f))
                            TextButton({ act { groups.renameGroup(id, newName) } }, enabled = newName.isNotBlank() && newName.trim() != g.name) { Text(t("Salva"), color = Accent) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(t("Foto del gruppo"), color = TextSecondary, modifier = Modifier.weight(1f))
                            TextButton({
                                val dialog = java.awt.FileDialog(null as java.awt.Frame?, t("Foto del gruppo"), java.awt.FileDialog.LOAD)
                                dialog.isVisible = true
                                val picked = dialog.files.firstOrNull()
                                if (picked != null) scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        app.kumo.desktop.account.ProfilePhoto.fromFile(picked)?.let { groups.setGroupPhoto(id, it) } ?: false
                                    }
                                    adminError = if (ok) null else t("Non è un'immagine utilizzabile.")
                                    if (ok) service.node.wakeAll()
                                }
                            }) { Text(t("Scegli…"), color = Accent) }
                            if (chat.contact.photoTs > 0) TextButton({ act { groups.setGroupPhoto(id, null) } }) { Text(t("Rimuovi"), color = TextSecondary) }
                        }
                        adminError?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall) }
                        HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 6.dp))
                    }
                    g.members.forEach { mbr ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (mbr.isMe) t("{0} (tu)", service.identity.name) else names[com.example.tuio.data.Mentions.id(mbr.key)] ?: mbr.name,
                                color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            )
                            if (mbr.admin) Text(t("amministratore"), color = Accent, style = MaterialTheme.typography.labelSmall)
                            if (!mbr.isMe && g.isActive) when (relations[app.kumo.desktop.peer.PeerWire.b64(mbr.key)]) {
                                app.kumo.desktop.peer.GroupStore.Relation.NONE ->
                                    TextButton({ act { groups.requestContact(id, mbr.key) } }) { Text(t("Aggiungi ai contatti"), color = Accent, style = MaterialTheme.typography.labelSmall) }
                                app.kumo.desktop.peer.GroupStore.Relation.ASKED ->
                                    TextButton({ act { groups.requestContact(id, mbr.key) } }) { Text(t("Accetta la sua richiesta"), color = Accent, style = MaterialTheme.typography.labelSmall) }
                                app.kumo.desktop.peer.GroupStore.Relation.REQUESTED ->
                                    Text(t("  richiesta inviata"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                                else -> Unit
                            }
                            if (admin && !mbr.isMe) {
                                if (!mbr.admin) TextButton({ act { groups.makeAdmin(id, mbr.key) } }) { Text(t("Rendi amministratore"), color = Accent, style = MaterialTheme.typography.labelSmall) }
                                TextButton({ act { groups.removeMember(id, mbr.key) } }) { Text(t("Rimuovi"), color = Danger, style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                    if (admin) {
                        pendingList.forEach { p ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(p.name, color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(t("invitato"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                                TextButton({ act { groups.cancelInvite(id, p.id) } }) { Text(t("Annulla"), color = TextSecondary, style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                        if (g.members.size + pendingList.size < app.kumo.desktop.peer.GroupStore.MAX_MEMBERS) {
                            TextButton({ inviting = true }) { Text(t("Invita contatti…"), color = Accent) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        t("I messaggi del gruppo sono firmati da chi li scrive: quelli inoltrati da un altro membro vengono accettati solo se la firma è valida. Con chi non è tuo contatto puoi scrivere in privato solo se entrambi chiedete di aggiungervi; resta non verificato finché non confrontate il codice di sicurezza."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton({ members = false }) { Text(t("Chiudi")) } },
        )
        if (inviting) ContactPicker(
            title = t("Invita nel gruppo"), confirm = t("Invita"),
            room = app.kumo.desktop.peer.GroupStore.MAX_MEMBERS - g.members.size - pendingList.size,
            load = { groups.invitable(id) },
            onDone = { picked -> inviting = false; if (picked.isNotEmpty()) act { groups.invite(id, picked) } },
        )
    }
    if (safety) AlertDialog(
        onDismissRequest = { safety = false },
        title = { Text(t("Codice di sicurezza con {0}", chat.contact.name)) },
        text = {
            Column {
                val code = remember(id) { SafetyCode.compute(service.identity.noise.publicKey, chat.contact.noiseKey) }
                Text(code.joinToString("  ") { it.emoji }, fontSize = 34.sp)
                Spacer(Modifier.height(12.dp))
                Text(
                    t("Confrontatelo a voce (telefonata o di persona): sul telefono di {0} deve comparire lo stesso codice, nella scheda del contatto. Se è diverso qualcuno si è messo in mezzo: non scrivete nulla di riservato.", chat.contact.name),
                    color = TextSecondary,
                )
            }
        },
        confirmButton = {
            if (chat.contact.verified) TextButton({ safety = false }) { Text(t("Chiudi")) }
            else TextButton({
                safety = false
                scope.launch { withContext(Dispatchers.IO) { store.setVerified(id, true) } }
            }) { Text(t("Sono uguali"), color = Accent) }
        },
        dismissButton = {
            if (chat.contact.verified) TextButton({
                safety = false
                scope.launch { withContext(Dispatchers.IO) { store.setVerified(id, false) } }
            }) { Text(t("Segna come non verificato"), color = TextSecondary) }
            else TextButton({ safety = false }) { Text(t("Chiudi")) }
        },
    )
}

private fun preview(m: ChatMessage, names: Map<String, String> = emptyMap()) =
    if (m.kind == "NOTICE") StoredTexts.show(m.body)
    else if (m.viewOnce != 0) t("📷 Foto «visualizza una volta»") else m.file?.let { (if (isVoice(it.mime)) "🎤 " else "📎 ") + (it.caption ?: it.name) } ?: displayBody(m.body, names)

/**
 * Text as shown here: mention tokens become "@name" (unknown ones "@…"), and the phones' invisible
 * poll markers are dropped (previews and quotes show a poll as "📊 question" plus its options).
 */
private fun displayBody(body: String, names: Map<String, String>): String =
    com.example.tuio.data.Mentions.plain(app.kumo.desktop.peer.Locations.plain(body)) { names[it] ?: "…" }.replace("⁣", "").replace("⁤", "").replace("⁡", "")

private fun isVoice(mime: String) = mime == "audio/mp4" || mime == "audio/ogg"

/** Videos the sandboxed player can open (MP4 / MOV / 3GP containers). */
private fun isVideo(mime: String) = mime == "video/mp4" || mime == "video/quicktime" || mime == "video/3gpp"

/** Stand-in for a quoted message that is not (or no longer) on this computer. */
private val MISSING get() = ChatMessage(-1, "", false, "NOTICE", t("Messaggio non disponibile"), 0, "", false, null)

/** The quoted message of a reply: author and the start of its text. */
@Composable
private fun Quote(q: ChatMessage, contactName: String, modifier: Modifier = Modifier, names: Map<String, String> = emptyMap()) {
    Row(modifier.background(ChatBackground.copy(alpha = 0.5f), RoundedCornerShape(6.dp))) {
        Box(Modifier.width(3.dp).height(38.dp).background(Accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
            if (q.id >= 0) Text(if (q.outgoing) t("Tu") else q.senderName ?: contactName, color = Accent, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            IconLabel(preview(q, names).lineSequence().firstOrNull().orEmpty().take(120), color = TextSecondary, maxLines = 1,
                style = MaterialTheme.typography.bodySmall, iconSize = 14.dp)
        }
    }
}

/** Thumbnails decoded with the memory-safe decoder, kept in memory only (never written to disk), keyed by account and message. */
private object Thumbs {
    private val cache = object : LinkedHashMap<Pair<Any, Long>, androidx.compose.ui.graphics.ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Pair<Any, Long>, androidx.compose.ui.graphics.ImageBitmap>) = size > 80
    }
    @Synchronized fun get(store: Any, id: Long) = cache[store to id]
    @Synchronized fun put(store: Any, id: Long, b: androidx.compose.ui.graphics.ImageBitmap) { cache[store to id] = b }
}

@Composable
private fun FileBody(m: ChatMessage, service: AccountService, onView: (ChatMessage) -> Unit) {
    val f = m.file ?: return
    val store = service.store
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // "View once": no thumbnail, no saving, no forwarding; opened once in the viewer, then gone.
    if (m.viewOnce != 0) {
        val video = isVideo(f.mime)
        val what = if (video) t("Video") else t("Foto")
        val viewOnceIcon = KumoIcons.ViewOnce
        @Composable fun line(text: String, color: Color) = Row(verticalAlignment = Alignment.CenterVertically) {
            Ic(viewOnceIcon, 18.dp, color); Spacer(Modifier.width(6.dp)); Text(text, color = color)
        }
        when {
            m.outgoing -> line(t("{0} «visualizza una volta»", what), TextPrimary)
            m.viewOnce != 1 -> line(t("{0} «visualizza una volta»", what), TextSecondary)
            f.available -> TextButton({ onView(m) }) {
                line(if (video) t("Guarda il video (una volta sola)") else t("Apri la foto (una volta sola)"), Accent)
            }
            f.state in setOf("OFFERED", "FAILED") -> TextButton({
                scope.launch { withContext(Dispatchers.IO) { store.requestDownload(m.id) }; service.node.wake(store.contactOf(m.id)) }
            }) { line(if (video) t("Scarica il video «visualizza una volta»") else t("Scarica la foto «visualizza una volta»"), Accent) }
            else -> line(t("{0} «visualizza una volta» · in arrivo…", what), TextSecondary)
        }
        return
    }
    val thumb by produceState<ImageBitmap?>(Thumbs.get(store, m.id), m.id, f.state) {
        if (value == null && f.available) value = withContext(Dispatchers.IO) {
            app.kumo.desktop.account.AccountFiles.decodePhoto(store, f, 480)?.toComposeImageBitmap()
        }?.also { Thumbs.put(store, m.id, it) }
    }
    var riskyConfirm by remember(m.id) { mutableStateOf(false) }
    var saveError by remember(m.id) { mutableStateOf<String?>(null) }
    val save = {
        val dialog = java.awt.FileDialog(null as java.awt.Frame?, t("Salva"), java.awt.FileDialog.SAVE).apply { file = f.name }
        dialog.isVisible = true
        val target = dialog.files.firstOrNull()
        if (target != null) scope.launch {
            saveError = withContext(Dispatchers.IO) {
                runCatching { app.kumo.desktop.account.AccountFiles.export(store, f, target) }.fold({ null }, { t("Salvataggio non riuscito.") })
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
            Ic(if (isVoice(f.mime)) KumoIcons.Mic else if (isVideo(f.mime)) KumoIcons.Video else KumoIcons.Document, 30.dp)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(f.name, color = TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val status = when {
                    f.state == "DELETED" -> t("{0} · eliminato per liberare spazio", humanSize(f.size))
                    m.outgoing -> humanSize(f.size)
                    f.state == "REQUESTED" -> t("{0} · in arrivo…", humanSize(f.size))
                    f.state == "FAILED" -> t("{0} · non riuscito", humanSize(f.size))
                    else -> humanSize(f.size)
                }
                Text(status, color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (isVoice(f.mime) && f.available) {
            val playing by app.kumo.desktop.account.VoicePlayer.playing.collectAsState()
            val failed by app.kumo.desktop.account.VoicePlayer.failed.collectAsState()
            val note = app.kumo.desktop.account.VoicePlayer.Note(store.files, m.id)
            if (note in failed) Text(t("Vocale non riproducibile su questo computer"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            else TextButton({ app.kumo.desktop.account.VoicePlayer.toggle(store.files, m.id, f) }) {
                Ic(if (playing == note) DeskIcons.Stop else DeskIcons.Play, 16.dp, Accent)
                Spacer(Modifier.width(6.dp))
                Text(if (playing == note) t("Ferma") else t("Ascolta"), color = Accent)
            }
        }
        f.caption?.let { LinkText(it, color = TextPrimary, modifier = Modifier.padding(top = 4.dp)) }
        Row {
            if (!m.outgoing && f.state in setOf("OFFERED", "FAILED")) TextButton({
                scope.launch { withContext(Dispatchers.IO) { store.requestDownload(m.id) }; service.node.wake(store.contactOf(m.id)) }
            }) { Text(if (f.state == "FAILED") t("Riprova") else t("Scarica"), color = Accent) }
            if (f.available && isVideo(f.mime)) TextButton({ onView(m) }) {
                Ic(DeskIcons.Play, 16.dp, Accent); Spacer(Modifier.width(6.dp)); Text(t("Guarda"), color = Accent)
            }
            if (f.available) TextButton({ if (app.kumo.desktop.account.AccountFiles.isRisky(f.name)) riskyConfirm = true else save() }) {
                Text(t("Salva…"), color = Accent)
            }
        }
        saveError?.let { Text(it, color = Danger, style = MaterialTheme.typography.labelSmall) }
    }
    if (riskyConfirm) AlertDialog(
        onDismissRequest = { riskyConfirm = false },
        title = { Text(t("File eseguibile")) },
        text = { Text(t("\"{0}\" è un programma o uno script: se lo apri può controllare questo computer. Salvalo solo se sai esattamente che cos'è e lo aspettavi.", f.name)) },
        confirmButton = { TextButton({ riskyConfirm = false; save() }) { Text(t("Salva comunque"), color = Danger) } },
        dismissButton = { TextButton({ riskyConfirm = false }) { Text(t("Annulla")) } },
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
    names: Map<String, String>, others: List<String>, canAct: Boolean,
    poll: app.kumo.desktop.peer.PollView?, onVote: (List<Int>) -> Unit,
    onView: (ChatMessage) -> Unit, onReply: (ChatMessage) -> Unit, onReact: (String?) -> Unit,
    onStar: () -> Unit,
    pinned: Boolean = false, oneToOne: Boolean = false, vault: Boolean = false, onAction: (MessageAction) -> Unit = {},
) {
    var menu by remember(m.id) { mutableStateOf(false) }
    val place = remember(m.body) { if (m.kind == "TEXT") app.kumo.desktop.peer.Locations.parse(m.body) else null }
    var showPlace by remember(m.id) { mutableStateOf(false) }
    if (m.kind == "NOTICE") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            IconLabel(StoredTexts.show(m.body), color = TextSecondary, style = MaterialTheme.typography.labelSmall, iconSize = 14.dp,
                modifier = Modifier.background(Bar, RoundedCornerShape(8.dp)).clickable { menu = true }.padding(horizontal = 10.dp, vertical = 4.dp))
            MessageMenu(m, menu, pinned, oneToOne, vault, onDismiss = { menu = false }, onAction = onAction)
        }
        return
    }
    val hover = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    // Reply and reactions appear next to the bubble under the mouse (always laid out: no jumps).
    val actions = @Composable {
        Box {
            Ic(DeskIcons.More, 20.dp, TextSecondary, Modifier.alpha(if (hovered || menu) 1f else 0f).clickable(enabled = hovered) { menu = true }.padding(horizontal = 4.dp), t("Altre azioni"))
            MessageMenu(m, menu, pinned, oneToOne, vault, onDismiss = { menu = false }, onAction = onAction)
        }
        // No reactions in the Vault (nobody to react to), nor on scheduled messages.
        if (!vault && m.state != "SCHEDULED") Row(Modifier.padding(horizontal = 6.dp).alpha(if (hovered && canAct) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
            app.kumo.desktop.peer.PeerWire.QUICK_REACTIONS.forEach { e ->
                Text(e, fontSize = 16.sp, modifier = Modifier
                    .background(if (m.myReaction == e) AccentDark else Color.Transparent, CircleShape)
                    .clickable(enabled = hovered) { onReact(if (m.myReaction == e) null else e) }.padding(3.dp))
            }
            // Any other emoji, from the panel.
            var more by remember { mutableStateOf(false) }
            Box {
                Ic(KumoIcons.Emoji, 18.dp, TextSecondary, Modifier.clickable(enabled = hovered) { more = true }.padding(horizontal = 3.dp), t("Altre reazioni"))
                if (more) EmojiPanel(onPick = { e -> onReact(e) }, onClose = { more = false }, closeOnPick = true)
            }
            Ic(KumoIcons.Reply, 20.dp, TextSecondary, Modifier.clickable(enabled = hovered) { onReply(m) }.padding(horizontal = 4.dp), t("Rispondi"))
        }
        // Starring is local (never sent): also in chats where I can no longer write.
        Ic(
            if (m.starred) KumoIcons.Star else KumoIcons.StarOutline, 20.dp, if (m.starred) Accent else TextSecondary,
            Modifier.alpha(if (hovered || m.starred) 1f else 0f).clickable(enabled = hovered) { onStar() }.padding(horizontal = 4.dp),
            if (m.starred) t("Togli dagli importanti") else t("Segna come importante"),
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
            Modifier.widthIn(max = 560.dp).background(if (m.outgoing) AccentDark else Bar, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            if (!m.outgoing) m.senderName?.let {
                Text(it, color = Accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            quoted?.let { Quote(it, contactName, Modifier.padding(bottom = 4.dp), names) }
            when {
                m.file != null -> FileBody(m, service, onView)
                poll != null -> PollBody(poll, canAct, onVote)
                place != null -> LocationBody(place, service.http) { showPlace = true }
                else -> LinkText(displayBody(m.body, names), color = TextPrimary)
            }
            if (showPlace && place != null) LocationViewer(place, service.http) { showPlace = false }
            if (m.viewOnce != 0) Text(
                when {
                    m.outgoing && m.viewOnce == 1 -> t("Visualizza una volta · non ancora aperta")
                    m.outgoing -> t("Visualizza una volta · aperta")
                    m.viewOnce == 1 -> ""
                    else -> t("Aperta")
                },
                color = TextSecondary, style = MaterialTheme.typography.labelSmall,
            )
            if (m.state == "SCHEDULED") m.scheduledAt?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ic(KumoIcons.Scheduled, 14.dp, Accent); Spacer(Modifier.width(4.dp))
                    Text(t("Programmato per {0}", dateTime(it)), color = Accent, style = MaterialTheme.typography.labelSmall)
                }
            }
            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (m.expiresAt != null || m.expireMs != null) {
                    Ic(KumoIcons.Timer, 13.dp, TextSecondary); Spacer(Modifier.width(3.dp))
                    Text("${m.expireMs?.let(::timerLabel).orEmpty()}  ", color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                }
                if (m.edited) Text(t("modificato  "), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                Text(time(m.timestamp), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                if (m.outgoing) TickMark(m.state, 16.dp, Modifier.padding(start = 4.dp))
            }
        }
            val reactions = others + listOfNotNull(m.myReaction)
            if (reactions.isNotEmpty()) Text(
                reactions.groupingBy { it }.eachCount().entries.joinToString(" ") { (e, n) -> if (n > 1) "$e $n" else e }, fontSize = 15.sp,
                modifier = Modifier.padding(horizontal = 8.dp).background(Bar, RoundedCornerShape(10.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        if (!m.outgoing) actions()
    }
}

/** A group poll: options with counts and the names of who chose them; a click changes my vote. */
@Composable
private fun PollBody(view: app.kumo.desktop.peer.PollView, canVote: Boolean, onVote: (List<Int>) -> Unit) {
    val p = view.poll
    Column(Modifier.widthIn(min = 280.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Ic(KumoIcons.Poll, 18.dp); Spacer(Modifier.width(6.dp))
            Text(p.question, color = TextPrimary, fontWeight = FontWeight.SemiBold)
        }
        Text(if (p.multi) t("Puoi scegliere più risposte") else t("Una sola risposta"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        p.options.forEachIndexed { i, option ->
            val chosen = i in view.mine
            Column(
                Modifier.fillMaxWidth().clickable(enabled = canVote) {
                    onVote(
                        when {
                            p.multi -> (if (chosen) view.mine - i else view.mine + i).sorted()
                            chosen -> emptyList()
                            else -> listOf(i)
                        },
                    )
                }.padding(vertical = 4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The row is clickable: the box / dot only shows the state.
                    Box(Modifier.width(22.dp)) {
                        Box(
                            Modifier.size(16.dp).then(
                                if (chosen) Modifier.background(Accent, if (p.multi) RoundedCornerShape(3.dp) else CircleShape)
                                else Modifier.border(1.5.dp, TextSecondary, if (p.multi) RoundedCornerShape(3.dp) else CircleShape),
                            ),
                            contentAlignment = Alignment.Center,
                        ) { if (chosen) Ic(KumoIcons.Check, 13.dp, ChatBackground) }
                    }
                    Text(option, color = TextPrimary, modifier = Modifier.weight(1f))
                    Text(view.count(i).toString(), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                }
                Box(Modifier.padding(start = 22.dp, top = 3.dp).fillMaxWidth().height(4.dp).background(SurfaceColor, RoundedCornerShape(2.dp))) {
                    val share = view.count(i).toFloat() / maxOf(view.totalVoters, 1)
                    if (share > 0f) Box(Modifier.fillMaxWidth(share.coerceAtMost(1f)).fillMaxHeight().background(Accent, RoundedCornerShape(2.dp)))
                }
                val who = view.voters[i] + if (chosen) listOf("tu") else emptyList()
                if (who.isNotEmpty()) Text(
                    who.joinToString(", "), color = TextSecondary, style = MaterialTheme.typography.labelSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 22.dp, top = 2.dp),
                )
            }
        }
        Text(
            when (view.totalVoters) { 0 -> t("Nessun voto"); 1 -> t("1 persona ha votato"); else -> t("{0} persone hanno votato", view.totalVoters) },
            color = TextSecondary, style = MaterialTheme.typography.labelSmall,
        )
    }
}

/** A new poll for the group: question, 2-12 options, one or more answers. */
@Composable
internal fun NewPollDialog(onSend: (String, List<String>, Boolean) -> Unit, onClose: () -> Unit) {
    var question by remember { mutableStateOf("") }
    val options = remember { androidx.compose.runtime.mutableStateListOf("", "") }
    var multi by remember { mutableStateOf(false) }
    val valid = app.kumo.desktop.peer.Polls.encode(question, options, multi) != null
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Nuovo sondaggio")) },
        text = {
            Column(Modifier.width(420.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    question, { question = it.replace('\n', ' ').take(app.kumo.desktop.peer.Polls.MAX_QUESTION) },
                    label = { Text(t("Domanda")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                options.forEachIndexed { i, o ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            o, { options[i] = it.replace('\n', ' ').take(app.kumo.desktop.peer.Polls.MAX_OPTION) },
                            label = { Text(t("Opzione {0}", i + 1)) }, singleLine = true, modifier = Modifier.weight(1f),
                        )
                        if (options.size > app.kumo.desktop.peer.Polls.MIN_OPTIONS) IconAction(DeskIcons.Close, t("Togli l'opzione"), { options.removeAt(i) }, tint = TextSecondary, size = 18.dp)
                    }
                }
                if (options.size < app.kumo.desktop.peer.Polls.MAX_OPTIONS) TextButton({ options.add("") }) { Text(t("Aggiungi un'opzione"), color = Accent) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Switch(
                        multi, { multi = it }, colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Accent),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(t("Si possono scegliere più risposte"), color = TextPrimary)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    t("Il sondaggio è firmato da te: nessuno può cambiarne domanda o opzioni. Ogni membro vede chi ha votato cosa."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton({ onSend(question, options.toList(), multi) }, enabled = valid) { Text(t("Invia"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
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
        title = { Text(t("Invita un contatto")) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                val text = invite
                if (text == null) CircularProgressIndicator(color = Accent) else QrImage(text, 240.dp)
                Column(Modifier.width(300.dp)) {
                    Text(t("Dal telefono: Kumo → Aggiungi contatto → scansiona questo QR, oppure incolla il testo dell'invito."), color = TextSecondary)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        t("L'invito vale una sola volta e scade tra 48 ore. Contiene solo dati pubblici: chi lo intercetta non legge nulla, ma per esserne certi confrontate poi il codice di sicurezza."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(10.dp))
                    TextButton({
                        invite?.let { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null); copied = true }
                    }, enabled = invite != null) { Text(if (copied) t("Copiato") else t("Copia il testo dell'invito"), color = Accent) }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Fatto")) } },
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
        title = { Text(t("Aggiungi da un invito")) },
        text = {
            Column(Modifier.width(420.dp)) {
                OutlinedTextField(text, { text = it.take(2_000); error = null }, label = { Text(t("Incolla qui l'invito")) }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it.take(40) }, label = { Text(t("Nome del contatto")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                when {
                    error != null -> Text(error!!, color = Danger)
                    text.isNotBlank() && parsed == null -> Text(t("Non è un invito Kumo valido."), color = Danger)
                    else -> Text(t("Il computer si collegherà al contatto attraverso Tor."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton({
                val inv = parsed ?: return@TextButton
                if (inv.publicKey.contentEquals(service.identity.noise.publicKey)) { error = t("È l'invito di questo stesso account."); return@TextButton }
                scope.launch {
                    val id = withContext(Dispatchers.IO) { runCatching { service.store.addFromInvite(inv, name) }.getOrNull() }
                    if (id == null) error = t("Non è stato possibile aggiungere il contatto.")
                    else { service.node.wake(id); onAdded(id) }
                }
            }, enabled = parsed != null && name.isNotBlank()) { Text(t("Aggiungi"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

