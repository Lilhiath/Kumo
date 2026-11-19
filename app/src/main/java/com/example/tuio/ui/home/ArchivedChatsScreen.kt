package com.example.tuio.ui.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.theme.TextSecondary

/** Impostazioni → Chat archiviate: stesso elenco della Home, ma solo le chat archiviate. */
@Composable
fun ArchivedChatsScreen(
    viewModel: HomeViewModel,
    onBack: () -> Unit,
    onOpenChat: (Long) -> Unit,
    onOpenContact: (Long) -> Unit,
    onSelectMessages: (Long) -> Unit,
) {
    val chats by viewModel.chats.collectAsStateWithLifecycle()
    val connected by viewModel.connected.collectAsStateWithLifecycle()
    val onAction = rememberChatActionHandler(onOpenInfo = onOpenContact, onSelectMessages = onSelectMessages)

    ScrollScreen(stringResource(R.string.archived_title), onBack) {
        InfoBox(stringResource(R.string.archived_info))
        val list = chats ?: return@ScrollScreen
        if (list.isEmpty()) {
            Text(
                stringResource(R.string.archived_empty),
                color = TextSecondary,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        list.forEach { chat ->
            ChatRow(
                chat,
                online = chat.contact.id in connected,
                onClick = { onOpenChat(chat.contact.id) },
                onAction = { onAction(it, chat.contact) },
            )
        }
    }
}
