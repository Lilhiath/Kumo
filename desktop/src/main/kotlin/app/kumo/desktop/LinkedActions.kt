package app.kumo.desktop

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kumo.desktop.link.ChatItem
import app.kumo.desktop.link.FoundItem
import kotlinx.coroutines.delay
import app.kumo.desktop.link.MsgItem
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PollItem
import app.kumo.desktop.link.QuoteItem
import com.example.tuio.link.LinkProtocol
import com.example.tuio.ui.components.KumoIcons

/** Most chats pinned on the phone (TuIoRepository.MAX_PINNED). */
private const val PHONE_MAX_PINNED = 4

/**
 * Right click on a chat of the linked phone: the phone's long-press actions (pin, archive, mute,
 * rename, block; with [extra], phone 1.20.5 or later, also take out of the archive, clear and
 * delete). [enabled] = connected to a phone that takes them (1.20.4 or later).
 */
@Composable
fun LinkedChatMenu(session: PhoneSession, c: ChatItem, enabled: Boolean, extra: Boolean = false, content: @Composable () -> Unit) {
    var muting by remember { mutableStateOf(false) }
    var blocking by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    if (!enabled) { content(); return }
    fun act(a: String, extra: Map<String, String> = emptyMap()) = session.chats.chatAction(c.id, a, extra)
    ContextMenuArea(items = {
        buildList {
            add(ContextMenuItem(if (c.pinned) t("Non fissare in cima") else t("Fissa in cima")) { act(if (c.pinned) LinkProtocol.A_UNPIN else LinkProtocol.A_PIN) })
            if (c.archived && extra) add(ContextMenuItem(t("Togli dall'archivio")) { act(LinkProtocol.A_UNARCHIVE) })
            else if (!c.archived) add(ContextMenuItem(t("Archivia")) { act(LinkProtocol.A_ARCHIVE) })
            add(ContextMenuItem(if (c.muted) t("Riattiva le notifiche") else t("Silenzia…")) { if (c.muted) act(LinkProtocol.A_UNMUTE) else muting = true })
            if (!c.group) {
                add(ContextMenuItem(t("Rinomina…")) { renaming = true })
                add(ContextMenuItem(if (c.blocked) t("Sblocca") else t("Blocca")) { if (c.blocked) act(LinkProtocol.A_UNBLOCK) else blocking = true })
            }
            if (extra) {
                add(ContextMenuItem(t("Svuota chat…")) { clearing = true })
                add(ContextMenuItem(t("Elimina chat…")) { deleting = true })
            }
        }
    }) { content() }
    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        title = { Text(t("Svuotare la chat con {0}?", c.name)) },
        text = { Text(t("Tutti i messaggi e i file di questa chat vengono cancellati dal telefono. Non si può annullare."), color = TextSecondary) },
        confirmButton = { TextButton({ clearing = false; act(LinkProtocol.A_CLEAR) }) { Text(t("Svuota"), color = Danger) } },
        dismissButton = { TextButton({ clearing = false }) { Text(t("Annulla")) } },
    )
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(t("Eliminare la chat con {0}?", c.name)) },
        text = {
            Text(
                if (c.group) t("Esci dal gruppo (gli altri lo vedono) e la chat, con tutti i messaggi e i file, viene cancellata dal telefono. Non si può annullare.")
                else t("Il contatto, la chat e tutti i messaggi e i file vengono cancellati dal telefono. Non si può annullare."),
                color = TextSecondary,
            )
        },
        confirmButton = { TextButton({ deleting = false; act(LinkProtocol.A_DELETE_CHAT) }) { Text(t("Elimina"), color = Danger) } },
        dismissButton = { TextButton({ deleting = false }) { Text(t("Annulla")) } },
    )
    if (muting) MuteDialog(c.name, onPick = { until -> muting = false; act(LinkProtocol.A_MUTE, mapOf("until" to until.toString())) }) { muting = false }
    if (blocking) AlertDialog(
        onDismissRequest = { blocking = false },
        title = { Text(t("Bloccare {0}?", c.name)) },
        text = {
            Text(
                t("Non potrà più inviarti nulla né vedere quando sei online, e non ne verrà avvisato. La chat resta nell'elenco: puoi sbloccarlo da qui o dal telefono."),
                color = TextSecondary,
            )
        },
        confirmButton = { TextButton({ blocking = false; act(LinkProtocol.A_BLOCK) }) { Text(t("Blocca"), color = Danger) } },
        dismissButton = { TextButton({ blocking = false }) { Text(t("Annulla")) } },
    )
    if (renaming) {
        var name by remember(c.id) { mutableStateOf(c.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text(t("Rinomina…")) },
            text = {
                Column(Modifier.width(420.dp)) {
                    OutlinedTextField(
                        name, { name = it.take(LinkProtocol.NAME_MAX) }, label = { Text(t("Nome che vedi tu")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(t("Cambia solo sul telefono: il contatto non lo vede e tiene il suo nome."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton({ renaming = false; act(LinkProtocol.A_RENAME, mapOf("name" to name.trim())) }, enabled = name.isNotBlank() && name.trim() != c.name) {
                    Text(t("Salva"), color = Accent)
                }
            },
            dismissButton = { TextButton({ renaming = false }) { Text(t("Annulla")) } },
        )
    }
}

/**
 * A message waiting for approval on the phone (a contact added from a remote invite): as on the
 * phone, nothing of it is shown until accepted. [enabled] = connected.
 */
@Composable
fun LinkedPending(m: MsgItem, from: String, enabled: Boolean, onAccept: () -> Unit, onReject: () -> Unit) {
    val file = m.size >= 0
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Column(
            Modifier.widthIn(max = 360.dp).background(Bar, RoundedCornerShape(12.dp)).padding(12.dp),
        ) {
            Text(
                if (file) t("Nuovo file da {0}", from) else t("Nuovo messaggio da {0}", from),
                color = TextPrimary, fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                if (file) t("{0} · nascosto finché non lo accetti", humanSize(m.size)) else t("Il contenuto è nascosto finché non lo accetti"),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(8.dp))
            Row {
                Button(onAccept, enabled = enabled, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Accetta")) }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onReject, enabled = enabled) { Text(t("Rifiuta"), color = TextPrimary) }
            }
        }
    }
}

/** After the first accepted message, as the phone does: from now on without asking? */
@Composable
fun LinkedAutoAcceptDialog(name: String, onAlways: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Ricevere in automatico?")) },
        text = {
            Text(
                t("Vuoi ricevere i prossimi messaggi e file di {0} senza conferma? Potrai disattivarlo quando vuoi dalla scheda del contatto sul telefono.", name),
                color = TextSecondary,
            )
        },
        confirmButton = { TextButton({ onAlways(); onClose() }) { Text(t("Accetta sempre"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Chiedi ogni volta")) } },
    )
}

/** What the phone refused (shown once, then dismissed). */
@Composable
fun LinkedRefusals(session: PhoneSession) {
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(session) {
        session.chats.refusals.collect { r ->
            text = if (r.what == LinkProtocol.T_CHAT_ACT && r.a == LinkProtocol.A_PIN)
                t("Puoi fissare al massimo {0} chat. Togline una per fissare questa.", PHONE_MAX_PINNED)
            else t("Il telefono non ha accettato l'operazione.")
        }
    }
    text?.let {
        AlertDialog(
            onDismissRequest = { text = null },
            text = { Text(it) },
            confirmButton = { TextButton({ text = null }) { Text("OK") } },
        )
    }
}

/** The quoted message of a reply, as the phone described it. */
@Composable
fun LinkedQuote(q: QuoteItem, chatName: String, group: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.background(ChatBackground.copy(alpha = 0.5f), RoundedCornerShape(6.dp))) {
        Box(Modifier.width(3.dp).height(38.dp).background(Accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
            if (q.missing) Text(t("Messaggio non disponibile"), color = TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            else {
                val who = when {
                    q.mine -> t("Tu")
                    q.sender != null -> q.sender
                    group -> null
                    else -> chatName
                }
                who?.let { Text(it, color = Accent, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                IconLabel(
                    label(q.kind, q.text).lineSequence().firstOrNull().orEmpty().take(120), color = TextSecondary, maxLines = 1,
                    style = MaterialTheme.typography.bodySmall, iconSize = 14.dp,
                )
            }
        }
    }
}

/** A group poll with its votes; a click changes my vote (as on the phone). */
@Composable
fun LinkedPoll(question: String, p: PollItem, canVote: Boolean, onVote: (List<Int>) -> Unit) {
    Column(Modifier.widthIn(min = 280.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Ic(KumoIcons.Poll, 18.dp); Spacer(Modifier.width(6.dp))
            Text(question, color = TextPrimary, fontWeight = FontWeight.SemiBold)
        }
        Text(if (p.multi) t("Puoi scegliere più risposte") else t("Una sola risposta"), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        p.options.forEachIndexed { i, option ->
            val chosen = i in p.mine
            Row(
                Modifier.fillMaxWidth().clickable(enabled = canVote) {
                    onVote(
                        when {
                            p.multi -> (if (chosen) p.mine - i else p.mine + i).sorted()
                            chosen -> emptyList()
                            else -> listOf(i)
                        },
                    )
                }.padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val shape = if (p.multi) RoundedCornerShape(3.dp) else CircleShape
                Box(Modifier.size(16.dp).then(if (chosen) Modifier.background(Accent, shape) else Modifier.border(1.5.dp, TextSecondary, shape)))
                Spacer(Modifier.width(8.dp))
                Text(option, color = TextPrimary, modifier = Modifier.weight(1f))
                Text(p.votes.getOrElse(i) { 0 }.toString(), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Reactions under a bubble: the others' and mine. */
@Composable
fun LinkedReactions(m: MsgItem) {
    // Groups: the phone's summary already counts mine; 1:1: the contact's and mine.
    val parts = m.reacts?.let(::listOf) ?: listOfNotNull(m.their, m.my)
    if (parts.isEmpty()) return
    Text(
        parts.joinToString("  "), fontSize = 15.sp,
        modifier = Modifier.padding(horizontal = 8.dp).background(Bar, RoundedCornerShape(10.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/**
 * Next to the bubble under the mouse: reactions, reply and the "more" menu (copy, edit, delete).
 * [canAct] = I can still write in the chat (otherwise only copy and delete for me). [extra] = the
 * phone takes forward, pin, star and message info (1.20.5); [pinned] = this one is at the top.
 */
@Composable
fun LinkedMessageActions(
    m: MsgItem, chats: app.kumo.desktop.link.LinkedChats, visible: Boolean, canAct: Boolean,
    onReply: (MsgItem) -> Unit, onEdit: (MsgItem) -> Unit,
    extra: Boolean = false, pinned: Boolean = false,
    onForward: (MsgItem) -> Unit = {}, onInfo: (MsgItem) -> Unit = {}, onReschedule: (MsgItem) -> Unit = {},
) {
    var menu by remember(m.id) { mutableStateOf(false) }
    val shown = visible || menu
    fun act(a: String, extra: Map<String, String> = emptyMap()) { chats.messageAction(m.id, a, extra) }
    val scheduled = m.state == "SCHEDULED"
    Box {
        Ic(DeskIcons.More, 20.dp, TextSecondary, Modifier.alpha(if (shown) 1f else 0f).clickable(enabled = shown) { menu = true }.padding(horizontal = 4.dp), t("Altre azioni"))
        DropdownMenu(menu, { menu = false }) {
            @Composable fun item(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, danger: Boolean = false, onClick: () -> Unit) =
                DropdownMenuItem(
                    text = { Text(text, color = if (danger) Danger else TextPrimary) },
                    leadingIcon = { Ic(icon, 20.dp, if (danger) Danger else null) },
                    onClick = { menu = false; onClick() },
                )
            if (m.text.isNotEmpty() && m.kind in setOf(LinkProtocol.K_TEXT, LinkProtocol.K_LOCATION, LinkProtocol.K_POLL) || (isCaptioned(m) && m.text.isNotEmpty())) {
                item(t("Copia il testo"), KumoIcons.Copy) {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(m.text), null)
                }
            }
            if (canAct && editable(m)) item(if (isCaptioned(m)) t("Modifica la didascalia") else t("Modifica"), KumoIcons.Edit) { onEdit(m) }
            if (extra && m.forwardable) item(t("Inoltra…"), KumoIcons.Forward) { onForward(m) }
            if (extra && canAct && !scheduled && m.state !in NOT_PINNABLE) item(if (pinned) t("Togli dall'alto") else t("Fissa in alto"), KumoIcons.Pin) {
                if (pinned) chats.openChat.value?.let { chats.chatAction(it, LinkProtocol.A_UNPIN_MSG) } else act(LinkProtocol.A_PIN_MSG)
            }
            if (extra) item(if (m.starred) t("Togli da importanti") else t("Segna come importante"), KumoIcons.Star) {
                act(if (m.starred) LinkProtocol.A_UNSTAR else LinkProtocol.A_STAR)
            }
            if (extra && hasInfo(m)) item(t("Info messaggio"), KumoIcons.Info) { onInfo(m) }
            // A scheduled message: out now, or at another time (as on the phone).
            if (extra && canAct && scheduled) {
                item(t("Invia ora"), KumoIcons.Send) { act(LinkProtocol.A_SEND_NOW) }
                item(t("Cambia orario…"), KumoIcons.Scheduled) { onReschedule(m) }
            }
            item(if (scheduled) t("Annulla l'invio") else t("Elimina per me"), KumoIcons.Delete, danger = true) { act(LinkProtocol.A_DELETE_ME) }
            if (canAct && m.outgoing && !scheduled && m.state != "QUEUED") item(t("Elimina per tutti"), KumoIcons.Delete, danger = true) { act(LinkProtocol.A_DELETE_ALL) }
        }
    }
    if (canAct && !scheduled) Row(Modifier.padding(horizontal = 6.dp).alpha(if (visible) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
        app.kumo.desktop.peer.PeerWire.QUICK_REACTIONS.forEach { e ->
            Text(e, fontSize = 16.sp, modifier = Modifier
                .background(if (m.my == e) AccentDark else Color.Transparent, CircleShape)
                .clickable(enabled = visible) { act(LinkProtocol.A_REACT, mapOf("emoji" to if (m.my == e) "" else e)) }.padding(3.dp))
        }
        var more by remember { mutableStateOf(false) }
        Box {
            Ic(KumoIcons.Emoji, 18.dp, TextSecondary, Modifier.clickable(enabled = visible) { more = true }.padding(horizontal = 3.dp), t("Altre reazioni"))
            if (more) EmojiPanel(onPick = { e -> act(LinkProtocol.A_REACT, mapOf("emoji" to e)) }, onClose = { more = false }, closeOnPick = true)
        }
        Ic(KumoIcons.Reply, 20.dp, TextSecondary, Modifier.clickable(enabled = visible) { onReply(m) }.padding(horizontal = 4.dp), t("Rispondi"))
    }
}

private fun isCaptioned(m: MsgItem) = m.kind == LinkProtocol.K_PHOTO || m.kind == LinkProtocol.K_VIDEO

/** As the phone's "Pin": not for messages still arriving or rejected (scheduled ones are checked apart). */
private val NOT_PINNABLE = setOf("RECEIVING", "REJECTED", "PENDING_APPROVAL")

/** Something to show in the info: my sent message's times, reactions, earlier versions. */
fun hasInfo(m: MsgItem) = (m.outgoing && m.state != "SCHEDULED") || m.edited || m.my != null || m.their != null || m.reacts != null

/** Where to forward: the other chats of the phone's list (the phone checks again). */
@Composable
fun LinkedForwardDialog(chats: List<ChatItem>, from: Long, onPick: (ChatItem) -> Unit, onClose: () -> Unit) {
    val targets = chats.filter { it.id != from && !it.blocked }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Inoltra a…")) },
        text = {
            Column(Modifier.width(380.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                targets.forEach { c ->
                    IconLabel(
                        (if (c.group) "👥 " else "") + c.name, color = TextPrimary, maxLines = 1, iconTint = TextSecondary,
                        modifier = Modifier.fillMaxWidth().clickable { onPick(c) }.padding(vertical = 9.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/**
 * Info about a message, from the phone: when mine was sent, delivered and read (in groups, by whom),
 * who reacted, and the earlier versions of an edited one.
 */
@Composable
fun LinkedMessageInfoDialog(m: MsgItem, info: app.kumo.desktop.link.MsgInfo?, group: Boolean, chatName: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Info messaggio")) },
        text = {
            Column(Modifier.width(420.dp).heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (info == null) Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                else {
                    @Composable fun line(label: String, at: Long?) = Row(Modifier.fillMaxWidth()) {
                        Text(label, color = Accent, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(at?.let(::dateTime) ?: t("Non ancora"), color = TextPrimary)
                    }
                    @Composable fun title(text: String) = Text(text, color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                    if (m.outgoing && m.state != "SCHEDULED") {
                        line(t("Inviato"), info.long("sent"))
                        if (!group) {
                            line(t("Consegnato"), info.long("delivered"))
                            line(t("Letto"), info.long("read"))
                            Text(t("Se {0} ha disattivato le conferme di lettura, «Letto» non compare.", chatName), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                        } else {
                            listOf(
                                "READ" to t("Letto da"), "DELIVERED" to t("Consegnato a"), "SENT" to t("Inviato a"), "QUEUED" to t("In attesa"),
                            ).forEach { (state, label) ->
                                val people = info.members.filter { it.state == state }
                                if (people.isNotEmpty()) Column {
                                    title(label)
                                    people.forEach { p ->
                                        val at = if (state == "READ") p.read else if (state == "DELIVERED") p.delivered else null
                                        Text(p.name + (at?.let { " · " + dateTime(it) }.orEmpty()), color = TextPrimary, modifier = Modifier.padding(start = 8.dp, top = 2.dp))
                                    }
                                }
                            }
                        }
                    }
                    if (info.reactions.isNotEmpty()) Column {
                        title(t("Reazioni"))
                        info.reactions.forEach { r ->
                            Row(Modifier.padding(start = 8.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(r.emoji, fontSize = 16.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(r.name ?: t("Tu"), color = TextPrimary)
                            }
                        }
                    }
                    if (info.history.isNotEmpty()) Column {
                        title(t("Versioni precedenti"))
                        info.history.asReversed().forEach { v ->
                            Column(Modifier.padding(start = 8.dp, top = 4.dp)) {
                                Text(t("Sostituito {0}", dateTime(v.at)), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                                Text(v.text, color = TextPrimary)
                            }
                        }
                    }
                    if (info.fields["cut"] == "1") Text(t("Elenco accorciato: il resto è sul telefono."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Chiudi")) } },
    )
}

/** One message found on the phone: chat (and sender in groups), text, when. */
@Composable
private fun FoundRow(f: FoundItem, chats: List<ChatItem>, onClick: () -> Unit) {
    val chat = chats.firstOrNull { it.id == f.chat }
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val who = when {
                f.outgoing -> t("Tu")
                chat?.group == true -> f.sender ?: ""
                else -> ""
            }
            Text(
                (chat?.name ?: "") + if (who.isNotEmpty()) " · $who" else "",
                color = Accent, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(shortTime(f.at), color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        }
        IconLabel(label(f.kind, f.text), color = TextPrimary, maxLines = 2, iconTint = TextSecondary)
    }
}

/**
 * Search in the chat list, as on the phone: chats whose name matches, then messages found by the
 * phone ([query] has 2+ letters; asked again after a pause in typing).
 */
@Composable
fun LinkedSearchResults(session: PhoneSession, query: String, chats: List<ChatItem>, onOpen: (Long) -> Unit) {
    var found by remember { mutableStateOf<List<FoundItem>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(query) {
        found = null; failed = false
        delay(400)
        val r = session.chats.find(LinkProtocol.W_SEARCH, query)
        found = r.orEmpty(); failed = r == null
    }
    val names = chats.filter { it.name.contains(query, ignoreCase = true) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        @Composable fun title(text: String) = Text(
            text, color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
        )
        if (names.isNotEmpty()) {
            title(t("Chat"))
            names.forEach { c ->
                IconLabel(
                    (if (c.group) "👥 " else "") + c.name, color = TextPrimary, maxLines = 1, iconTint = TextSecondary,
                    modifier = Modifier.fillMaxWidth().clickable { onOpen(c.id) }.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        }
        title(t("Messaggi"))
        val list = found
        when {
            list == null -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Accent, modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            failed -> Text(t("Il telefono non ha risposto."), color = TextSecondary, modifier = Modifier.padding(16.dp))
            list.isEmpty() -> Text(t("Nessun messaggio trovato."), color = TextSecondary, modifier = Modifier.padding(16.dp))
            else -> list.forEach { f -> FoundRow(f, chats) { onOpen(f.chat) } }
        }
    }
}

/** Messages found on the phone for [what] (LinkProtocol.W_STARRED): picking one opens its chat. */
@Composable
fun LinkedFoundDialog(session: PhoneSession, what: String, q: String, chats: List<ChatItem>, onDone: (FoundItem?) -> Unit) {
    var found by remember { mutableStateOf<List<FoundItem>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(what, q) {
        val r = session.chats.find(what, q)
        found = r.orEmpty(); failed = r == null
    }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(t("Messaggi importanti")) },
        text = {
            Column(Modifier.width(460.dp).heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                val list = found
                when {
                    list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                    failed -> Text(t("Il telefono non ha risposto."), color = TextSecondary)
                    list.isEmpty() -> Text(t("Nessun messaggio importante. Segnane uno dal suo menu."), color = TextSecondary)
                    else -> list.forEach { f -> FoundRow(f, chats) { onDone(f) } }
                }
            }
        },
        confirmButton = { TextButton({ onDone(null) }) { Text(t("Chiudi")) } },
    )
}

/** My texts, and captions that exist (the phone checks again: a caption is changed, not added). */
private fun editable(m: MsgItem) = m.outgoing && m.state != "SCHEDULED" &&
    (m.kind == LinkProtocol.K_TEXT || (isCaptioned(m) && m.text.isNotEmpty()))

/** Text (or caption) of one of my messages, changed on the phone. */
@Composable
fun LinkedEditDialog(m: MsgItem, onSave: (String) -> Unit, onClose: () -> Unit) {
    var text by remember(m.id) { mutableStateOf(m.text) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (isCaptioned(m)) t("Modifica la didascalia") else t("Modifica il messaggio")) },
        text = {
            Column(Modifier.width(460.dp)) {
                OutlinedTextField(text, { text = it.take(10_000) }, maxLines = 8, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text(
                    t("Se il messaggio è già arrivato, chi lo riceve vede che è stato modificato."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton({ onSave(text.trim()) }, enabled = text.isNotBlank() && text.trim() != m.text) { Text(t("Salva"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}
