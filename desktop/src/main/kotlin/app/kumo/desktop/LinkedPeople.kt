package app.kumo.desktop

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kumo.desktop.link.ChatInfo
import app.kumo.desktop.link.ChatItem
import app.kumo.desktop.link.GroupInviteItem
import app.kumo.desktop.link.PhoneSession
import com.example.tuio.link.LinkProtocol
import com.example.tuio.ui.components.KumoIcons
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.launch

/** Contacts of the phone's list that can be invited to a group (the phone checks again). */
private fun invitable(chats: List<ChatItem>) = chats.filter { !it.group && !it.blocked }

/** Most invitees of a new group (the phone's group limit, me excluded). */
private val NEW_GROUP_ROOM = app.kumo.desktop.peer.GroupStore.MAX_MEMBERS - 1

/** Chats picked for a request (n, c<i>). */
private fun pickedFields(ids: Collection<Long>): Map<String, String> = buildMap {
    put("n", ids.size.toString())
    ids.forEachIndexed { i, id -> put("c$i", id.toString()) }
}

/**
 * The "+" of the phone's chat list (phone 1.20.5): a new group, an invite to send, an invite
 * received. Everything is done by the phone, as from its own screens.
 */
@Composable
fun LinkedNewMenu(session: PhoneSession, chats: List<ChatItem>, onOpen: (Long) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    Box {
        IconAction(KumoIcons.Plus, t("Nuova chat"), { menu = true })
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ IconLabel(t("Nuovo gruppo"), color = TextPrimary) }, { menu = false; dialog = LinkProtocol.P_NEW_GROUP })
            DropdownMenuItem({ IconLabel(t("Invita un contatto"), color = TextPrimary) }, { menu = false; dialog = LinkProtocol.P_INVITE_LINK })
            DropdownMenuItem({ IconLabel(t("Ho un invito"), color = TextPrimary) }, { menu = false; dialog = LinkProtocol.P_ADD_CONTACT })
        }
    }
    when (dialog) {
        LinkProtocol.P_NEW_GROUP -> LinkedNewGroupDialog(session, chats, { dialog = null; onOpen(it) }) { dialog = null }
        LinkProtocol.P_INVITE_LINK -> LinkedInviteLinkDialog(session) { dialog = null }
        LinkProtocol.P_ADD_CONTACT -> LinkedAddInviteDialog(session, { dialog = null; onOpen(it) }) { dialog = null }
    }
}

