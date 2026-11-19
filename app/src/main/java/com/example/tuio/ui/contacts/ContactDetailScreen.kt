package com.example.tuio.ui.contacts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import androidx.compose.material3.Icon
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.tuio.crypto.SafetyCode
import com.example.tuio.data.Contact
import com.example.tuio.data.ContactStatus
import com.example.tuio.data.TuIoRepository
import com.example.tuio.data.VerificationMethod
import com.example.tuio.ui.components.ChatAction
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.components.SafetyCodeView
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.label
import com.example.tuio.ui.chat.lastSeenText
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ContactViewModel(private val repository: TuIoRepository, private val contactId: Long) : ViewModel() {
    val contact: StateFlow<Contact?> = repository.observeContact(contactId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun safetyCode(c: Contact) = SafetyCode.compute(repository.myPublicKey(c.mode), c.publicKey)
    fun setAutoAccept(enabled: Boolean) = viewModelScope.launch { repository.setAutoAccept(contactId, enabled) }
    fun setCallsDisabled(disabled: Boolean) = viewModelScope.launch { repository.setCallsDisabled(contactId, disabled) }
    fun markVerified() = viewModelScope.launch { repository.markVerified(contactId, VerificationMethod.SAFETY_CODE) }
    fun rename(name: String) = viewModelScope.launch { repository.renameContact(contactId, name) }

    // Foto e info personali: solo su questo telefono, mai inviate al contatto.
    suspend fun allImages() = repository.allImages()
    // Prima si carica l'immagine, poi l'utente la ritaglia nel cerchio, poi si salva.
    suspend fun avatarSourceFromMessage(messageId: Long) = repository.loadAvatarSourceFromMessage(messageId)
    suspend fun avatarSourceFromUri(uri: android.net.Uri) = repository.loadAvatarSourceFromUri(uri)
    fun setAvatar(bmp: android.graphics.Bitmap, onFail: () -> Unit) = viewModelScope.launch {
        if (!repository.setAvatarBitmap(contactId, bmp)) onFail()
    }
    fun removeAvatar() = viewModelScope.launch { repository.removeAvatar(contactId) }
    fun setExtraInfo(fields: List<com.example.tuio.data.ContactField>) = viewModelScope.launch { repository.setExtraInfo(contactId, fields) }
}

@Composable
fun ContactDetailScreen(
    viewModel: ContactViewModel,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    onOpenMedia: () -> Unit,
    onSelectMessages: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    var avatarMenu by rememberSaveable { mutableStateOf(false) }
    var kumoPicker by rememberSaveable { mutableStateOf(false) }
    // Immagine scelta, in attesa del ritaglio nel cerchio (solo in memoria).
    var cropSource by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val avatarError = { android.widget.Toast.makeText(context, R.string.avatar_error, android.widget.Toast.LENGTH_LONG).show() }
    // Foto dal telefono: il selettore di sistema non richiede permessi; l'immagine viene copiata
    // cifrata e ridotta, l'originale resta dov'è.
    val pickFromPhone = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let { scope.launch { viewModel.avatarSourceFromUri(it)?.let { b -> cropSource = b } ?: avatarError() } }
    }
    val c = contact ?: return
    val code = remember(c.publicKey, c.mode) { viewModel.safetyCode(c) }
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var showCode by rememberSaveable { mutableStateOf(false) }
    // Blocca / archivia / svuota / elimina: stessi dialoghi del menu della chat.
    val onAction = rememberChatActionHandler(onDeleted = onDeleted)

    ScrollScreen(stringResource(R.string.contact_title), onBack) {
        // Intestazione: avatar grande e nome modificabile (anche se preso dalla rubrica).
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            // Tocco sulla foto: la si vede ingrandita (senza foto: la si sceglie). 📷 = cambiarla
            // (solo per te: il contatto non la vede).
            var viewAvatar by remember { mutableStateOf(false) }
            androidx.compose.foundation.layout.Box {
                com.example.tuio.ui.components.ContactAvatar(
                    c, 96.dp,
                    Modifier.clickable { if (c.avatarKey != null) viewAvatar = true else avatarMenu = true },
                )
                Text(
                    "📷",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .background(MaterialTheme.colorScheme.surfaceVariant, androidx.compose.foundation.shape.CircleShape)
                        .clickable { avatarMenu = true }
                        .padding(4.dp),
                )
            }
            if (viewAvatar) com.example.tuio.ui.components.AvatarViewer(c) { viewAvatar = false }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 12.dp).clickable { renaming = c.name },
            ) {
                Text(c.name, style = MaterialTheme.typography.headlineSmall)
                Icon(
                    Icons.Default.Edit,
                    contentDescription = stringResource(R.string.contact_rename),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 8.dp).size(20.dp),
                )
            }
            c.phone?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(
            stringResource(R.string.contact_connection, c.mode.label()) + "  ·  " + when {
                c.inviteExpired() -> stringResource(R.string.chat_status_invite_expired)
                c.isInvited -> stringResource(R.string.chat_status_invited)
                c.status == ContactStatus.ACTIVE -> lastSeenText(c.lastSeen)
                else -> stringResource(R.string.chat_waiting_first)
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        if (c.status == ContactStatus.PENDING_HANDSHAKE) {
            InfoBox(stringResource(R.string.contact_pending_info))
        }

        // ------------------------------------------------ Media della chat
        OutlinedButton(onClick = onOpenMedia, modifier = Modifier.fillMaxWidth()) {
            com.example.tuio.ui.components.KumoLabel(stringResource(R.string.chat_media))
        }

        if (c.isInvited) {
            // Invito non ancora accettato: chiavi sconosciute, niente codice né verifica.
            InfoBox(
                if (c.inviteExpired()) stringResource(R.string.chat_invite_expired_banner, c.name)
                else stringResource(R.string.contact_invited_info)
            )
        } else {
        // ------------------------------------------------ Verifica
        // Il codice non è mostrato subito: si apre in un popup solo quando serve.
        when (c.verification) {
            VerificationMethod.QR_IN_PERSON -> InfoBox(stringResource(R.string.contact_verified_qr))
            VerificationMethod.SAFETY_CODE -> InfoBox(stringResource(R.string.contact_verified_code))
            VerificationMethod.NONE -> InfoBox(stringResource(R.string.contact_not_verified, c.name), warning = true)
        }
        TextButton(onClick = { showCode = true }) {
            com.example.tuio.ui.components.KumoIcon(com.example.tuio.ui.components.KumoIcons.Lock, null, 20.dp)
            Text("  " + stringResource(R.string.code_view))
        }
        }

        // ------------------------------------------------ Le mie info (solo locali)
        ExtraInfoCard(c.extraInfo) { viewModel.setExtraInfo(it) }

        // ------------------------------------------------ Ricezione automatica
        if (!c.isInvited) ElevatedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.contact_auto_title), fontWeight = FontWeight.Bold)
                    Text(
                        if (c.autoAccept) stringResource(R.string.contact_auto_on, c.name)
                        else stringResource(R.string.contact_auto_off),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = c.autoAccept, onCheckedChange = { viewModel.setAutoAccept(it) })
            }
        }

        // ------------------------------------------------ Chiamate (disattivabili per questa chat)
        if (!c.isInvited) ElevatedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.contact_calls_title), fontWeight = FontWeight.Bold)
                    Text(
                        if (c.callsDisabled) stringResource(R.string.contact_calls_off, c.name)
                        else stringResource(R.string.contact_calls_on),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = !c.callsDisabled, onCheckedChange = { viewModel.setCallsDisabled(!it) })
            }
        }

        // ------------------------------------------------ Archivia, blocca, elimina
        if (c.blocked) InfoBox(stringResource(R.string.chat_blocked_banner, c.name), warning = true)
        OutlinedButton(
            onClick = { onAction(if (c.archived) ChatAction.UNARCHIVE else ChatAction.ARCHIVE, c) },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            com.example.tuio.ui.components.KumoLabel(stringResource(if (c.archived) R.string.chat_action_unarchive else R.string.chat_action_archive))
        }
        OutlinedButton(
            onClick = { onAction(if (c.blocked) ChatAction.UNBLOCK else ChatAction.BLOCK, c) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            com.example.tuio.ui.components.KumoLabel(stringResource(if (c.blocked) R.string.chat_action_unblock else R.string.chat_action_block))
        }
        // "Elimina messaggi": apre la chat con la selezione attiva (anche "Tutti").
        OutlinedButton(onClick = onSelectMessages, modifier = Modifier.fillMaxWidth()) {
            com.example.tuio.ui.components.KumoLabel(stringResource(R.string.chat_action_select_delete))
        }
        OutlinedButton(onClick = { onAction(ChatAction.DELETE, c) }, modifier = Modifier.fillMaxWidth()) {
            com.example.tuio.ui.components.KumoLabel("🗑 " + stringResource(R.string.contact_delete), color = MaterialTheme.colorScheme.error)
        }
    }

    if (avatarMenu) {
        AvatarOptionsDialog(
            hasAvatar = c.avatarKey != null,
            onFromKumo = { avatarMenu = false; kumoPicker = true },
            onFromPhone = {
                avatarMenu = false
                pickFromPhone.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
            },
            onRemove = { avatarMenu = false; viewModel.removeAvatar() },
            onDismiss = { avatarMenu = false },
        )
    }
    if (kumoPicker) {
        KumoImagePickerDialog(
            loadImages = { viewModel.allImages() },
            onPick = { m ->
                kumoPicker = false
                scope.launch { viewModel.avatarSourceFromMessage(m.id)?.let { b -> cropSource = b } ?: avatarError() }
            },
            onDismiss = { kumoPicker = false },
        )
    }
    cropSource?.let { source ->
        AvatarCropDialog(
            source = source,
            onCrop = { bmp -> cropSource = null; viewModel.setAvatar(bmp) { avatarError() } },
            onDismiss = { cropSource = null },
        )
    }

    if (showCode) {
        AlertDialog(
            onDismissRequest = { showCode = false },
            title = { Text(stringResource(R.string.code_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SafetyCodeView(code)
                    Text(stringResource(R.string.code_compare, c.name), style = MaterialTheme.typography.bodySmall)
                    if (c.verification == VerificationMethod.NONE) {
                        Text(
                            stringResource(R.string.code_mismatch),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                if (c.verification == VerificationMethod.NONE) {
                    TextButton(onClick = { viewModel.markVerified(); showCode = false }) { Text(stringResource(R.string.code_match)) }
                } else {
                    TextButton(onClick = { showCode = false }) { Text(stringResource(R.string.action_close)) }
                }
            },
            dismissButton = {
                if (c.verification == VerificationMethod.NONE) {
                    TextButton(onClick = { showCode = false }) { Text(stringResource(R.string.action_close)) }
                }
            },
        )
    }

    renaming?.let { current ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.contact_rename)) },
            text = {
                OutlinedTextField(value = current, onValueChange = { renaming = it.take(40) }, singleLine = true)
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.rename(current.trim()); renaming = null },
                    enabled = current.isNotBlank(),
                ) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
