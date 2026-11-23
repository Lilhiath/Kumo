package com.example.tuio.ui.components

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Azioni disponibili su una chat. */
enum class ChatAction { INFO, PIN, UNPIN, ARCHIVE, UNARCHIVE, BLOCK, UNBLOCK, SELECT_MESSAGES, CLEAR, DELETE }

/** Cosa fare della chat quando si blocca un contatto. */
enum class AfterBlock { KEEP, ARCHIVE, DELETE_CHAT }

/**
 * Operazioni sulle chat, uguali ovunque (pressione lunga nell'elenco, menu ⋮ in chat, scheda
 * contatto). Girano nello scope dell'app: completano anche se l'utente lascia la schermata.
 */
class ChatActions(
    private val repo: TuIoRepository,
    private val connections: ConnectionManager,
    private val scope: CoroutineScope,
) {
    fun setArchived(contactId: Long, archived: Boolean) = scope.launch { repo.setArchived(contactId, archived) }

    /** Fissa/sblocca in cima alla lista. [onLimit] se ci sono già 4 chat fissate. */
    fun setPinned(contactId: Long, pinned: Boolean, onLimit: () -> Unit) = scope.launch {
        if (!repo.setPinned(contactId, pinned)) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onLimit() }
    }

    fun block(contactId: Long, then: AfterBlock) = scope.launch {
        repo.setBlocked(contactId, true)
        // Una sessione eventualmente aperta viene chiusa subito: da ora non arriva più nulla.
        connections.disconnect(contactId)
        when (then) {
            AfterBlock.KEEP -> Unit
            AfterBlock.ARCHIVE -> repo.setArchived(contactId, true)
            AfterBlock.DELETE_CHAT -> {
                repo.clearChat(contactId)
                repo.setArchived(contactId, true)
            }
        }
    }

    fun unblock(contactId: Long) = scope.launch { repo.setBlocked(contactId, false) }

    fun clear(contactId: Long) = scope.launch { repo.clearChat(contactId) }

    fun delete(contactId: Long) = scope.launch {
        connections.disconnect(contactId)
        repo.deleteContact(contactId)
        // Lo sfondo scelto per quella chat (e l'eventuale immagine cifrata) non serve più.
        runCatching { wallpapers?.forget(contactId) }
    }

    /** Impostato dal contenitore: sfondi delle chat (per pulire quello di una chat eliminata). */
    var wallpapers: com.example.tuio.data.WallpaperStore? = null
}

