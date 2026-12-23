package app.kumo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kumo.desktop.link.ChatInfo
import app.kumo.desktop.link.ChatItem
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import com.example.tuio.link.LinkProtocol
import com.example.tuio.ui.components.KumoIcons
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Pictures of the phone's chats, in memory only (never written on this computer). */
private object PhoneAvatars {
    private val cache = object : LinkedHashMap<Pair<Long, String>, ImageBitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Pair<Long, String>, ImageBitmap>) = size > 128
    }
    @Synchronized fun get(k: Pair<Long, String>) = cache[k]
    @Synchronized fun put(k: Pair<Long, String>, b: ImageBitmap) { cache[k] = b }
    @Synchronized fun clear() = cache.clear()

    /** The phone re-encoded it, but it still comes over the network: small and checked. */
    fun decode(jpeg: ByteArray): ImageBitmap? = runCatching {
        if (jpeg.size > LinkProtocol.PHOTO_MAX_BYTES) return null
        val dim = org.apache.commons.imaging.Imaging.getImageSize(jpeg)
        if (dim.width !in 1..MAX_SIDE || dim.height !in 1..MAX_SIDE) return null
        org.apache.commons.imaging.Imaging.getBufferedImage(jpeg).toComposeImageBitmap()
    }.getOrNull()

    private const val MAX_SIDE = 1024
}

/** Forgets the phone's pictures (unlinking). */
fun forgetPhoneAvatars() = PhoneAvatars.clear()

/** A chat's picture as on the phone, else its initial (groups: an icon). */
@Composable
fun PhoneAvatar(session: PhoneSession, chat: ChatItem, size: Dp, modifier: Modifier = Modifier) {
    val state by session.state.collectAsState()
    val connected = state is PhoneState.Connected
    val key = chat.photo?.let { chat.id to it }
    val photo by produceState(key?.let(PhoneAvatars::get), key, connected) {
        value = key?.let(PhoneAvatars::get)
        if (value == null && key != null && connected) {
            value = session.chats.fetchPhoto(chat.id)
                ?.let { withContext(Dispatchers.Default) { PhoneAvatars.decode(it) } }
                ?.also { PhoneAvatars.put(key, it) }
        }
    }
    Box(modifier.size(size).clip(CircleShape).background(AccentDark, CircleShape), contentAlignment = Alignment.Center) {
        val p = photo
        when {
            p != null -> Image(p, contentDescription = chat.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            chat.group -> Ic(KumoIcons.Group, size * 0.55f)
            else -> Text(chat.name.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.4f).sp)
        }
    }
}

/**
 * The card of a phone chat (what the phone's contact or group screen shows), read-only: it is
 * asked again whenever the chat changes on the phone. Changes are made on the phone.
 */
