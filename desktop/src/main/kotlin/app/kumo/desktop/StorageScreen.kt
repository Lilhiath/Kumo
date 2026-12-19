package app.kumo.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerStore.FileKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val KIND_LABELS = listOf(
    FileKind.ALL to "Tutto (foto, video, vocali e file)", FileKind.PHOTOS to "Foto", FileKind.VIDEOS to "Video",
    FileKind.VOICE to "Vocali", FileKind.OTHER to "Altri file",
)

private const val DAY = 24L * 60 * 60 * 1000
private val AGE_LABELS = listOf<Pair<Long?, String>>(null to "Tutti", 30 * DAY to "Più vecchi di 1 mese", 90 * DAY to "Più vecchi di 3 mesi", 365 * DAY to "Più vecchi di 1 anno")

/** Space taken by the account on this computer, and freeing it (as the phone's Storage screen). */
@Composable
fun StorageDialog(service: AccountService, onClose: () -> Unit) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val usage by produceState<PeerStore.Usage?>(null, changes) { value = withContext(Dispatchers.IO) { store.usage() } }
    val disk by produceState<Triple<Long, Long, Long>?>(null, changes) {
        value = withContext(Dispatchers.IO) { Triple(store.files.usedBytes(), store.files.freeBytes(), store.files.totalBytes()) }
    }
    var kind by remember { mutableStateOf(FileKind.ALL) }
    var age by remember { mutableStateOf<Long?>(null) }
    var confirm by remember { mutableStateOf<Pair<Long?, String>?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Spazio occupato") },
        text = {
            Column(Modifier.width(520.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                val u = usage
                val d = disk
                if (u == null || d == null) { Text("…", color = TextSecondary); return@Column }
                Text("Kumo occupa ${sizeOf(u.database + d.first)}", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text("Messaggi e contatti: ${sizeOf(u.database)} · allegati: ${sizeOf(d.first)}", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                Text("Spazio libero sul disco: ${sizeOf(d.second)} su ${sizeOf(d.third)}", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                u.byKind.forEach { (k, v) ->
                    Row { Text(KIND_LABELS.first { it.first == k }.second, color = TextPrimary, modifier = Modifier.weight(1f)); Text("${v.first} · ${sizeOf(v.second)}", color = TextSecondary) }
                }
                HorizontalDivider(color = Bar, modifier = Modifier.padding(vertical = 10.dp))
                Text("Libera spazio", color = Accent, fontWeight = FontWeight.SemiBold)
                Text("Cosa:", color = TextSecondary)
                KIND_LABELS.forEach { (k, label) -> Choice(label, kind == k) { kind = k } }
                Text("Quali:", color = TextSecondary)
                AGE_LABELS.forEach { (a, label) -> Choice(label, age == a) { age = a } }
                Spacer(Modifier.height(6.dp))
                TextButton({ confirm = null to "in tutte le chat" }) { Text("Elimina da tutte le chat", color = Danger) }
                if (u.perChat.isNotEmpty()) {
                    Text("Per chat:", color = TextSecondary)
                    u.perChat.forEach { c ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("${c.count} · ${sizeOf(c.bytes)}", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                            TextButton({ confirm = c.contactId to "nella chat con ${c.name}" }) { Text("Elimina", color = Danger) }
                        }
                    }
                } else Text("Nessun allegato salvato.", color = TextSecondary)
                result?.let { Text(it, color = Online, modifier = Modifier.padding(top = 6.dp)) }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Chiudi") } },
    )
    confirm?.let { (chat, where) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Liberare spazio?") },
            text = {
                Text(
                    "Cosa: ${KIND_LABELS.first { it.first == kind }.second.lowercase()}\nDove: $where\nQuali: ${AGE_LABELS.first { it.first == age }.second.lowercase()}\n\n" +
                        "I file vengono eliminati da questo computer; nella chat resta il messaggio, senza il file.\n\n" +
                        "Attenzione: non potrai recuperarli in alcun modo. I messaggi di testo restano.",
                )
            },
            confirmButton = {
                TextButton({
                    confirm = null
                    scope.launch {
                        val (n, bytes) = withContext(Dispatchers.IO) { store.deleteAttachments(kind, age, chat) }
                        result = if (n == 0) "Nessun allegato corrisponde ai filtri scelti." else "Eliminati $n file: liberati ${sizeOf(bytes)}."
                    }
                }) { Text("Elimina", color = Danger) }
            },
            dismissButton = { TextButton({ confirm = null }) { Text("Annulla") } },
        )
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Start) {
        RadioButton(selected, onClick)
        Text(label, color = TextPrimary)
    }
}
