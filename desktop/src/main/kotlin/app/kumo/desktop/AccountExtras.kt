package app.kumo.desktop

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.peer.ChatMessage
import app.kumo.desktop.peer.ChatSummary
import app.kumo.desktop.peer.Contact
import app.kumo.desktop.peer.PeerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
fun SearchField(value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { onChange(it.take(100)) },
        placeholder = { Text(hint, color = TextSecondary) }, singleLine = true,
        trailingIcon = { if (value.isNotEmpty()) IconAction(DeskIcons.Close, t("Cancella"), { onChange("") }, tint = TextSecondary, size = 18.dp) },
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = SurfaceColor),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    )
}

/** A line in the chat list that leads somewhere (archived chats, starred messages). */
@Composable
fun ListLink(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: () -> Unit) {
    if (icon != null) return Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ic(icon, 18.dp, Accent)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Accent, style = MaterialTheme.typography.labelLarge)
    }
    Text(
        text, color = Accent, style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
    )
}

private fun messageText(m: ChatMessage): String =
    m.file?.let { (it.caption ?: it.name) } ?: m.body

/** Messages containing [query]: in every chat, or only in [contactId]'s. Search runs on this computer only. */
@Composable
fun SearchResults(
    store: PeerStore, query: String, contactId: Long?, chats: List<ChatSummary>, includeHidden: Boolean = false, onOpen: (ChatMessage) -> Unit,
) {
    val changes by store.changes.collectAsState()
    val results by produceState<List<ChatMessage>?>(null, query, contactId, changes, includeHidden) {
        value = withContext(Dispatchers.IO) { store.search(query, contactId, includeHidden = includeHidden) }
    }
    val names = chats.associate { it.contact.id to it.contact.name }
    val list = results
    when {
        list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
        list.isEmpty() -> Text(t("Nessun messaggio trovato."), color = TextSecondary, modifier = Modifier.padding(24.dp))
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.id }) { m -> MessageRow(m, if (contactId == null) names[m.contactId] else null) { onOpen(m) } }
        }
    }
}

@Composable
private fun MessageRow(m: ChatMessage, chatName: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(chatName, if (m.outgoing) t("Tu") else m.senderName).joinToString(" · "),
                color = Accent, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Lang.locale).format(Date(m.timestamp)), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        }
        Text(messageText(m), color = TextPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
    HorizontalDivider(color = Bar)
}