@Composable
fun PhoneInfoDialog(session: PhoneSession, chat: ChatItem, onClose: () -> Unit) {
    val state by session.state.collectAsState()
    val connected = state is PhoneState.Connected
    // Phone 1.20.6 or later: a contact's settings and notes are changed from here too.
    val extra = (state as? PhoneState.Connected)?.caps.orEmpty().contains(LinkProtocol.CAP_EXTRA)
    var asked by remember { mutableStateOf(0) }
    LaunchedEffect(chat, connected, asked) {
        if (asked > 0) delay(700) // the phone saves the change first
        if (connected) session.chats.requestInfo(chat.id)
    }
    val last by session.chats.info.collectAsState()
    val info = last?.takeIf { it.chat == chat.id }
    val change: ((String, Map<String, String>) -> Unit)? = if (extra) { a, fields -> session.chats.chatAction(chat.id, a, fields); asked++ } else null
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PhoneAvatar(session, chat, 56.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(info?.get("name") ?: chat.name, color = TextPrimary)
                    info?.get("phone")?.let { Text(it, color = TextSecondary, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        },
        text = {
            Column(Modifier.width(520.dp).heightIn(max = 600.dp).verticalScroll(rememberScrollState())) {
                when {
                    info != null -> when {
                        !info.flag("group") -> ContactCard(info, chat, change)
                        change != null -> Column { ManagedGroupCard(info, session.chats.chats.collectAsState().value.orEmpty(), change) }
                        else -> SelectionContainer { Column { GroupCard(info) } }
                    }
                    connected -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                    else -> Text(t("Il telefono non è raggiungibile"), color = TextSecondary)
                }
                if (change == null) {
                    Spacer(Modifier.height(16.dp))
                    Text(t("Le impostazioni di questa chat si cambiano dal telefono."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(t("Chiudi")) } },
    )
}

@Composable
private fun Line(text: String, color: androidx.compose.ui.graphics.Color = TextPrimary) {
    Text(text, color = color, modifier = Modifier.padding(vertical = 3.dp))
}

@Composable
private fun ContactCard(info: ChatInfo, chat: ChatItem, change: ((String, Map<String, String>) -> Unit)?) {
    if (change == null) SelectionContainer { Column { ContactLines(info, chat) } }
    else {
        SelectionContainer { Column { ContactLines(info, chat, settings = false) } }
        ContactSettings(info, change)
        CommonLines(info)
    }
}

/** A contact's settings and my notes on it, changed on the phone from here (phone 1.20.6). */
@Composable
private fun ContactSettings(info: ChatInfo, change: (String, Map<String, String>) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val notes = notesOf(info)
    // A list the phone cut, or longer than a frame takes, is edited on the phone (nothing is lost).
    val notesEditable = !info.flag("cut") && notes.size <= LinkProtocol.NOTES_MAX
    if (notesEditable) TextButton({ editing = true }) {
        Text(if (notes.isEmpty()) t("Aggiungi informazioni…") else t("Modifica le informazioni…"), color = Accent)
    }
    HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
    if (info["status"] != "INVITED") {
        @Composable fun toggle(label: String, on: Boolean, set: (Boolean) -> Unit) = Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = TextPrimary, modifier = Modifier.weight(1f))
            Switch(on, set, colors = SwitchDefaults.colors(checkedTrackColor = Accent))
        }
        toggle(t("Ricevi automaticamente i file"), info.flag("auto")) { change(if (it) LinkProtocol.A_AUTO_ON else LinkProtocol.A_AUTO_OFF, emptyMap()) }
        toggle(t("Chiamate da questo contatto"), !info.flag("callsOff")) { change(if (it) LinkProtocol.A_CALLS_ON else LinkProtocol.A_CALLS_OFF, emptyMap()) }
    }
    if (editing) NotesDialog(notes, onSave = { list ->
        editing = false
        val fields = mutableMapOf("n" to list.size.toString())
        list.forEachIndexed { i, (l, v) -> fields["l$i"] = l; fields["v$i"] = v }
        change(LinkProtocol.A_NOTES, fields)
    }) { editing = false }
}

/** My notes on a contact (label, value), as on the phone: kept only there, never sent to the contact. */
@Composable
private fun NotesDialog(start: List<Pair<String, String>>, onSave: (List<Pair<String, String>>) -> Unit, onClose: () -> Unit) {
    val rows = remember { start.toMutableStateList() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t("Le tue informazioni")) },
        text = {
            Column(Modifier.width(480.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("Restano solo sul telefono: il contatto non le vede."), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                rows.forEachIndexed { i, (l, v) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(l, { rows[i] = it.take(NOTE_LABEL_MAX) to v }, label = { Text(t("Etichetta")) }, singleLine = true, modifier = Modifier.width(150.dp))
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(v, { rows[i] = l to it.take(NOTE_VALUE_MAX) }, label = { Text(t("Valore")) }, maxLines = 4, modifier = Modifier.weight(1f))
                        TextButton({ rows.removeAt(i) }) { Text(t("Rimuovi"), color = Danger) }
                    }
                }
                if (rows.size < LinkProtocol.NOTES_MAX) TextButton({ rows.add("" to "") }) { Text(t("Aggiungi"), color = Accent) }
            }
        },
        confirmButton = {
            val clean = rows.map { (l, v) -> l.trim() to v.trim() }.filter { it.first.isNotEmpty() || it.second.isNotEmpty() }
            TextButton({ onSave(clean) }, enabled = clean != start) { Text(t("Salva"), color = Accent) }
        },
        dismissButton = { TextButton(onClose) { Text(t("Annulla")) } },
    )
}

private fun notesOf(info: ChatInfo) = (0 until MAX_NOTES).mapNotNull { i ->
    val l = info["x${i}l"].orEmpty(); val v = info["x${i}v"].orEmpty()
    if (l.isEmpty() && v.isEmpty()) null else l to v
}

/** TuIoRepository.setExtraInfo keeps at most these. */
private const val NOTE_LABEL_MAX = 40
private const val NOTE_VALUE_MAX = 1000

