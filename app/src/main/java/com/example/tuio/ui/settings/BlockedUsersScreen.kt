package com.example.tuio.ui.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.ui.components.ChatAction
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.components.label
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.theme.TextSecondary

/** Impostazioni → Utenti bloccati: elenco dei contatti bloccati con il pulsante per sbloccarli. */
@Composable
fun BlockedUsersScreen(onBack: () -> Unit) {
    val repo = appContainer().repository
    val blockedFlow = remember(repo) { repo.observeBlocked() }
    val blocked by blockedFlow.collectAsStateWithLifecycle(initialValue = null)
    val onAction = rememberChatActionHandler()

    ScrollScreen(stringResource(R.string.blocked_title), onBack) {
        InfoBox(stringResource(R.string.blocked_info))
        val list = blocked ?: return@ScrollScreen
        if (list.isEmpty()) {
            Text(
                stringResource(R.string.blocked_empty),
                color = TextSecondary,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        list.forEach { contact -> BlockedRow(contact) { onAction(ChatAction.UNBLOCK, contact) } }
    }
}

@Composable
private fun BlockedRow(contact: Contact, onUnblock: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        com.example.tuio.ui.components.ContactAvatar(contact, 44.dp)
        Spacer(Modifier.width(16.dp))
        androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
            Text(
                contact.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(contact.mode.label().noEmoji(), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
        androidx.compose.material3.TextButton(onClick = onUnblock) { Text(stringResource(R.string.unblock_confirm)) }
    }
}
