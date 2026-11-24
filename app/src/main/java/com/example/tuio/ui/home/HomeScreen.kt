package com.example.tuio.ui.home

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import com.example.tuio.ui.components.appContainer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import com.example.tuio.data.DeliveryProblem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.tuio.data.ChatSummary
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.GroupInvite
import com.example.tuio.data.PeerRequest
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.data.SettingsStore
import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import com.example.tuio.net.Notifier
import com.example.tuio.net.TorState
import com.example.tuio.ui.components.Avatar
import com.example.tuio.ui.components.ChatAction
import com.example.tuio.ui.components.ChatActionMenuItems
import com.example.tuio.ui.components.OnlineGreen
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.components.StatusTicks
import com.example.tuio.ui.components.KumoIcon
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.components.KumoMenuItem
import com.example.tuio.ui.components.SecureBadge
import com.example.tuio.ui.components.isTorOnly
import com.example.tuio.ui.components.listTime
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/** Elenco delle chat: quello principale oppure, con [archived], quello delle chat archiviate. */
class HomeViewModel(
    private val repository: TuIoRepository,
    connections: ConnectionManager,
    private val settings: SettingsStore,
    archived: Boolean = false,
) : ViewModel() {
    val chats: StateFlow<List<ChatSummary>?> = repository.observeChats(archived)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val torState: StateFlow<TorState> = connections.torState
    val connected: StateFlow<Set<Long>> = connections.connected
    val notificationsAsked: StateFlow<Boolean?> = settings.notificationsAsked
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setNotificationsAsked() = viewModelScope.launch { settings.setNotificationsAsked() }

    /** Inviti ai gruppi ricevuti dai miei contatti (si accettano o rifiutano dall'elenco). */
    val groupInvites: StateFlow<List<GroupInvite>> = repository.groups.observeInvites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun acceptInvite(id: Long) = viewModelScope.launch { repository.groups.acceptInvite(id) }

    /** Membri dei miei gruppi che chiedono di aggiungerci ai contatti. */
    val peerRequests: StateFlow<List<PeerRequest>> = repository.groups.observePeerRequests()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun acceptPeer(id: Long) = viewModelScope.launch { repository.groups.acceptPeerRequest(id) }
    fun declinePeer(id: Long) = viewModelScope.launch { repository.groups.declinePeerRequest(id) }
    fun declineInvite(id: Long) = viewModelScope.launch { repository.groups.declineInvite(id) }

    /** Ricerca nei messaggi di tutte le chat (solo sul telefono). */
    suspend fun search(query: String) = repository.searchMessages(query)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onOpenChat: (Long) -> Unit,
    onAddContact: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenContact: (Long) -> Unit,
    onSelectMessages: (Long) -> Unit,
    onOpenVault: () -> Unit,
    onNewGroup: () -> Unit,
    onOpenStarred: () -> Unit = {},
    /** Apre la chat su un messaggio preciso (id chat, id messaggio). */
    onOpenMessage: (Long, Long) -> Unit = { id, _ -> onOpenChat(id) },
) {
    val chats by viewModel.chats.collectAsStateWithLifecycle()
    // Ricerca: chat per nome e messaggi di tutte le chat.
    var searching by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var found by remember { mutableStateOf<List<TuIoRepository.FoundMessage>>(emptyList()) }
    LaunchedEffect(query, searching) {
        if (!searching) return@LaunchedEffect
        kotlinx.coroutines.delay(250) // si cerca quando si smette di scrivere
        found = viewModel.search(query)
    }
    androidx.activity.compose.BackHandler(enabled = searching) { searching = false; query = "" }
    val invites by viewModel.groupInvites.collectAsStateWithLifecycle()
    val peerRequests by viewModel.peerRequests.collectAsStateWithLifecycle()
    val tor by viewModel.torState.collectAsStateWithLifecycle()
    val connected by viewModel.connected.collectAsStateWithLifecycle()
    val notificationsAsked by viewModel.notificationsAsked.collectAsStateWithLifecycle()
    var menuOpen by remember { mutableStateOf(false) }

    // Permesso notifiche (Android 13+), chiesto una sola volta.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.setNotificationsAsked()
    }
    LaunchedEffect(notificationsAsked) {
        if (notificationsAsked == false && Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Controllo a ogni ritorno nell'app: se le notifiche dei messaggi sono spente o silenziate
    // (permesso negato, canale disattivato, risparmio di alcune marche) lo diciamo chiaramente.
    val notifier = appContainer().notifier
    val context = LocalContext.current
    var alertsEnabled by remember { mutableStateOf(true) }
    // Spazio libero sul telefono: sotto la soglia l'utente viene avvisato.
    val attachments = appContainer().attachments
    var freeSpace by remember { mutableStateOf(Long.MAX_VALUE) }
    LifecycleResumeEffect(Unit) {
        alertsEnabled = notifier.messageAlertsEnabled()
        freeSpace = attachments.freeSpace()
        onPauseOrDispose { }
    }

    // Menu a pressione lunga (archivia, blocca, svuota, elimina): stesse azioni del menu ⋮ in chat.
    val onAction = rememberChatActionHandler(onOpenInfo = onOpenContact, onSelectMessages = onSelectMessages)

    Scaffold(
        topBar = {
            if (searching) {
                SearchTopBar(query, { query = it }) { searching = false; query = "" }
            } else TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold, color = Accent)
                        Text(statusText(tor), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    }
                },
                actions = {
                    val searchLabel = stringResource(R.string.home_search)
                    IconButton(onClick = { searching = true }, modifier = Modifier.semantics { contentDescription = searchLabel }) {
                        KumoIcon(KumoIcons.Search, null, 26.dp)
                    }
                    // Cassaforte personale: pulsante piccolo e discreto, sempre a portata di mano.
                    val vaultLabel = stringResource(R.string.vault_open)
                    IconButton(
                        onClick = onOpenVault,
                        modifier = Modifier.semantics { contentDescription = vaultLabel },
                    ) {
                        KumoIcon(KumoIcons.Lock, null, 26.dp)
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.home_menu))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            KumoMenuItem(stringResource(R.string.home_new_contact), { menuOpen = false; onAddContact() }, KumoIcons.PersonAdd)
                            KumoMenuItem(stringResource(R.string.home_new_group), { menuOpen = false; onNewGroup() }, KumoIcons.GroupAdd)
                            KumoMenuItem(stringResource(R.string.vault_menu), { menuOpen = false; onOpenVault() })
                            KumoMenuItem(stringResource(R.string.home_starred), { menuOpen = false; onOpenStarred() })
                            KumoMenuItem(stringResource(R.string.home_guide), { menuOpen = false; onOpenGuide() }, KumoIcons.Book)
                            KumoMenuItem(stringResource(R.string.home_settings), { menuOpen = false; onOpenSettings() }, KumoIcons.Settings)
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            // Pulsante "nuovo contatto": quadrato morbido con la sfumatura principale di Kumo.
            FloatingActionButton(
                onClick = onAddContact,
                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                contentColor = androidx.compose.ui.graphics.Color.White,
                shape = RoundedCornerShape(18.dp),
                // Niente ombra del pulsante (trasparente: restava un quadrato scuro dietro);
                // l'ombra la disegna shadow() con la stessa forma arrotondata del gradiente.
                elevation = androidx.compose.material3.FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
                modifier = Modifier
                    .shadow(6.dp, RoundedCornerShape(18.dp))
                    .clip(RoundedCornerShape(18.dp))
                    .background(KumoIcons.ActionGradient),
            ) { Icon(Icons.Default.Add, contentDescription = stringResource(R.string.home_new_contact), modifier = Modifier.size(28.dp)) }
        },
    ) { padding ->
        // Sfondo dell'elenco chat (sotto la barra in alto, mai sopra): scurito perché i nomi e le
        // anteprime stanno direttamente sopra.
        val homeWall by appContainer().settings.homeWallpaper.collectAsStateWithLifecycle(initialValue = "")
        if (homeWall.isNotEmpty()) {
            com.example.tuio.ui.chat.ChatBackdrop(homeWall, Modifier.padding(padding).fillMaxSize(), dim = 0.45f)
        }
        val list = chats ?: return@Scaffold
        if (searching) {
            SearchResults(query, list, found, onOpenChat, onOpenMessage, Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(
            contentPadding = PaddingValues(bottom = 96.dp),
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            if (!alertsEnabled && notificationsAsked == true) {
                item(key = "alerts") {
                    NotificationsOffCard(onFix = {
                        runCatching { context.startActivity(notifier.messageSettingsIntent()) }
                    })
                }
            }
            // Qualcosa (risparmio batteria, restrizioni, produttore) può fermare la ricezione a schermo spento.
            item(key = "background") {
                com.example.tuio.ui.settings.BackgroundBanner(Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            }
            if (freeSpace < com.example.tuio.ui.settings.LOW_SPACE) {
                item(key = "space") {
                    LowSpaceCard(
                        free = android.text.format.Formatter.formatShortFileSize(context, freeSpace),
                        onManage = onOpenStorage,
                    )
                }
            }
            items(invites, key = { "invite_${it.id}" }) { inv ->
                GroupInviteCard(
                    invite = inv,
                    onAccept = { viewModel.acceptInvite(inv.id) },
                    onDecline = { viewModel.declineInvite(inv.id) },
                )
            }
            items(peerRequests, key = { "peer_${it.contactId}" }) { req ->
                PeerRequestCard(req, onAccept = { viewModel.acceptPeer(req.contactId) }, onDecline = { viewModel.declinePeer(req.contactId) })
            }
            if (list.isEmpty() && invites.isEmpty() && peerRequests.isEmpty()) {
                item(key = "empty") { EmptyState(onAddContact) }
            }
            items(list, key = { it.contact.id }) { chat ->
                ChatRow(
                    chat,
                    online = chat.contact.id in connected,
                    onClick = { onOpenChat(chat.contact.id) },
                    onAction = { onAction(it, chat.contact) },
                )
            }
        }
    }
}

@Composable
private fun statusText(tor: TorState): String = when (tor) {
    TorState.Online -> stringResource(R.string.home_status_online)
    is TorState.Starting -> stringResource(R.string.home_status_starting, tor.progress)
    is TorState.Error -> stringResource(R.string.home_status_error)
    TorState.Off -> stringResource(R.string.home_status_off)
}

/** Riga di una chat nell'elenco (principale o archiviate). Pressione lunga = menu azioni. */
@Composable
fun ChatRow(
    chat: ChatSummary,
    online: Boolean,
    onClick: () -> Unit,
    onAction: (ChatAction) -> Unit,
) {
    val c = chat.contact
    val last = chat.lastMessage
    val problem = chat.delivery
    val problemColor = if (problem == DeliveryProblem.REFUSED) MaterialTheme.colorScheme.error else WarningOrange
    var menu by remember { mutableStateOf(false) }
    Box {
    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
        ChatActionMenuItems(c, withInfo = true) { menu = false; onAction(it) }
    }
    Row(
        Modifier
            .fillMaxWidth()
            // Tocco = apri; pressione lunga = menu azioni.
            .combinedClickable(onClick = onClick, onLongClick = { menu = true })
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Tocco sulla foto (se c'è): la si vede ingrandita, senza aprire la chat.
        var viewAvatar by remember { mutableStateOf(false) }
        Box {
            com.example.tuio.ui.components.ContactAvatar(
                c, 52.dp,
                if (c.avatarKey != null) Modifier.clickable { viewAvatar = true } else Modifier,
            )
            if (viewAvatar) com.example.tuio.ui.components.AvatarViewer(c) { viewAvatar = false }
            if (online) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(2.dp)
                        .clip(CircleShape)
                        .background(OnlineGreen)
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Nome e, per le chat solo Tor, lo scudo verde subito dopo (il nome si accorcia
                // con "…" se serve, lo scudo resta sempre visibile).
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        c.name + if (c.isVerified) " ✓" else "",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (problem != null) problemColor else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (c.isTorOnly) {
                        Spacer(Modifier.width(5.dp))
                        SecureBadge(15.dp)
                    }
                }
                if (c.isMuted()) {
                    KumoIcon(KumoIcons.Mute, null, 16.dp, Modifier.padding(end = 4.dp))
                }
                if (c.isPinned) {
                    KumoIcon(KumoIcons.Pin, null, 16.dp, Modifier.padding(end = 4.dp))
                }
                Text(
                    listTime(last?.timestamp ?: c.createdAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (chat.unreadCount > 0) Accent else TextSecondary,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (last != null && last.outgoing && chat.unreadCount == 0) {
                    StatusTicks(last.state, group = c.isGroup)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    when {
                        c.blocked -> stringResource(R.string.home_blocked_preview)
                        problem == DeliveryProblem.REFUSED -> stringResource(R.string.home_refused)
                        problem == DeliveryProblem.UNREACHABLE -> stringResource(R.string.home_unreachable)
                        else -> preview(chat)
                    },
                    color = if (problem != null) problemColor else TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (chat.unreadCount > 0) {
                    Box(
                        Modifier
                            .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                            .clip(CircleShape)
                            .background(Accent)
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (chat.unreadCount > 99) "99+" else "${chat.unreadCount}",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
    }
}

private val WarningOrange = androidx.compose.ui.graphics.Color(0xFFFFA726)

@Composable
private fun preview(chat: ChatSummary): String {
    val last = chat.lastMessage
    val text = previewBody(chat)
    // Gruppi: chi ha scritto l'ultimo messaggio ("Mario: ciao").
    return if (chat.contact.isGroup && last != null && !last.outgoing && last.senderName != null) "${last.senderName}: $text" else text
}

@Composable
private fun previewBody(chat: ChatSummary): String {
    val last = chat.lastMessage
    return when {
        chat.contact.isGroup && last == null -> stringResource(R.string.home_preview_group_new)
        // Invito inviato: la chat esiste già con il nome scelto, in attesa che l'altro accetti.
        chat.contact.inviteExpired() -> stringResource(R.string.home_preview_invite_expired)
        chat.contact.isInvited -> stringResource(R.string.home_preview_invited)
        chat.pendingCount > 0 -> stringResource(R.string.home_preview_pending)
        last == null && chat.contact.status == ContactStatus.PENDING_HANDSHAKE -> stringResource(R.string.home_preview_waiting)
        last == null -> stringResource(R.string.home_preview_empty)
        last.state == MessageState.RECEIVING -> stringResource(R.string.home_preview_receiving)
        last.kind == MessageKind.EVENT -> com.example.tuio.ui.chat.groupEventText(androidx.compose.ui.platform.LocalContext.current, last.body)
        last.isViewOnce -> stringResource(
            when {
                last.viewOnce == 1 -> if (last.isVideo) R.string.view_once_video else R.string.view_once_photo
                last.outgoing && last.viewOnce == 2 -> R.string.view_once_gone
                else -> if (last.isVideo) R.string.view_once_viewed_video else R.string.view_once_viewed_photo
            }
        )
        last.kind == MessageKind.FILE -> when {
            last.isGif -> "GIF"
            // Con didascalia: "Foto: <didascalia>" (si capisce cos'è e cosa dice).
            last.isImage -> stringResource(R.string.home_preview_photo) + (last.caption?.let { ": " + it.replace('\n', ' ') } ?: "")
            last.isVideo -> stringResource(R.string.home_preview_video) + (last.caption?.let { ": " + it.replace('\n', ' ') } ?: "")
            last.isAudio -> stringResource(R.string.home_preview_voice)
            else -> last.caption?.replace('\n', ' ') ?: last.body
        }
        // Sondaggio: la domanda (le opzioni sono sulle righe dopo).
        else -> com.example.tuio.data.Polls.plain(last.body).substringBefore('\n')
    }
}

/** Barra di ricerca al posto del titolo nell'elenco chat. */
@Composable
private fun SearchTopBar(query: String, onQuery: (String) -> Unit, onClose: () -> Unit) {
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Surface(color = MaterialTheme.colorScheme.background) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
            }
            androidx.compose.material3.TextField(
                value = query,
                onValueChange = { onQuery(it.take(100)) },
                placeholder = { Text(stringResource(R.string.search_hint), color = TextSecondary) },
                singleLine = true,
                colors = androidx.compose.material3.TextFieldDefaults.colors(
                    focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    cursorColor = Accent,
                ),
                modifier = Modifier.weight(1f).focusRequester(focus),
            )
        }
    }
}


/**
 * Invito a un gruppo: chi invita, il gruppo, e cosa comporta entrare (gli altri membri vedranno
 * il mio nome e potranno collegarsi a me via Tor, solo per il gruppo).
 */
@Composable
private fun GroupInviteCard(invite: GroupInvite, onAccept: () -> Unit, onDecline: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.example.tuio.ui.components.GroupAvatar(40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(invite.groupName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        stringResource(R.string.group_invite_from, invite.fromName, invite.memberCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )
                }
            }
            if (invite.accepted) {
                Text(stringResource(R.string.group_invite_waiting, invite.fromName), style = MaterialTheme.typography.bodySmall)
                // Si può sempre rinunciare (chi invitava potrebbe non rispondere mai): l'invito sparisce.
                OutlinedButton(onClick = onDecline) { Text(stringResource(R.string.action_cancel)) }
            } else {
                Text(stringResource(R.string.group_invite_privacy), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onAccept) { Text(stringResource(R.string.group_invite_join)) }
                    OutlinedButton(onClick = onDecline) { Text(stringResource(R.string.action_reject)) }
                }
            }
        }
    }
}

/** Un membro di un mio gruppo chiede di aggiungerci ai contatti (le chiavi le abbiamo già dal gruppo). */
@Composable
private fun PeerRequestCard(req: PeerRequest, onAccept: () -> Unit, onDecline: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(req.name, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(req.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        stringResource(R.string.peer_request_from, req.groupName.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )
                }
            }
            Text(stringResource(R.string.peer_request_info), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAccept) { Text(stringResource(R.string.action_accept)) }
                OutlinedButton(onClick = onDecline) { Text(stringResource(R.string.action_reject)) }
            }
        }
    }
}

@Composable
private fun LowSpaceCard(free: String, onManage: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.home_low_space_title), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.home_low_space_text, free), style = MaterialTheme.typography.bodySmall)
            Button(onClick = onManage) { Text(stringResource(R.string.home_low_space_button)) }
        }
    }
}

@Composable
private fun NotificationsOffCard(onFix: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.home_notif_off_title), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.home_notif_off_text), style = MaterialTheme.typography.bodySmall)
            Button(onClick = onFix) { Text(stringResource(R.string.home_notif_off_button)) }
        }
    }
}

@Composable
private fun EmptyState(onAddContact: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(KumoIcons.Lock, contentDescription = null, tint = Accent, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.home_empty_title), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.home_empty_text),
            textAlign = TextAlign.Center,
            color = TextSecondary,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onAddContact) { Text(stringResource(R.string.home_add_contact)) }
    }
}