@Composable
private fun ContactLines(info: ChatInfo, chat: ChatItem, settings: Boolean = true) {
    val name = info["name"] ?: chat.name
    val mode = if (info["mode"] == "FAST") t("Veloce") else t("Invisibile")
    val status = when {
        info.flag("expired") -> t("invito scaduto")
        info["status"] == "INVITED" -> t("invitato, in attesa che accetti")
        info["status"] == "ACTIVE" -> presence(chat.copy(seen = info.long("seen") ?: chat.seen), System.currentTimeMillis())?.first
        else -> t("in attesa del primo collegamento")
    }
    Line(t("Connessione: {0}", mode) + (status?.let { "  ·  $it" } ?: ""))
    if (info.flag("blocked")) Line(t("Bloccato: non riceve i tuoi messaggi e tu non ricevi i suoi."), Danger)
    Spacer(Modifier.height(10.dp))
    when (info["verification"]) {
        "QR_IN_PERSON" -> Line(t("Verificato di persona tramite QR code."), Accent)
        "SAFETY_CODE" -> Line(t("Verificato confrontando il codice di sicurezza."), Accent)
        null -> Unit
        else -> Line(t("Non verificato. Contatta come vuoi {0} e confrontate il codice di sicurezza.", name), Danger)
    }
    info["code"]?.let { code ->
        Text(t("Codice di sicurezza"), color = TextSecondary, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 6.dp))
        Text(code, fontSize = 30.sp, modifier = Modifier.padding(vertical = 4.dp))
        Text(t("Deve essere uguale a quello che {0} vede sul suo telefono.", name), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
    }
    val notes = notesOf(info)
    if (notes.isNotEmpty()) {
        HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
        Text(t("Le tue informazioni (solo sul telefono)"), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
        for ((l, v) in notes) Line(if (l.isEmpty()) v else "$l: $v")
        if (info.flag("cut")) Line(t("Elenco incompleto: il resto è sul telefono."), TextSecondary)
    }
    if (!settings) return
    HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
    if (info["status"] != "INVITED") {
        Line(if (info.flag("auto")) t("Ricezione automatica dei file: attiva") else t("Ricezione automatica dei file: spenta"))
        Line(if (info.flag("callsOff")) t("Chiamate spente per questo contatto") else t("Chiamate attive"))
    }
    CommonLines(info)
}

@Composable
private fun GroupTop(info: ChatInfo) {
    Line(t("{0} membri", info["members"]?.toIntOrNull() ?: 0))
    if (info["state"] != null && info["state"] != "ACTIVE") Line(t("Non fai più parte di questo gruppo."), Danger)
    HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
}

/** With a 1.20.6 phone: the group is managed from here (see LinkedGroupManage). */
@Composable
private fun ManagedGroupCard(info: ChatInfo, chats: List<ChatItem>, change: (String, Map<String, String>) -> Unit) {
    GroupTop(info)
    LinkedGroupManage(info, chats, change)
    HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
    CommonLines(info)
}

@Composable
private fun GroupCard(info: ChatInfo) {
    val count = info["members"]?.toIntOrNull() ?: 0
    GroupTop(info)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (i in 0 until minOf(count, LinkProtocol.INFO_MAX_MEMBERS)) {
            val n = info["m${i}n"] ?: continue
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(32.dp).background(AccentDark, CircleShape), contentAlignment = Alignment.Center) {
                    Text(n.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Text(if (info.flag("m${i}me")) t("{0} (tu)", n) else n, color = TextPrimary, modifier = Modifier.weight(1f))
                if (info.flag("m${i}a")) Text(t("Amministratore"), color = Accent, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (info.flag("cut")) Line(t("Elenco incompleto: il resto è sul telefono."), TextSecondary)
    info["pending"]?.let { Line(t("Invitati, non ancora entrati: {0}", it), TextSecondary) }
    HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
    CommonLines(info)
}

@Composable
private fun CommonLines(info: ChatInfo) {
    val muted = info.long("mutedUntil")
    Line(
        when {
            muted == null -> t("Notifiche attive")
            muted == Long.MAX_VALUE -> t("Notifiche silenziate")
            else -> t("Notifiche silenziate fino a {0}", DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Lang.locale).format(Date(muted)))
        },
    )
    info.long("disappear")?.let { Line(t("Messaggi a tempo: {0}", timerLabel(it))) }
    if (info.flag("archived")) Line(t("Chat archiviata sul telefono"), TextSecondary)
}

private const val MAX_NOTES = 50
