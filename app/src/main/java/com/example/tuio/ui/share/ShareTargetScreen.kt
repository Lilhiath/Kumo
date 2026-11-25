package com.example.tuio.ui.share

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.ui.components.BackTopBar
import com.example.tuio.ui.components.ContactAvatar
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.AccentDark
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * \"Condividi → Kumo\" da un'altra app: si sceglie la chat (contatto, gruppo o Cassaforte) e il
 * contenuto viene copiato cifrato e messo in coda come un normale messaggio.
 */
@Composable
fun ShareTargetScreen(onDone: (Long?) -> Unit) {
    val container = appContainer()
    val repo = container.repository
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val share by container.pendingShare.collectAsStateWithLifecycle()
    val vaultName = stringResource(R.string.vault_name)
    val targets by produceState<List<Contact>?>(null) {
        repo.ensureVault(vaultName)
        value = repo.forwardTargets(excluding = -1)
    }
    var query by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val payload = share
    // Con dei file: il testo condiviso (modificabile) diventa la didascalia dell'ultimo, come in chat.
    // Un testo più lungo di una didascalia non si taglia: parte come messaggio a sé (come prima).
    val longText = (payload?.text?.length ?: 0) > com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS
    var caption by rememberSaveable(payload?.uris?.size) { mutableStateOf(if (longText) "" else payload?.text.orEmpty()) }

    val cancel = {
        container.pendingShare.value = null
        onDone(null)
    }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.share_target_title), cancel) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (payload == null) {
                Text(stringResource(R.string.share_target_nothing), color = TextSecondary, modifier = Modifier.padding(vertical = 16.dp))
                return@Column
            }
            // Cosa si sta inviando: numero di file e/o inizio del testo.
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    if (payload.uris.isNotEmpty()) {
                        Text(pluralStringResource(R.plurals.share_target_files, payload.uris.size, payload.uris.size), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (payload.uris.isEmpty() || longText) payload.text?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = TextSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    Text(stringResource(R.string.share_target_note), style = MaterialTheme.typography.labelSmall, color = TextSecondary, modifier = Modifier.padding(top = 6.dp))
                }
            }
            if (payload.uris.isNotEmpty()) {
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it.take(com.example.tuio.data.TuIoRepository.MAX_CAPTION_CHARS) },
                    label = { Text(stringResource(R.string.caption_hint)) },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(40) },
                label = { Text(stringResource(R.string.share_target_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
            val list = targets
            when {
                sending || list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> LazyColumn(Modifier.weight(1f)) {
                    val filtered = list.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
                    items(filtered, key = { it.id }) { t ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .clickable {
                                    sending = true
                                    // Nello scope dell'app: l'invio finisce anche se si cambia schermata.
                                    container.appScope.launch {
                                        var failed = 0
                                        if (payload.uris.isEmpty() || longText) {
                                            payload.text?.let { runCatching { repo.sendText(t.id, it) }.onFailure { failed++ } }
                                        }
                                        val cap = caption.trim().takeIf { it.isNotEmpty() }
                                        payload.uris.forEachIndexed { i, uri ->
                                            runCatching {
                                                repo.sendFile(t.id, uri, caption = if (i == payload.uris.lastIndex) cap else null)
                                            }.onFailure { failed++ }
                                        }
                                        container.pendingShare.value = null
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                            if (failed > 0) Toast.makeText(context, res.getString(R.string.share_target_failed, failed), Toast.LENGTH_LONG).show()
                                            onDone(t.id)
                                        }
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (t.isVault) {
                                Box(Modifier.size(44.dp).clip(CircleShape).background(AccentDark), contentAlignment = Alignment.Center) {
                                    com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Lock, null, 24.dp)
                                }
                            } else {
                                ContactAvatar(t, 44.dp)
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                if (t.isVault) stringResource(R.string.vault_title) else t.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}
