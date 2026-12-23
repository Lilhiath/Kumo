package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountFiles
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.peer.ChatMessage
import app.kumo.desktop.peer.ChatSummary
import com.example.tuio.ui.components.KumoIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date

/** Durations of timed messages: the same choices as the phone (Models.DISAPPEAR_OPTIONS). */
val TIMER_CHOICES = listOf(
    60_000L, 5 * 60_000L, 60 * 60_000L, 24 * 60 * 60_000L, 7 * 24 * 60 * 60_000L, 28 * 24 * 60 * 60_000L,
)

fun timerLabel(ms: Long): String = when (ms) {
    60_000L -> t("1 minuto")
    5 * 60_000L -> t("5 minuti")
    60 * 60_000L -> t("1 ora")
    24 * 60 * 60_000L -> t("1 giorno")
    7 * 24 * 60 * 60_000L -> t("1 settimana")
    28 * 24 * 60 * 60_000L -> t("4 settimane")
    else -> t("{0} minuti", ms / 60_000)
}

fun dateTime(at: Long): String = SimpleDateFormat("EEE d MMM, HH:mm", Lang.locale).format(Date(at))

/** What can be done with a message (the "more" icon next to it). */
enum class MessageAction { COPY, FORWARD, PIN, UNPIN, EDIT, SEND_NOW, DELETE_ME, DELETE_ALL, WALLPAPER }

@Composable
fun MessageMenu(
    m: ChatMessage, expanded: Boolean, pinned: Boolean, oneToOne: Boolean, vault: Boolean,
    onDismiss: () -> Unit, onAction: (MessageAction) -> Unit,
) {
    DropdownMenu(expanded, onDismiss) {
        fun item(label: String, a: MessageAction, danger: Boolean = false) =
            @Composable {
                val icon = when (a) {
                    MessageAction.COPY -> KumoIcons.Copy
                    MessageAction.FORWARD -> KumoIcons.Forward
                    MessageAction.PIN, MessageAction.UNPIN -> KumoIcons.Pin
                    MessageAction.EDIT -> KumoIcons.Edit
                    MessageAction.SEND_NOW -> KumoIcons.Send
                    MessageAction.WALLPAPER -> KumoIcons.Palette
                    MessageAction.DELETE_ME, MessageAction.DELETE_ALL -> KumoIcons.Delete
                }
                DropdownMenuItem(
                    text = { Text(label, color = if (danger) Danger else TextPrimary) },
                    leadingIcon = { Ic(icon, 20.dp, if (danger) Danger else null) },
                    onClick = { onDismiss(); onAction(a) },
                )
            }
        val real = m.kind != "NOTICE"
        if (real && m.file == null) item(t("Copia il testo"), MessageAction.COPY)()
        if (real && m.viewOnce == 0 && (m.file == null || m.file.available)) item(t("Inoltra…"), MessageAction.FORWARD)()
        if (real && (oneToOne || vault) && m.state != "SCHEDULED") item(if (pinned) t("Togli dall'alto") else t("Fissa in alto"), if (pinned) MessageAction.UNPIN else MessageAction.PIN)()
        if (real && m.outgoing && (oneToOne || vault) && m.viewOnce == 0 && (m.file == null || m.file.caption != null || m.file.available) &&
            app.kumo.desktop.peer.Locations.parse(m.body) == null)
            item(if (m.file != null) t("Modifica la didascalia") else t("Modifica"), MessageAction.EDIT)()
        if (m.state == "SCHEDULED") item(t("Invia ora"), MessageAction.SEND_NOW)()
        if (real && m.viewOnce == 0 && m.file?.available == true && m.file.mime.startsWith("image/")) item(t("Usa come sfondo…"), MessageAction.WALLPAPER)()
        item(if (m.state == "SCHEDULED") t("Annulla l'invio") else t("Elimina per me"), MessageAction.DELETE_ME, danger = true)()
        if (real && m.outgoing && oneToOne && m.state !in setOf("QUEUED", "SCHEDULED")) item(t("Elimina per tutti"), MessageAction.DELETE_ALL, danger = true)()
    }
}

