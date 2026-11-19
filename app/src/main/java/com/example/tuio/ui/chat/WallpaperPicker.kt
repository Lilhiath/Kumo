package com.example.tuio.ui.chat

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.WallChoice
import com.example.tuio.data.WallSlot
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.ChatBackground
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Una casella della scelta: cosa si sceglie, nome e anteprima. */
private class WallTile(val choice: WallChoice, val spec: String?, val label: String, val preview: @Composable (Modifier) -> Unit)

/**
 * Scelta dello sfondo: i nostri, tinta unita, dal telefono o da un'immagine già in Kumo.
 * [slot] = dove si apre la scelta: dentro una chat ([WallSlot.Chat]) si chiede poi se applicarlo
 * solo a quella chat o a tutte; dalle Impostazioni vale per tutte le chat o per l'elenco chat.
 * [current] = impostazione attuale (per evidenziarla).
 */
@Composable
fun WallpaperPicker(slot: WallSlot, current: String?, onDismiss: () -> Unit) {
    val container = appContainer()
    val context = LocalContext.current
    val failText = stringResource(R.string.avatar_error)
    var kumoPicker by rememberSaveable { mutableStateOf(false) }
    // Scelta fatta dentro una chat: in attesa di \"solo questa chat\" o \"tutte le chat\".
    var askScope by remember { mutableStateOf<WallChoice?>(null) }

    // Nello scope dell'app: il salvataggio finisce anche se la finestra si chiude subito.
    val save: (WallSlot, WallChoice, Boolean) -> Unit = { target, choice, clear ->
        container.appScope.launch {
            if (!container.wallpapers.apply(target, choice, clear)) withContext(Dispatchers.Main) {
                Toast.makeText(context, failText, Toast.LENGTH_LONG).show()
            }
        }
    }
    val chosen: (WallChoice) -> Unit = { choice ->
        if (slot is WallSlot.Chat && choice != WallChoice.SameAsOthers) askScope = choice
        else { save(slot, choice, false); onDismiss() }
    }
    val pickFromPhone = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) chosen(WallChoice.FromUri(uri)) else onDismiss()
    }

    askScope?.let { choice ->
        AlertDialog(
            onDismissRequest = { askScope = null },
            title = { Text(stringResource(R.string.wall_scope_title)) },
            text = { Text(stringResource(R.string.wall_scope_text), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { save(slot, choice, false); askScope = null; onDismiss() }) { Text(stringResource(R.string.wall_scope_this)) }
                    OutlinedButton(onClick = {
                        // Tutte le chat: diventa lo sfondo comune e le chat con uno loro lo perdono.
                        save(WallSlot.AllChats, choice, true); askScope = null; onDismiss()
                    }) { Text(stringResource(R.string.wall_scope_all)) }
                    TextButton(onClick = { askScope = null }) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
        return
    }
    if (kumoPicker) {
        com.example.tuio.ui.contacts.KumoImagePickerDialog(
            loadImages = { container.repository.allImages() },
            onPick = { m -> kumoPicker = false; chosen(WallChoice.FromMessage(m.id)) },
            onDismiss = { kumoPicker = false },
        )
        return
    }

    val tiles = buildList {
        if (slot is WallSlot.Chat) add(WallTile(WallChoice.SameAsOthers, null, stringResource(R.string.wall_default)) { m -> Box(m.background(ChatBackground)) { DefaultMark() } })
        add(WallTile(WallChoice.Plain, "", stringResource(R.string.wall_plain)) { m -> Box(m.background(ChatBackground)) })
        WallpaperPreset.entries.forEach { p -> add(WallTile(WallChoice.Preset(p.id), "p:${p.id}", stringResource(p.label)) { m -> WallpaperThumb(p, m) }) }
    }
    val title = when (slot) {
        is WallSlot.Chat -> R.string.wall_title
        WallSlot.AllChats -> R.string.wall_title_all
        WallSlot.Home -> R.string.wall_title_home
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                tiles.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { t ->
                            val selected = t.spec == current || (t.spec == "" && current.isNullOrEmpty() && slot !is WallSlot.Chat)
                            Column(
                                Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { chosen(t.choice) },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                t.preview(
                                    Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(0.6f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .border(if (selected) 3.dp else 1.dp, if (selected) Accent else Color.White.copy(alpha = 0.2f), RoundedCornerShape(12.dp))
                                )
                                Text(
                                    t.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { pickFromPhone.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.wall_from_phone), maxLines = 1) }
                    OutlinedButton(onClick = { kumoPicker = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.wall_from_kumo), maxLines = 1)
                    }
                }
                Text(stringResource(R.string.wall_note), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun DefaultMark() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("↺", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.headlineMedium)
    }
}