/** Starred messages of every chat (on this computer only). */
@Composable
fun StarredDialog(store: PeerStore, chats: List<ChatSummary>, includeHidden: Boolean, onOpen: (ChatMessage) -> Unit, onClose: () -> Unit) {
    val changes by store.changes.collectAsState()
    val starred by produceState<List<ChatMessage>?>(null, changes, includeHidden) {
        value = withContext(Dispatchers.IO) { store.starredMessages(includeHidden) }
    }
    val names = chats.associate { it.contact.id to it.contact.name }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Messaggi importanti")) },
        text = {
            Box(Modifier.width(560.dp).heightIn(max = 520.dp)) {
                val list = starred
                when {
                    list == null -> CircularProgressIndicator(color = Accent)
                    list.isEmpty() -> Text(
                        t("Nessun messaggio importante. Passa il mouse su un messaggio e clicca l'icona a stella per ritrovarlo qui. Resta solo su questo computer."),
                        color = TextSecondary,
                    )
                    else -> LazyColumn { items(list, key = { it.id }) { m -> MessageRow(m, names[m.contactId]) { onOpen(m) } } }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Chiudi")) } },
    )
}

/** Right click on a chat: the same actions as a long press on the phone. */
@Composable
fun ChatRowMenu(service: AccountService, c: ChatSummary, canHide: Boolean, onDetails: () -> Unit, content: @Composable () -> Unit) {
    val store = service.store
    val scope = rememberCoroutineScope()
    var muting by remember { mutableStateOf(false) }
    var blocking by remember { mutableStateOf(false) }
    var noRoom by remember { mutableStateOf(false) }
    val k = c.contact
    fun io(block: () -> Unit) = scope.launch { withContext(Dispatchers.IO) { block() } }
    ContextMenuArea(items = {
        buildList {
            if (!k.archived && !k.hidden) add(ContextMenuItem(if (k.pinned) t("Non fissare in cima") else t("Fissa in cima")) {
                scope.launch { if (!withContext(Dispatchers.IO) { store.setPinned(k.id, !k.pinned) }) noRoom = true }
            })
            add(ContextMenuItem(if (k.archived) t("Togli dall'archivio") else t("Archivia")) { io { store.setArchived(k.id, !k.archived) } })
            // Hidden chats need the Kumo PIN (typed in the search to see them again).
            if (canHide || k.hidden) add(ContextMenuItem(if (k.hidden) t("Mostra di nuovo nell'elenco") else t("Nascondi chat")) { io { store.setHidden(k.id, !k.hidden) } })
            add(ContextMenuItem(if (k.muted) t("Riattiva le notifiche") else t("Silenzia…")) { if (k.muted) io { store.setMuted(k.id, 0) } else muting = true })
            if (!k.isGroup) {
                add(ContextMenuItem(t("Scheda del contatto")) { onDetails() })
                add(ContextMenuItem(t("Blocca")) { blocking = true })
            }
        }
    }) { content() }
    if (muting) MuteDialog(k.name, onPick = { until -> muting = false; io { store.setMuted(k.id, until) } }) { muting = false }
    if (blocking) BlockDialog(k.name, onBlock = {
        blocking = false
        scope.launch { withContext(Dispatchers.IO) { store.setBlocked(k.id, true) }; service.node.disconnect(k.id) }
    }) { blocking = false }
    if (noRoom) AlertDialog(
        onDismissRequest = { noRoom = false },
        text = { Text(t("Puoi fissare al massimo {0} chat. Togline una per fissare questa.", PeerStore.MAX_PINNED)) },
        confirmButton = { TextButton({ noRoom = false }) { Text("OK") } },
    )
}

/** For how long notifications stay off (as the phone: 8 hours, 1 week, always). */
@Composable
fun MuteDialog(name: String, onPick: (Long) -> Unit, onClose: () -> Unit) {
    val now = System.currentTimeMillis()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Silenziare {0}?", name)) },
        text = {
            Column {
                Text(t("I messaggi arrivano lo stesso, senza notifica."), color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                listOf(t("8 ore") to now + 8L * 3_600_000, t("1 settimana") to now + 7L * 86_400_000, t("Sempre") to Long.MAX_VALUE).forEach { (label, until) ->
                    Text(label, color = Accent, modifier = Modifier.fillMaxWidth().clickable { onPick(until) }.padding(vertical = 10.dp))
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

@Composable
fun BlockDialog(name: String, onBlock: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Bloccare {0}?", name)) },
        text = {
            Text(
                t("Non potrà più inviarti nulla né vedere quando sei online, e non ne verrà avvisato. La chat sparisce dall'elenco; puoi sbloccarlo da Impostazioni → Utenti bloccati."),
                color = TextSecondary,
            )
        },
        confirmButton = { TextButton(onBlock) { Text(t("Blocca"), color = Danger) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/**
 * The contact's card: the name I see for them, private notes, verification, notifications,
 * archive, block, delete. Everything here stays on this computer (the contact is not told).
 */
@Composable
fun ContactDetailsDialog(service: AccountService, id: Long, onDeleted: () -> Unit, onClose: () -> Unit) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val contact by produceState<Contact?>(null, id, changes) { value = withContext(Dispatchers.IO) { store.contactAny(id) } }
    val scope = rememberCoroutineScope()
    fun io(block: () -> Unit) = scope.launch { withContext(Dispatchers.IO) { block() } }
    val k = contact ?: return
    var name by remember(k.id, k.name) { mutableStateOf(k.name) }
    var notes by remember(k.id) { mutableStateOf(k.notes.orEmpty()) }
    var muting by remember { mutableStateOf(false) }
    var blocking by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (notes != k.notes.orEmpty()) io { store.setNotes(k.id, notes) }; onClose() },
        title = { Text(k.name) },
        text = {
            Column(Modifier.width(520.dp).heightIn(max = 600.dp).verticalScroll(rememberScrollState())) {
                if (!k.isGroup) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { name = it.take(40) }, label = { Text(t("Nome che vedi tu")) }, singleLine = true, modifier = Modifier.weight(1f))
                        TextButton({ io { store.rename(k.id, name) } }, enabled = name.isNotBlank() && name.trim() != k.name) { Text(t("Salva"), color = Accent) }
                    }
                    Text(t("Solo su questo computer: il contatto non lo vede e tiene il suo nome."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        if (k.verified) t("Verificato: avete confrontato il codice di sicurezza.") else t("Non verificato: confrontate il codice di sicurezza (icona dello scudo in alto nella chat)."),
                        color = if (k.verified) Accent else TextSecondary,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        notes, { notes = it.take(PeerStore.MAX_NOTES) }, label = { Text(t("Le tue note su questo contatto")) },
                        minLines = 2, maxLines = 6, modifier = Modifier.fillMaxWidth(),
                    )
                    Text(t("Restano solo su questo computer e non vengono mai inviate."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(12.dp))
                }
                Text(
                    when {
                        !k.muted -> t("Notifiche attive")
                        k.mutedUntil == Long.MAX_VALUE -> t("Notifiche silenziate")
                        else -> t("Notifiche silenziate fino a {0}", DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Lang.locale).format(Date(k.mutedUntil)))
                    },
                    color = TextPrimary,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ if (k.muted) io { store.setMuted(k.id, 0) } else muting = true }) { Text(if (k.muted) t("Riattiva notifiche") else t("Silenzia…"), color = Accent) }
                    OutlinedButton({ io { store.setArchived(k.id, !k.archived) } }) { Text(if (k.archived) t("Togli dall'archivio") else t("Archivia"), color = Accent) }
                }
                if (k.kind == "CONTACT") {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t("Chiamate con questo contatto"), color = TextPrimary, modifier = Modifier.weight(1f))
                        Switch(!k.callsOff, { on -> io { store.setCallsOff(k.id, !on) } })
                    }
                    Text(
                        if (k.callsOff) t("Spente: le sue chiamate vengono rifiutate (nella chat resta «Chiamata persa») e tu non puoi chiamarlo.") else t("Può chiamarti e puoi chiamarlo."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!k.isGroup) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ blocking = true }) { Text(t("Blocca"), color = Danger) }
                        OutlinedButton({ deleting = true }) { Text(t("Elimina contatto"), color = Danger) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ if (notes != k.notes.orEmpty()) io { store.setNotes(k.id, notes) }; onClose() }) { Text(t("Fatto")) } },
    )
    if (muting) MuteDialog(k.name, onPick = { until -> muting = false; io { store.setMuted(k.id, until) } }) { muting = false }
    if (blocking) BlockDialog(k.name, onBlock = {
        blocking = false
        scope.launch { withContext(Dispatchers.IO) { store.setBlocked(k.id, true) }; service.node.disconnect(k.id); onClose() }
    }) { blocking = false }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(t("Eliminare {0}?", k.name)) },
        text = { Text(t("La chat e i file spariscono da questo computer e il contatto non potrà più collegarsi (servirebbe un nuovo invito).")) },
        confirmButton = {
            TextButton({
                deleting = false
                scope.launch { withContext(Dispatchers.IO) { store.deleteContact(k.id) }; service.node.disconnect(k.id); onDeleted(); onClose() }
            }) { Text(t("Elimina"), color = Danger) }
        },
        dismissButton = { TextButton({ deleting = false }) { Text(t("Annulla")) } },
    )
}

/** Settings → blocked users, with Unblock. */
@Composable
fun BlockedUsers(service: AccountService) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val blocked by produceState(emptyList<Contact>(), changes) { value = withContext(Dispatchers.IO) { store.blockedContacts() } }
    val scope = rememberCoroutineScope()
    Text(t("Utenti bloccati: {0}", blocked.size), color = TextPrimary)
    if (blocked.isEmpty()) Text(t("Nessuno. Per bloccare qualcuno: tasto destro sulla sua chat → Blocca."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
    blocked.forEach { k ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(k.name, color = TextSecondary, modifier = Modifier.weight(1f))
            TextButton({
                scope.launch { withContext(Dispatchers.IO) { store.setBlocked(k.id, false) }; service.node.wake(k.id) }
            }) { Text(t("Sblocca"), color = Accent) }
        }
    }
}