/** Text (or caption) of one of my messages, changed. */
@Composable
fun EditDialog(m: ChatMessage, onSave: (String) -> Unit, onClose: () -> Unit) {
    var text by remember(m.id) { mutableStateOf(m.file?.caption ?: m.body) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (m.file != null) t("Modifica la didascalia") else t("Modifica il messaggio")) },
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
        confirmButton = { TextButton({ onSave(text) }, enabled = text.isNotBlank()) { Text(t("Salva"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** Where to forward: chats in the list (not the current one) and the Vault. */
@Composable
fun ForwardDialog(service: AccountService, m: ChatMessage, from: Long, onDone: (String?) -> Unit) {
    val store = service.store
    val targets by produceState<List<ChatSummary>?>(null) {
        value = withContext(Dispatchers.IO) {
            val vault = store.vaultId()
            listOfNotNull(store.contactAny(vault)?.let { ChatSummary(it, null, 0) }) + store.chats()
        }.filter { it.contact.id != from && (it.contact.active || it.contact.isGroup || it.contact.isVault) }
    }
    var busy by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(t("Inoltra a…")) },
        text = {
            Column(Modifier.width(380.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                val list = targets
                if (list == null) Text("…", color = TextSecondary)
                else list.forEach { target ->
                    IconLabel(
                        (if (target.contact.isVault) "🔐 " else if (target.contact.isGroup) "👥 " else "") + target.contact.name,
                        color = TextPrimary, maxLines = 1, iconTint = TextSecondary,
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            busy = true
                            scope.launch {
                                val err = withContext(Dispatchers.IO) {
                                    runCatching { AccountFiles.forward(store, m, target.contact.id, service.node.groups.takeIf { target.contact.isGroup }) }
                                        .fold({ null }, { t("Non è stato possibile inoltrarlo.") })
                                }
                                service.node.wake(target.contact.id)
                                onDone(err ?: t("Inoltrato a {0}.", target.contact.name))
                            }
                        }.padding(vertical = 9.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton({ onDone(null) }) { Text(t("Annulla")) } },
    )
}

/** When a scheduled message goes out: a few quick choices or a date and time typed in. */
@Composable
fun ScheduleDialog(onPick: (Long) -> Unit, onClose: () -> Unit) {
    val now = System.currentTimeMillis()
    fun at(daysAhead: Int, hour: Int) = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, daysAhead); set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val quick = listOfNotNull(
        t("Tra 1 ora") to now + 60 * 60_000L,
        at(0, 20).takeIf { it > now + 60_000 }?.let { t("Stasera alle 20:00") to it },
        t("Domani alle 9:00") to at(1, 9),
        t("Domani alle 18:00") to at(1, 18),
    )
    val format = remember { SimpleDateFormat("dd/MM/yyyy HH:mm").apply { isLenient = false } }
    var typed by remember { mutableStateOf(format.format(Date(now + 60 * 60_000L))) }
    val parsed = runCatching { format.parse(typed.trim())?.time }.getOrNull()
        ?.takeIf { it > now && it <= now + app.kumo.desktop.peer.PeerStore.MAX_SCHEDULE_AHEAD_MS }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Programma l'invio")) },
        text = {
            Column(Modifier.width(380.dp)) {
                quick.forEach { (label, t) ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(t) }.padding(vertical = 9.dp)) {
                        Text(label, color = Accent, modifier = Modifier.weight(1f))
                        Text(dateTime(t), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    typed, { typed = it.take(16) }, singleLine = true,
                    label = { Text(t("Data e ora (gg/mm/aaaa hh:mm)")) },
                    isError = parsed == null, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("Il messaggio parte a quell'ora se Kumo è aperto (anche nell'area di notifica); altrimenti appena lo riapri."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton({ parsed?.let(onPick) }, enabled = parsed != null) { Text(t("Programma"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** A file about to be sent: caption and, in 1:1 chats, timer and "view once" (photos). */
@Composable
fun FileSendDialog(file: java.io.File, options: Boolean, onSend: (AccountFiles.SendOptions) -> Unit, onClose: () -> Unit) {
    var caption by remember { mutableStateOf("") }
    var timer by remember { mutableStateOf<Long?>(null) }
    var once by remember { mutableStateOf(false) }
    var timerMenu by remember { mutableStateOf(false) }
    val photo = app.kumo.desktop.peer.PeerStore.viewOnceOpenable(app.kumo.desktop.peer.PeerWire.mimeFor(file.name))
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Invia \"{0}\"", file.name)) },
        text = {
            Column(Modifier.width(440.dp)) {
                OutlinedTextField(caption, { caption = it.take(app.kumo.desktop.peer.PeerWire.MAX_CAPTION_CHARS) }, label = { Text(t("Didascalia (facoltativa)")) }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                if (options) {
                    Spacer(Modifier.height(8.dp))
                    Box {
                        TextButton({ timerMenu = true }) {
                            Ic(KumoIcons.Timer, 16.dp, Accent); Spacer(Modifier.width(6.dp))
                            Text(timer?.let { t("Sparisce dopo {0} dalla lettura", timerLabel(it)) } ?: t("Senza timer"), color = Accent)
                        }
                        DropdownMenu(timerMenu, { timerMenu = false }) {
                            DropdownMenuItem(text = { Text(t("Senza timer")) }, onClick = { timer = null; timerMenu = false })
                            TIMER_CHOICES.forEach { ms -> DropdownMenuItem(text = { Text(timerLabel(ms)) }, onClick = { timer = ms; timerMenu = false }) }
                        }
                    }
                    if (photo) Row(Modifier.clickable { once = !once }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(once, { once = it }, colors = CheckboxDefaults.colors(checkedColor = Accent))
                        Column {
                            Text(t("Visualizza una volta"), color = TextPrimary)
                            Text(t("Si apre una volta sola, poi sparisce. Non si può inoltrare."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton({ onSend(AccountFiles.SendOptions(caption.takeIf { it.isNotBlank() }, timer, once && photo)) }) { Text(t("Invia"), color = Accent) } },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

/** The message pinned at the top of the chat: a click jumps to it. */
@Composable
fun PinnedBar(text: String, onJump: () -> Unit, onUnpin: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Bar).clickable(onClick = onJump).padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Ic(KumoIcons.Pin, 16.dp, Accent)
        // A leading emoji (photo, place…) becomes the phone's line icon.
        IconLabel(text, color = TextSecondary, maxLines = 1, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, iconSize = 14.dp)
        IconAction(DeskIcons.Close, t("Togli dai fissati"), onUnpin, tint = TextSecondary, size = 18.dp)
    }
}
