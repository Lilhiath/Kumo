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

/** Actions available on a chat. */
enum class ChatAction { INFO, PIN, UNPIN, ARCHIVE, UNARCHIVE, HIDE, UNHIDE, BLOCK, UNBLOCK, SELECT_MESSAGES, CLEAR, DELETE }

/** What to do with the chat when a contact is blocked. */
enum class AfterBlock { KEEP, ARCHIVE, DELETE_CHAT }

/**
 * Chat operations, the same everywhere (long press in the list, ⋮ menu in the chat, contact
 * sheet). They run in the app scope: they complete even if the user leaves the screen.
 */
class ChatActions(
    private val repo: TuIoRepository,
    private val connections: ConnectionManager,
    private val scope: CoroutineScope,
) {
    fun setArchived(contactId: Long, archived: Boolean) = scope.launch { repo.setArchived(contactId, archived) }

    fun setHidden(contactId: Long, hidden: Boolean) = scope.launch { repo.setHidden(contactId, hidden) }

    /** Pin/unpin at the top of the list. [onLimit] if 4 chats are already pinned. */
    fun setPinned(contactId: Long, pinned: Boolean, onLimit: () -> Unit) = scope.launch {
        if (!repo.setPinned(contactId, pinned)) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onLimit() }
    }

    fun block(contactId: Long, then: AfterBlock) = scope.launch {
        repo.setBlocked(contactId, true)
        // Any open session is closed right away: from now on nothing arrives.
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
        // The wallpaper chosen for that chat (and any encrypted image) is no longer needed.
        runCatching { wallpapers?.forget(contactId) }
    }

    /** Set by the container: chat wallpapers (to clean up a deleted chat's one). */
    var wallpapers: com.example.tuio.data.WallpaperStore? = null
}

/** A chat's menu items (in a DropdownMenu). [withInfo] = also show "Contact info". */
@Composable
fun ChatActionMenuItems(contact: Contact, withInfo: Boolean, onPick: (ChatAction) -> Unit) {
    if (withInfo) {
        KumoMenuItem(stringResource(if (contact.isGroup) R.string.group_action_info else R.string.chat_action_info), { onPick(ChatAction.INFO) })
    }
    if (contact.isPinned) {
        KumoMenuItem(stringResource(R.string.chat_action_unpin), { onPick(ChatAction.UNPIN) })
    } else if (!contact.archived && !contact.hiddenChat) {
        KumoMenuItem(stringResource(R.string.chat_action_pin), { onPick(ChatAction.PIN) })
    }
    if (contact.archived) {
        KumoMenuItem(stringResource(R.string.chat_action_unarchive), { onPick(ChatAction.UNARCHIVE) })
    } else {
        KumoMenuItem(stringResource(R.string.chat_action_archive), { onPick(ChatAction.ARCHIVE) })
    }
    if (contact.hiddenChat) {
        KumoMenuItem(stringResource(R.string.chat_action_unhide), { onPick(ChatAction.UNHIDE) }, KumoIcons.Lock)
    } else {
        KumoMenuItem(stringResource(R.string.chat_action_hide), { onPick(ChatAction.HIDE) }, KumoIcons.Lock)
    }
    // A group is not blocked: you leave it (single members are blocked from the group sheet).
    if (contact.isGroup) {
        // niente
    } else if (contact.blocked) {
        KumoMenuItem(stringResource(R.string.chat_action_unblock), { onPick(ChatAction.UNBLOCK) })
    } else {
        KumoMenuItem(stringResource(R.string.chat_action_block), { onPick(ChatAction.BLOCK) })
    }
    // "Delete messages": enter selection mode and choose what to delete (all, too).
    KumoMenuItem(stringResource(R.string.chat_action_select_delete), { onPick(ChatAction.SELECT_MESSAGES) })
    KumoMenuItem(
        stringResource(if (contact.isGroup) R.string.group_action_delete else R.string.chat_action_delete),
        { onPick(ChatAction.DELETE) },
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * Action handler: runs harmless ones right away (archive) and asks for confirmation for the others.
 * Returns the function to call when the user picks an action from the menu.
 */
@Composable
fun rememberChatActionHandler(
    onOpenInfo: (Long) -> Unit = {},
    onDeleted: () -> Unit = {},
    /** "Delete messages": opens the chat with message selection active. */
    onSelectMessages: (Long) -> Unit = {},
): (ChatAction, Contact) -> Unit {
    val context = LocalContext.current
    val container = appContainer()
    val actions = container.chatActions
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

    // Read here (in the Compose context) and not inside the lambda: follows language/configuration changes.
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
                // An archived chat does not stay pinned at the top.
                if (contact.isPinned) actions.setPinned(contact.id, false) {}
                actions.setArchived(contact.id, true)
                Toast.makeText(context, R.string.chat_archived_toast, Toast.LENGTH_LONG).show()
            }
            ChatAction.UNARCHIVE -> {
                actions.setArchived(contact.id, false)
                Toast.makeText(context, R.string.chat_unarchived_toast, Toast.LENGTH_SHORT).show()
            }
            // Hidden chats are shown again only with the Kumo PIN: without one, nothing to hide behind.
            ChatAction.HIDE -> if (!container.appLock.pin.isSet.value) {
                Toast.makeText(context, R.string.chat_hide_needs_pin, Toast.LENGTH_LONG).show()
            } else {
                actions.setHidden(contact.id, true)
                // Its named notification must not stay in the shade.
                container.notifier.clearForContact(contact.id)
                Toast.makeText(context, R.string.chat_hidden_toast, Toast.LENGTH_LONG).show()
            }
            ChatAction.UNHIDE -> {
                actions.setHidden(contact.id, false)
                Toast.makeText(context, R.string.chat_unhidden_toast, Toast.LENGTH_SHORT).show()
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

/** Block with a choice: keep the chat, archive it or delete it. */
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
