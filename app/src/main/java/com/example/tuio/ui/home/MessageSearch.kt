package com.example.tuio.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.data.ChatSummary
import com.example.tuio.data.TuIoRepository
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.components.listTime
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.TextSecondary

/** Un messaggio trovato: chat (e chi l'ha scritto), testo e data. */
@Composable
fun FoundMessageRow(found: TuIoRepository.FoundMessage, onClick: () -> Unit) {
    val m = found.message
    val you = stringResource(R.string.group_you)
    val chat = if (found.isVault) stringResource(R.string.vault_title) else found.chatName
    val author = when {
        m.outgoing && !found.isVault -> you
        found.isGroup -> m.senderName
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    chat + (author?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(listTime(m.timestamp), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (m.kind == com.example.tuio.data.MessageKind.FILE) {
                    com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Attach, null, 16.dp)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    found.text.replace('\n', ' '),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (m.starred) {
            Spacer(Modifier.width(8.dp))
            com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Star, null, 18.dp)
        }
    }
}

/** Risultati della ricerca dall'elenco chat: chat per nome e messaggi che contengono il testo. */
@Composable
fun SearchResults(
    query: String,
    chats: List<ChatSummary>,
    messages: List<TuIoRepository.FoundMessage>,
    onOpenChat: (Long) -> Unit,
    onOpenMessage: (Long, Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val q = query.trim()
    val byName = remember(q, chats) { if (q.isEmpty()) emptyList() else chats.filter { it.contact.name.contains(q, ignoreCase = true) } }
    LazyColumn(modifier.fillMaxSize()) {
        if (q.length < 2 && byName.isEmpty()) {
            item { Hint(stringResource(R.string.search_min_chars)) }
            return@LazyColumn
        }
        if (byName.isNotEmpty()) {
            item { Section(stringResource(R.string.search_section_chats)) }
            items(byName, key = { "c${it.contact.id}" }) { chat ->
                ChatRow(chat, online = false, onClick = { onOpenChat(chat.contact.id) }, onAction = {})
            }
        }
        if (messages.isNotEmpty()) {
            item { Section(stringResource(R.string.search_section_messages)) }
            items(messages, key = { "m${it.message.id}" }) { f ->
                FoundMessageRow(f) { onOpenMessage(f.message.contactId, f.message.id) }
            }
        }
        if (byName.isEmpty() && messages.isEmpty() && q.length >= 2) {
            item { Hint(stringResource(R.string.search_none)) }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        color = Accent,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = TextSecondary, textAlign = TextAlign.Center)
    }
}

/** ⭐ Messaggi importanti di tutte le chat (solo su questo telefono). Tocca per andarci. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StarredScreen(onBack: () -> Unit, onOpenMessage: (Long, Long) -> Unit) {
    val repo = appContainer().repository
    val flow = remember { repo.observeStarred() }
    val starred by flow.collectAsStateWithLifecycle(initialValue = null)
    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text(stringResource(R.string.starred_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back)) }
                },
            )
        },
    ) { padding ->
        val list = starred ?: return@Scaffold
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.starred_empty), color = TextSecondary, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.Top) {
                items(list, key = { it.message.id }) { f ->
                    FoundMessageRow(f) { onOpenMessage(f.message.contactId, f.message.id) }
                }
            }
        }
    }
}