/** Voci del menu di una chat (in un DropdownMenu). [withInfo] = mostra anche "Info contatto". */
@Composable
fun ChatActionMenuItems(contact: Contact, withInfo: Boolean, onPick: (ChatAction) -> Unit) {
    if (withInfo) {
        KumoMenuItem(stringResource(if (contact.isGroup) R.string.group_action_info else R.string.chat_action_info), { onPick(ChatAction.INFO) })
    }
    if (contact.isPinned) {
        KumoMenuItem(stringResource(R.string.chat_action_unpin), { onPick(ChatAction.UNPIN) })
    } else if (!contact.archived) {
        KumoMenuItem(stringResource(R.string.chat_action_pin), { onPick(ChatAction.PIN) })
    }
    if (contact.archived) {
        KumoMenuItem(stringResource(R.string.chat_action_unarchive), { onPick(ChatAction.UNARCHIVE) })
    } else {
        KumoMenuItem(stringResource(R.string.chat_action_archive), { onPick(ChatAction.ARCHIVE) })
    }
    // Un gruppo non si blocca: si esce (i singoli membri si bloccano dalla scheda del gruppo).
    if (contact.isGroup) {
        // niente
    } else if (contact.blocked) {
        KumoMenuItem(stringResource(R.string.chat_action_unblock), { onPick(ChatAction.UNBLOCK) })
    } else {
        KumoMenuItem(stringResource(R.string.chat_action_block), { onPick(ChatAction.BLOCK) })
    }
    // "Elimina messaggi": si entra nella selezione e si sceglie cosa eliminare (anche tutti).
    KumoMenuItem(stringResource(R.string.chat_action_select_delete), { onPick(ChatAction.SELECT_MESSAGES) })
    KumoMenuItem(
        stringResource(if (contact.isGroup) R.string.group_action_delete else R.string.chat_action_delete),
        { onPick(ChatAction.DELETE) },
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * Gestore delle azioni: esegue subito quelle innocue (archivia) e chiede conferma per le altre.
 * Restituisce la funzione da chiamare quando l'utente sceglie un'azione dal menu.
 */
@Composable
fun rememberChatActionHandler(
    onOpenInfo: (Long) -> Unit = {},
    onDeleted: () -> Unit = {},
    /** "Elimina messaggi": apre la chat con la selezione dei messaggi attiva. */
    onSelectMessages: (Long) -> Unit = {},
): (ChatAction, Contact) -> Unit {
    val context = LocalContext.current
    val actions = appContainer().chatActions
    var pending by remember { mutableStateOf<Pair<ChatAction, Contact>?>(null) }

    pending?.let { (action, contact) ->
        val dismiss = { pending = null }
        when (action) {
            ChatAction.BLOCK -> BlockDialog(contact.name, onDismiss = dismiss) { then ->
                pending = null
                actions.block(contact.id, then)
                Toast.makeText(context, R.string.block_done, Toast.LENGTH_SHORT).show()
            }
            ChatAction.UNBLOCK -> ConfirmDialog(
                title = stringResource(R.string.unblock_title, contact.name),
                text = stringResource(R.string.unblock_text, contact.name),
                confirm = stringResource(R.string.unblock_confirm),
                destructive = false,
                onDismiss = dismiss,
            ) { pending = null; actions.unblock(contact.id) }
            ChatAction.CLEAR -> ConfirmDialog(
                title = stringResource(R.string.contact_clear_title, contact.name),
                text = stringResource(R.string.contact_clear_text),
                confirm = stringResource(R.string.contact_clear_confirm),
                destructive = true,
                onDismiss = dismiss,
            ) { pending = null; actions.clear(contact.id) }
            ChatAction.DELETE -> if (contact.isGroup) ConfirmDialog(
                title = stringResource(R.string.group_delete_title, contact.name),
                text = stringResource(R.string.group_delete_text),
                confirm = stringResource(R.string.action_delete),
                destructive = true,
                onDismiss = dismiss,
            ) { pending = null; actions.delete(contact.id); onDeleted() } else ConfirmDialog(
                title = stringResource(R.string.contact_delete_title, contact.name),
                text = stringResource(R.string.contact_delete_text),
                confirm = stringResource(R.string.action_delete),
                destructive = true,
                onDismiss = dismiss,
            ) { pending = null; actions.delete(contact.id); onDeleted() }
            else -> pending = null
        }
    }

    // Letto qui (nel contesto Compose) e non dentro la lambda: segue i cambi di lingua/configurazione.
    val pinLimitText = stringResource(R.string.pin_limit, TuIoRepository.MAX_PINNED)
    return { action, contact ->
        when (action) {
            ChatAction.INFO -> onOpenInfo(contact.id)
            ChatAction.SELECT_MESSAGES -> onSelectMessages(contact.id)
            ChatAction.PIN -> actions.setPinned(contact.id, true) {
                Toast.makeText(context, pinLimitText, Toast.LENGTH_LONG).show()
            }
            ChatAction.UNPIN -> actions.setPinned(contact.id, false) {}
            ChatAction.ARCHIVE -> {
                // Una chat archiviata non resta fissata in cima.
                if (contact.isPinned) actions.setPinned(contact.id, false) {}
                actions.setArchived(contact.id, true)
                Toast.makeText(context, R.string.chat_archived_toast, Toast.LENGTH_LONG).show()
            }
            ChatAction.UNARCHIVE -> {
                actions.setArchived(contact.id, false)
                Toast.makeText(context, R.string.chat_unarchived_toast, Toast.LENGTH_SHORT).show()
            }
            else -> pending = action to contact
        }
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    destructive: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Blocco con scelta: lascia la chat, archiviala o eliminala. */
@Composable
private fun BlockDialog(name: String, onDismiss: () -> Unit, onConfirm: (AfterBlock) -> Unit) {
    var choice by remember { mutableStateOf(AfterBlock.KEEP) }
    val options = listOf(
        Triple(AfterBlock.KEEP, R.string.block_keep, R.string.block_keep_desc),
        Triple(AfterBlock.ARCHIVE, R.string.block_archive, R.string.block_archive_desc),
        Triple(AfterBlock.DELETE_CHAT, R.string.block_delete, R.string.block_delete_desc),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.block_title, name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.block_text, name), style = MaterialTheme.typography.bodyMedium)
                options.forEach { (value, title, desc) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { choice = value }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = choice == value, onClick = null)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(
                                stringResource(title),
                                fontWeight = FontWeight.Medium,
                                color = if (value == AfterBlock.DELETE_CHAT) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(stringResource(desc), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(choice) }) {
                Text(stringResource(R.string.block_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