/** Contacts to tick, at most [room]. */
@Composable
private fun Checklist(candidates: List<ChatItem>, chosen: Set<Long>, room: Int, onToggle: (Long) -> Unit) {
    if (candidates.isEmpty()) Text(t("Nessun contatto da invitare."), color = TextSecondary)
    else Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
        candidates.forEach { c ->
            val on = c.id in chosen
            Row(
                Modifier.fillMaxWidth().clickable(enabled = on || chosen.size < room) { onToggle(c.id) }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(on, { onToggle(c.id) }, enabled = on || chosen.size < room, colors = CheckboxDefaults.colors(checkedColor = Accent))
                Text(c.name, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun LinkedNewGroupDialog(session: PhoneSession, chats: List<ChatItem>, onCreated: (Long) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(emptySet<Long>()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Nuovo gruppo")) },
        text = {
            Column(Modifier.width(400.dp)) {
                OutlinedTextField(name, { name = it.take(LinkProtocol.NAME_MAX) }, label = { Text(t("Nome del gruppo")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text(t("Invita (fino a {0})", NEW_GROUP_ROOM), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
                Checklist(invitable(chats), chosen, NEW_GROUP_ROOM) { id -> chosen = if (id in chosen) chosen - id else chosen + id }
                Spacer(Modifier.height(8.dp))
                Text(
                    t("Sarai l'amministratore. Il gruppo non ha server: ogni messaggio va, firmato e cifrato, direttamente a ogni membro attraverso Tor."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                if (failed) Text(t("Il telefono non ha risposto."), color = Danger, modifier = Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = {
            TextButton({
                busy = true; failed = false
                scope.launch {
                    val r = session.chats.people(LinkProtocol.P_NEW_GROUP, mapOf("name" to name.trim()) + pickedFields(chosen))
                    busy = false
                    if (r.ok && r.chat != null) onCreated(r.chat) else failed = true
                }
            }, enabled = !busy && name.isNotBlank() && chosen.isNotEmpty()) { Text(t("Crea"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/**
 * An invite made by the phone, to send from here: the person's chat appears on the phone as
 * "invited" until they accept, as when the invite is shared from the phone.
 */
@Composable
private fun LinkedInviteLinkDialog(session: PhoneSession, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var fast by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var made by remember { mutableStateOf<app.kumo.desktop.link.PeopleResult?>(null) }
    var copied by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Invita un contatto")) },
        text = {
            val done = made
            if (done?.link != null) Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                QrImage(done.link, 220.dp)
                Column(Modifier.width(300.dp)) {
                    Text(t("Manda questo messaggio a {0} come preferisci, oppure fagli scansionare il QR.", name.trim()), color = TextSecondary)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        t("L'invito vale una sola volta e scade tra 48 ore. Contiene solo dati pubblici: chi lo intercetta non legge nulla, ma per esserne certi confrontate poi il codice di sicurezza."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(10.dp))
                    TextButton({
                        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(done.text ?: done.link), null); copied = true
                    }) { Text(if (copied) t("Copiato") else t("Copia il testo dell'invito"), color = Accent) }
                }
            } else Column(Modifier.width(420.dp)) {
                OutlinedTextField(name, { name = it.take(LinkProtocol.NAME_MAX) }, label = { Text(t("Nome del contatto")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                @Composable fun mode(value: Boolean, label: String, hint: String) = Row(
                    Modifier.fillMaxWidth().clickable { fast = value }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(fast == value, { fast = value }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                    Column {
                        Text(label, color = TextPrimary)
                        Text(hint, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                // As on the phone: Fast is the suggested one.
                mode(true, t("Veloce"), t("Quando possibile i telefoni si collegano direttamente: più rapida, ma il contatto può vedere il tuo indirizzo IP. Il contenuto è sempre cifrato."))
                mode(false, t("Invisibile"), t("Anonimato completo: nessuno, nemmeno il contatto, vede il tuo indirizzo IP. Più lenta."))
                if (failed) Text(t("Il telefono non ha risposto."), color = Danger, modifier = Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = {
            if (made != null) TextButton(onClose) { Text(t("Fatto")) }
            else TextButton({
                busy = true; failed = false
                scope.launch {
                    val r = session.chats.people(LinkProtocol.P_INVITE_LINK, mapOf("name" to name.trim(), "mode" to if (fast) "FAST" else "HIDDEN"))
                    busy = false
                    if (r.ok && r.link != null) made = r else failed = true
                }
            }, enabled = !busy && name.isNotBlank()) { Text(t("Crea l'invito"), color = Accent) }
        },
        dismissButton = { if (made == null) TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** An invite received (kumo://i/… or the https link), added to the phone's contacts. */
@Composable
private fun LinkedAddInviteDialog(session: PhoneSession, onAdded: (Long) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val parsed = remember(text) { app.kumo.desktop.peer.PeerInvite.parse(text) != null }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Aggiungi da un invito")) },
        text = {
            Column(Modifier.width(420.dp)) {
                OutlinedTextField(text, { text = it.take(1_000); error = null }, label = { Text(t("Incolla qui l'invito")) }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it.take(LinkProtocol.NAME_MAX) }, label = { Text(t("Nome del contatto")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                when {
                    error != null -> Text(error!!, color = Danger)
                    text.isNotBlank() && !parsed -> Text(t("Non è un invito Kumo valido."), color = Danger)
                    else -> Text(t("Il contatto viene aggiunto sul telefono, che si collega attraverso Tor."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton({
                busy = true
                scope.launch {
                    val r = session.chats.people(LinkProtocol.P_ADD_CONTACT, mapOf("link" to text.trim(), "name" to name.trim()))
                    busy = false
                    when {
                        r.ok && r.chat != null -> onAdded(r.chat)
                        r.reason == LinkProtocol.R_OWN -> error = t("È l'invito di questo stesso account.")
                        r.reason == LinkProtocol.R_BAD -> error = t("Non è un invito Kumo valido.")
                        else -> error = t("Non è stato possibile aggiungere il contatto.")
                    }
                }
            }, enabled = !busy && parsed && name.isNotBlank()) { Text(t("Aggiungi"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** Group invites received on the phone, above the chat list: accept or decline from here. */
@Composable
fun LinkedGroupInvites(session: PhoneSession) {
    val invites by session.chats.invites.collectAsState()
    val scope = rememberCoroutineScope()
    invites.forEach { inv -> LinkedInviteRow(inv, onAnswer = { accept -> scope.launch { session.chats.people(if (accept) LinkProtocol.P_INVITE_ACCEPT else LinkProtocol.P_INVITE_DECLINE, mapOf("id" to inv.id.toString())) } }) }
}

@Composable
private fun LinkedInviteRow(inv: GroupInviteItem, onAnswer: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Bar.copy(alpha = 0.5f)).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Ic(KumoIcons.Group, 24.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(inv.group, color = TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (inv.accepted) t("Accettato: in attesa della lista dei membri…") else t("Invito da {0} · {1} membri", inv.from, inv.members),
                color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!inv.accepted) {
            TextButton({ onAnswer(false) }) { Text(t("Rifiuta"), color = TextSecondary) }
            TextButton({ onAnswer(true) }) { Text(t("Accetta"), color = Accent) }
        } else TextButton({ onAnswer(false) }) { Text(t("Annulla"), color = TextSecondary) }
    }
    HorizontalDivider(color = Bar)
}

/**
 * The group screen's actions on the card of a group (phone 1.20.5): admins rename, invite,
 * make admin, remove and cancel invites; anyone leaves.
 */
@Composable
fun LinkedGroupManage(info: ChatInfo, chats: List<ChatItem>, change: (String, Map<String, String>) -> Unit) {
    val admin = info.flag("admin")
    val active = info["state"] == null || info["state"] == "ACTIVE"
    var renaming by remember { mutableStateOf(false) }
    var inviting by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Pair<String, String>?>(null) }
    val count = info["members"]?.toIntOrNull() ?: 0
    Text(t("Membri"), color = TextSecondary, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 4.dp))
    for (i in 0 until minOf(count, LinkProtocol.INFO_MAX_MEMBERS)) {
        val n = info["m${i}n"] ?: continue
        val key = info["m${i}k"]
        val isAdmin = info.flag("m${i}a")
        val me = info.flag("m${i}me")
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (me) t("{0} (tu)", n) else n, color = TextPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (isAdmin) Text(t("Amministratore"), color = Accent, style = MaterialTheme.typography.labelSmall)
            if (admin && active && !me && key != null) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconAction(DeskIcons.More, t("Altro"), { menu = true }, tint = TextSecondary, size = 18.dp)
                    DropdownMenu(menu, { menu = false }) {
                        if (!isAdmin) DropdownMenuItem({ Text(t("Rendi amministratore")) }, { menu = false; change(LinkProtocol.A_GROUP_ADMIN, mapOf("k" to key)) })
                        DropdownMenuItem({ Text(t("Rimuovi dal gruppo"), color = Danger) }, { menu = false; removing = n to key })
                    }
                }
            }
        }
    }
    if (info.flag("cut")) Text(t("Elenco incompleto: il resto è sul telefono."), color = TextSecondary)
    val pending = generateSequence(0) { it + 1 }.takeWhile { info["p${it}c"] != null }.map { info["p${it}n"].orEmpty() to info["p${it}c"]!! }.toList()
    if (pending.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        pending.forEach { (n, c) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t("{0} · invitato", n), color = TextSecondary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (admin && active) TextButton({ change(LinkProtocol.A_GROUP_CANCEL, mapOf("c" to c)) }) { Text(t("Annulla l'invito"), color = TextSecondary) }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val free = info["free"]?.toIntOrNull() ?: 0
        if (admin && active && free > 0) TextButton({ inviting = true }) { Text(t("Invita contatti…"), color = Accent) }
        if (admin && active) TextButton({ renaming = true }) { Text(t("Rinomina il gruppo"), color = Accent) }
        if (active) TextButton({ leaving = true }) { Text(t("Esci dal gruppo"), color = Danger) }
    }
    if (inviting) {
        val members = (0 until count).mapNotNull { info["m${it}i"]?.toLongOrNull() }.toSet()
        val pendingIds = pending.mapNotNull { it.second.toLongOrNull() }.toSet()
        // Not those already in or already invited.
        val candidates = invitable(chats).filter { it.id !in pendingIds && it.id !in members }
        var chosen by remember { mutableStateOf(emptySet<Long>()) }
        val room = info["free"]?.toIntOrNull() ?: 0
        AlertDialog(
            onDismissRequest = { inviting = false },
            title = { Text(t("Invita nel gruppo")) },
            text = {
                Column(Modifier.width(380.dp)) {
                    Checklist(candidates, chosen, room) { id -> chosen = if (id in chosen) chosen - id else chosen + id }
                    Spacer(Modifier.height(8.dp))
                    Text(t("Entrano quando accettano l'invito. Possono invitare solo gli amministratori."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton({ inviting = false; change(LinkProtocol.A_GROUP_INVITE, pickedFields(chosen)) }, enabled = chosen.isNotEmpty()) { Text(t("Invita"), color = Accent) }
            },
            dismissButton = { TextButton({ inviting = false }) { Text(t("Annulla")) } },
        )
    }
    if (renaming) {
        val current = info["name"].orEmpty()
        var name by remember { mutableStateOf(current) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text(t("Rinomina il gruppo")) },
            text = {
                OutlinedTextField(name, { name = it.take(LinkProtocol.NAME_MAX) }, label = { Text(t("Nome del gruppo")) }, singleLine = true, modifier = Modifier.width(380.dp))
            },
            confirmButton = {
                TextButton({ renaming = false; change(LinkProtocol.A_GROUP_RENAME, mapOf("name" to name.trim())) }, enabled = name.isNotBlank() && name.trim() != current) {
                    Text(t("Salva"), color = Accent)
                }
            },
            dismissButton = { TextButton({ renaming = false }) { Text(t("Annulla")) } },
        )
    }
    removing?.let { (n, key) ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(t("Rimuovere {0} dal gruppo?", n)) },
            text = { Text(t("Non riceverà più i messaggi del gruppo. Gli altri membri vengono avvisati."), color = TextSecondary) },
            confirmButton = { TextButton({ removing = null; change(LinkProtocol.A_GROUP_REMOVE, mapOf("k" to key)) }) { Text(t("Rimuovi"), color = Danger) } },
            dismissButton = { TextButton({ removing = null }) { Text(t("Annulla")) } },
        )
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text(t("Uscire da {0}?", info["name"].orEmpty())) },
        text = { Text(t("Gli altri membri vengono avvisati e non riceverai più i messaggi del gruppo. La chat resta sul telefono finché non la elimini."), color = TextSecondary) },
        confirmButton = { TextButton({ leaving = false; change(LinkProtocol.A_GROUP_LEAVE, emptyMap()) }) { Text(t("Esci"), color = Danger) } },
        dismissButton = { TextButton({ leaving = false }) { Text(t("Annulla")) } },
    )
}
