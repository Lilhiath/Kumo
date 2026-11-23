package com.example.tuio.ui.settings

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import com.example.tuio.data.ChatStorage
import com.example.tuio.data.MediaCategory
import com.example.tuio.data.StorageStats
import com.example.tuio.data.TuIoRepository
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.theme.Accent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class StorageViewModel(private val repository: TuIoRepository) : ViewModel() {
    private val _stats = MutableStateFlow<StorageStats?>(null)
    val stats: StateFlow<StorageStats?> = _stats.asStateFlow()

    /** Risultato dell'ultima pulizia: messaggi eliminati e byte liberati. */
    private val _lastCleanup = MutableStateFlow<Pair<Int, Long>?>(null)
    val lastCleanup: StateFlow<Pair<Int, Long>?> = _lastCleanup.asStateFlow()

    init {
        refresh()
    }

    fun refresh() = viewModelScope.launch { _stats.value = repository.storageStats() }

    fun delete(contactId: Long?, category: MediaCategory?, olderThan: Long?) = viewModelScope.launch {
        _lastCleanup.value = repository.deleteMedia(contactId, category, olderThan)
        _stats.value = repository.storageStats()
    }

    fun dismissCleanup() {
        _lastCleanup.value = null
    }
}

/** Età per la pulizia: tutto, oppure solo ciò che è più vecchio di N giorni. */
private enum class Age(@StringRes val label: Int, @StringRes val sentence: Int, val days: Int?) {
    ALL(R.string.storage_age_all, R.string.storage_when_all, null),
    MONTH(R.string.storage_age_month, R.string.storage_when_month, 30),
    QUARTER(R.string.storage_age_quarter, R.string.storage_when_quarter, 90),
    YEAR(R.string.storage_age_year, R.string.storage_when_year, 365),
}

/** Cosa eliminare, scelto dall'utente e da confermare. */
private class Cleanup(val contact: ChatStorage?, val category: MediaCategory?, val age: Age)

@Composable
fun StorageScreen(viewModel: StorageViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    val lastCleanup by viewModel.lastCleanup.collectAsStateWithLifecycle()
    val size: (Long) -> String = { Formatter.formatShortFileSize(context, it) }
    var category by remember { mutableStateOf<MediaCategory?>(null) }
    var age by remember { mutableStateOf(Age.QUARTER) }
    var confirm by remember { mutableStateOf<Cleanup?>(null) }

    ScrollScreen(stringResource(R.string.storage_title), onBack) {
        val s = stats
        if (s == null) {
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            return@ScrollScreen
        }

        // ------------------------------------------------ Riepilogo
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.storage_used, size(s.mediaBytes + s.databaseBytes)), style = MaterialTheme.typography.titleMedium)
                val used = (s.totalBytes - s.freeBytes).coerceAtLeast(0)
                LinearProgressIndicator(
                    progress = { if (s.totalBytes > 0) used.toFloat() / s.totalBytes else 0f },
                    color = if (s.freeBytes < LOW_SPACE) MaterialTheme.colorScheme.error else Accent,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.storage_free, size(s.freeBytes), size(s.totalBytes)),
                    style = MaterialTheme.typography.bodySmall,
                )
                MediaCategory.entries.forEach { cat ->
                    Text("${stringResource(cat.label)}: ${size(s.perCategory[cat] ?: 0)}", style = MaterialTheme.typography.bodySmall)
                }
                Text(stringResource(R.string.storage_database, size(s.databaseBytes)), style = MaterialTheme.typography.bodySmall)
        }
        androidx.compose.material3.HorizontalDivider(color = com.example.tuio.ui.theme.TextSecondary.copy(alpha = 0.15f))
        if (s.freeBytes < LOW_SPACE) {
            InfoBox(stringResource(R.string.storage_low_warning), warning = true)
        }

        // ------------------------------------------------ Pulizia
        Text(stringResource(R.string.storage_cleanup_title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.storage_what), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = category == null, onClick = { category = null }, label = { Text(stringResource(R.string.storage_everything)) })
            MediaCategory.entries.forEach { cat ->
                FilterChip(selected = category == cat, onClick = { category = cat }, label = { Text(stringResource(cat.label)) })
            }
        }
        Text(stringResource(R.string.storage_which), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Age.entries.forEach { a -> FilterChip(selected = age == a, onClick = { age = a }, label = { Text(stringResource(a.label)) }) }
        }
        Button(onClick = { confirm = Cleanup(null, category, age) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.storage_delete_all_chats))
        }

        // ------------------------------------------------ Per chat
        if (s.perChat.isNotEmpty()) {
            androidx.compose.material3.HorizontalDivider(Modifier.padding(top = 8.dp), color = com.example.tuio.ui.theme.TextSecondary.copy(alpha = 0.15f))
            Text(stringResource(R.string.storage_per_chat), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            val catLabels = MediaCategory.entries.associateWith { stringResource(it.label) }
            s.perChat.forEach { chat ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(chat.name ?: stringResource(R.string.storage_deleted_contact), style = MaterialTheme.typography.titleMedium)
                        Text(
                            size(chat.total) + "  ·  " + MediaCategory.entries.filter { (chat.bytes[it] ?: 0) > 0 }
                                .joinToString(" · ") { "${catLabels[it]} ${size(chat.bytes[it] ?: 0)}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = com.example.tuio.ui.theme.TextSecondary,
                        )
                    }
                    TextButton(onClick = { confirm = Cleanup(chat, category, age) }) {
                        Text(stringResource(R.string.storage_delete_this_chat))
                    }
                }
            }
        } else {
            Text(stringResource(R.string.storage_no_attachments), style = MaterialTheme.typography.bodySmall)
        }
    }

    confirm?.let { c ->
        val what = c.category?.let { stringResource(it.label) } ?: stringResource(R.string.storage_everything_long)
        val where = c.contact?.let { stringResource(R.string.storage_where_chat, it.name ?: stringResource(R.string.storage_deleted_contact)) }
            ?: stringResource(R.string.storage_where_all)
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.storage_confirm_title)) },
            text = {
                Text(stringResource(R.string.storage_confirm_text, what, where, stringResource(c.age.sentence)))
            },
            confirmButton = {
                TextButton(onClick = {
                    val cutoff = c.age.days?.let { System.currentTimeMillis() - it * 24L * 60 * 60 * 1000 }
                    viewModel.delete(c.contact?.contactId, c.category, cutoff)
                    confirm = null
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    lastCleanup?.let { (count, freed) ->
        AlertDialog(
            onDismissRequest = viewModel::dismissCleanup,
            title = { Text(stringResource(if (count > 0) R.string.storage_freed_title else R.string.storage_nothing_title)) },
            text = {
                Text(
                    if (count > 0) pluralStringResource(R.plurals.storage_freed_text, count, count, size(freed))
                    else stringResource(R.string.storage_nothing_text)
                )
            },
            confirmButton = { TextButton(onClick = viewModel::dismissCleanup) { Text(stringResource(R.string.action_ok)) } },
        )
    }
}

/** Sotto questa soglia di spazio libero l'app avvisa l'utente. */
const val LOW_SPACE = 500L * 1024 * 1024
