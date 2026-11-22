package com.example.tuio.ui.groups

import com.example.tuio.ui.settings.noEmoji

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.data.GroupInfo
import com.example.tuio.data.GroupMember
import com.example.tuio.data.GroupState
import com.example.tuio.data.MAX_GROUP_MEMBERS
import com.example.tuio.data.TuIoRepository
import com.example.tuio.ui.components.AfterBlock
import com.example.tuio.ui.components.Avatar
import com.example.tuio.ui.components.BackTopBar
import com.example.tuio.ui.components.ChatAction
import com.example.tuio.ui.components.ContactAvatar
import com.example.tuio.ui.components.KumoIcon
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.components.KumoLabel
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.components.rememberChatActionHandler
import com.example.tuio.ui.contacts.AvatarOptionsDialog
import com.example.tuio.ui.contacts.KumoImagePickerDialog
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// ==================================================================== Nuovo gruppo

class NewGroupViewModel(private val repository: TuIoRepository) : ViewModel() {
    suspend fun candidates(): List<Contact> = repository.groups.candidates()

    fun create(name: String, ids: List<Long>, onFail: () -> Unit, done: (Long) -> Unit) = viewModelScope.launch {
        runCatching { repository.groups.createGroup(name, ids) }
            .onSuccess(done)
            .onFailure { android.util.Log.e("Groups", "Creazione gruppo fallita", it); onFail() }
    }
}

/**
 * Nuovo gruppo: nome e contatti da invitare (massimo [MAX_GROUP_MEMBERS] persone, me compreso).
 * Gli invitati entrano solo quando accettano.
 */
@Composable
fun NewGroupScreen(viewModel: NewGroupViewModel, onBack: () -> Unit, onCreated: (Long) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val selected = remember { mutableStateListOf<Long>() }
    val candidates by produceState<List<Contact>?>(null) { value = viewModel.candidates() }
    var creating by remember { mutableStateOf(false) }

    Scaffold(
        topBar = { BackTopBar(stringResource(R.string.group_new_title), onBack) },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Button(
                    onClick = {
                        creating = true
                        viewModel.create(name.trim(), selected.toList(), onFail = { creating = false }, done = onCreated)
                    },
                    enabled = !creating && name.isNotBlank() && selected.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                ) {
                    Text(stringResource(R.string.group_create, selected.size))
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(40) },
                label = { Text(stringResource(R.string.group_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.group_new_info), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.size(12.dp))
            Text(
                stringResource(R.string.group_pick_members, selected.size, MAX_GROUP_MEMBERS - 1),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            val list = candidates
            when {
                list == null -> Unit
                list.isEmpty() -> InfoBox(stringResource(R.string.group_no_candidates), modifier = Modifier.padding(top = 12.dp))
                else -> ContactChecklist(list, selected, max = MAX_GROUP_MEMBERS - 1, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Elenco di contatti con la spunta (al massimo [max] scelti). */
@Composable
private fun ContactChecklist(contacts: List<Contact>, selected: SnapshotStateList<Long>, max: Int, modifier: Modifier = Modifier) {
    LazyColumn(modifier) {
        items(contacts, key = { it.id }) { c ->
            val checked = c.id in selected
            val enabled = checked || selected.size < max
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled) { if (checked) selected.remove(c.id) else selected.add(c.id) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ContactAvatar(c, 40.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    c.name + if (c.isVerified) " ✓" else "",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            }
        }
    }
}

// ==================================================================== Info gruppo

class GroupViewModel(private val repository: TuIoRepository, private val groupId: Long) : ViewModel() {
    val contact: StateFlow<Contact?> = repository.observeContact(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val group: StateFlow<GroupInfo?> = repository.groups.observeGroup(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    suspend fun candidates(): List<Contact> = repository.groups.candidates()
    fun invite(ids: List<Long>) = viewModelScope.launch { repository.groups.invite(groupId, ids) }
    fun cancelInvite(contactId: Long) = viewModelScope.launch { repository.groups.cancelInvite(groupId, contactId) }
    fun rename(name: String) = viewModelScope.launch { repository.groups.rename(groupId, name) }
    fun makeAdmin(m: GroupMember) = viewModelScope.launch { repository.groups.makeAdmin(groupId, m.key) }
    fun remove(m: GroupMember) = viewModelScope.launch { repository.groups.removeMember(groupId, m.key) }
    fun leave() = viewModelScope.launch { repository.groups.leave(groupId) }
    /** Chiedo a un membro (non ancora contatto) di aggiungerci ai contatti. */
    fun requestContact(m: GroupMember) = viewModelScope.launch { m.contactId?.let { repository.groups.requestContact(it) } }

    // Foto del gruppo: la sceglie un admin e arriva a tutti i membri (cifrata, solo dentro il gruppo).
    suspend fun allImages() = repository.allImages()
    // Prima si carica l'immagine, poi l'admin la ritaglia nel cerchio, poi si salva e si manda a tutti.
    suspend fun avatarSourceFromMessage(messageId: Long) = repository.loadAvatarSourceFromMessage(messageId)
    suspend fun avatarSourceFromUri(uri: android.net.Uri) = repository.loadAvatarSourceFromUri(uri)
    /** Foto appena scattata: caricata per il ritaglio, poi la copia in chiaro viene cancellata. */
    suspend fun avatarSourceFromCamera(file: java.io.File, uri: android.net.Uri): android.graphics.Bitmap? = try {
        repository.loadAvatarSourceFromUri(uri)
    } finally {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.delete() }
    }
    fun setAvatar(bmp: android.graphics.Bitmap, onFail: () -> Unit) = viewModelScope.launch {
        if (repository.setAvatarBitmap(groupId, bmp)) repository.groups.photoChanged(groupId) else onFail()
    }
    fun removeAvatar() = viewModelScope.launch {
        repository.removeAvatar(groupId)
        repository.groups.photoChanged(groupId)
    }
}

@Composable
fun GroupInfoScreen(
    viewModel: GroupViewModel,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    onOpenMedia: () -> Unit,
    onSelectMessages: () -> Unit,
) {
    val context = LocalContext.current
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    val group by viewModel.group.collectAsStateWithLifecycle()
    var avatarMenu by rememberSaveable { mutableStateOf(false) }
    var kumoPicker by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var memberMenu by remember { mutableStateOf<GroupMember?>(null) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    // Immagine scelta, in attesa del ritaglio nel cerchio (solo in memoria).
    var cropSource by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val avatarError = { Toast.makeText(context, R.string.avatar_error, Toast.LENGTH_LONG).show() }
    val pickFromPhone = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { scope.launch { viewModel.avatarSourceFromUri(it)?.let { b -> cropSource = b } ?: avatarError() } }
    }
    // Foto del gruppo dalla fotocamera: l'app fotocamera scrive in un file temporaneo di Kumo,
    // cancellato appena la foto è stata ridotta e salvata cifrata.
    val store = appContainer().attachments
    var cameraFile by rememberSaveable(stateSaver = com.example.tuio.ui.chat.CaptureSaver) { mutableStateOf<Pair<java.io.File, android.net.Uri>?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile ?: return@rememberLauncherForActivityResult
        cameraFile = null
        if (ok && f.first.length() > 0) {
            scope.launch { viewModel.avatarSourceFromCamera(f.first, f.second)?.let { b -> cropSource = b } ?: avatarError() }
        } else {
            f.first.delete()
        }
    }
    val launchCamera: () -> Unit = {
        val f = store.newCameraFile(false)
        cameraFile = f
        try {
            takePhoto.launch(f.second)
        } catch (_: android.content.ActivityNotFoundException) {
            cameraFile = null
            f.first.delete()
            Toast.makeText(context, R.string.chat_error_no_camera_app, Toast.LENGTH_LONG).show()
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera() else Toast.makeText(context, R.string.chat_error_camera_permission, Toast.LENGTH_LONG).show()
    }
    val onAction = rememberChatActionHandler(onDeleted = onDeleted)
    val actions = appContainer().chatActions
    val c = contact ?: return
    val g = group ?: return

    ScrollScreen(stringResource(R.string.group_info_title), onBack) {
        // ------------------------------------------------ Intestazione
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            // La foto del gruppo la vedono tutti (tocco = ingrandita); la cambiano solo gli admin (📷,
            // o tocco sul cerchio vuoto quando non c'è ancora).
            var viewAvatar by remember { mutableStateOf(false) }
            Box {
                ContactAvatar(
                    c, 96.dp,
                    Modifier.clickable(enabled = c.avatarKey != null || g.iAmAdmin) {
                        if (c.avatarKey != null) viewAvatar = true else avatarMenu = true
                    },
                )
                if (g.iAmAdmin) {
                    Text(
                        "📷",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                            .clickable { avatarMenu = true }
                            .padding(4.dp),
                    )
                }
            }
            if (viewAvatar) com.example.tuio.ui.components.AvatarViewer(c) { viewAvatar = false }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 12.dp).clickable(enabled = g.iAmAdmin) { renaming = c.name },
            ) {
                Text(c.name, style = MaterialTheme.typography.headlineSmall)
                // I gruppi passano sempre e solo da Tor.
                com.example.tuio.ui.components.SecureBadge(20.dp, Modifier.padding(start = 8.dp))
                if (g.iAmAdmin) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = stringResource(R.string.group_rename),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 8.dp).size(20.dp),
                    )
                }
            }
            Text(
                stringResource(R.string.group_member_count, g.members.size, MAX_GROUP_MEMBERS),
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
        }
        when (g.state) {
            GroupState.ACTIVE -> InfoBox(stringResource(R.string.group_security_info))
            GroupState.LEFT -> InfoBox(stringResource(R.string.group_left_banner), warning = true)
            GroupState.REMOVED -> InfoBox(stringResource(R.string.group_removed_banner), warning = true)
        }
        OutlinedButton(onClick = onOpenMedia, modifier = Modifier.fillMaxWidth()) { KumoLabel(stringResource(R.string.chat_media)) }

        // ------------------------------------------------ Membri
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(
                    stringResource(R.string.group_members_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                if (g.iAmAdmin && g.freeSlots > 0) {
                    Row(
                        Modifier.fillMaxWidth().clickable { adding = true }.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KumoIcon(KumoIcons.PersonAdd, null, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.group_add_members), color = Accent, fontWeight = FontWeight.Medium)
                    }
                }
                g.members.forEach { m ->
                    MemberRow(m, clickable = !m.isMe && (g.iAmAdmin || !m.isContact)) { memberMenu = m }
                }
                g.pending.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ContactAvatar(p, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(stringResource(R.string.group_invited_pending), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                        if (g.iAmAdmin) TextButton(onClick = { viewModel.cancelInvite(p.id) }) { Text(stringResource(R.string.action_cancel)) }
                    }
                }
            }
        }
        if (g.isActive) InfoBox(stringResource(R.string.group_privacy_info))

        // ------------------------------------------------ Azioni
        OutlinedButton(
            onClick = { onAction(if (c.archived) ChatAction.UNARCHIVE else ChatAction.ARCHIVE, c) },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) { KumoLabel(stringResource(if (c.archived) R.string.chat_action_unarchive else R.string.chat_action_archive)) }
        OutlinedButton(onClick = onSelectMessages, modifier = Modifier.fillMaxWidth()) {
            KumoLabel(stringResource(R.string.chat_action_select_delete))
        }
        if (g.isActive) {
            OutlinedButton(onClick = { confirmLeave = true }, modifier = Modifier.fillMaxWidth()) {
                KumoLabel(stringResource(R.string.group_leave), color = MaterialTheme.colorScheme.error)
            }
        }
        OutlinedButton(onClick = { onAction(ChatAction.DELETE, c) }, modifier = Modifier.fillMaxWidth()) {
            KumoLabel(stringResource(R.string.group_action_delete), color = MaterialTheme.colorScheme.error)
        }
    }

    // ------------------------------------------------ Dialoghi
    memberMenu?.let { m ->
        AlertDialog(
            onDismissRequest = { memberMenu = null },
            title = { Text(m.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!m.isContact) Text(stringResource(R.string.group_member_not_contact), style = MaterialTheme.typography.bodySmall)
                    // Non ci siamo mai scambiati le chiavi di persona: le abbiamo già dal gruppo, basta che
                    // entrambi siamo d'accordo.
                    if (!m.isContact && m.contactId != null && !m.blocked && g.isActive) {
                        if (m.contactRequested) {
                            Text(stringResource(R.string.peer_request_sent, m.name), style = MaterialTheme.typography.bodySmall, color = Accent)
                        } else {
                            TextButton(onClick = {
                                viewModel.requestContact(m)
                                memberMenu = null
                                Toast.makeText(context, context.getString(R.string.peer_request_sent, m.name), Toast.LENGTH_LONG).show()
                            }) { Text(stringResource(R.string.peer_request_button).noEmoji()) }
                        }
                    }
                    if (g.iAmAdmin && !m.admin) {
                        TextButton(onClick = { viewModel.makeAdmin(m); memberMenu = null }) { Text(stringResource(R.string.group_make_admin).noEmoji()) }
                    }
                    if (g.iAmAdmin) {
                        TextButton(onClick = { viewModel.remove(m); memberMenu = null }) {
                            Text(stringResource(R.string.group_remove_member), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    // Chi non è un mio contatto si può bloccare: i suoi messaggi nel gruppo non arrivano più.
                    if (!m.isContact && m.contactId != null) {
                        TextButton(onClick = {
                            if (m.blocked) actions.unblock(m.contactId) else actions.block(m.contactId, AfterBlock.KEEP)
                            memberMenu = null
                        }) {
                            Text(stringResource(if (m.blocked) R.string.chat_action_unblock else R.string.chat_action_block))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { memberMenu = null }) { Text(stringResource(R.string.action_close)) } },
        )
    }

    if (adding) {
        AddMembersDialog(
            loadCandidates = {
                val inGroup = g.members.mapNotNull { it.contactId }.toSet() + g.pending.map { it.id }
                viewModel.candidates().filter { it.id !in inGroup }
            },
            max = g.freeSlots,
            onDismiss = { adding = false },
            onInvite = { ids -> adding = false; viewModel.invite(ids) },
        )
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.group_leave_title, c.name)) },
            text = {
                Text(
                    stringResource(
                        if (g.iAmAdmin && g.members.count { it.admin } == 1 && g.members.size > 1) R.string.group_leave_text_last_admin
                        else R.string.group_leave_text
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.leave(); confirmLeave = false }) {
                    Text(stringResource(R.string.group_leave).noEmoji(), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    renaming?.let { current ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.group_rename)) },
            text = { OutlinedTextField(value = current, onValueChange = { renaming = it.take(40) }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = { viewModel.rename(current.trim()); renaming = null }, enabled = current.isNotBlank()) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (avatarMenu) {
        AvatarOptionsDialog(
            hasAvatar = c.avatarKey != null,
            note = stringResource(R.string.group_photo_note),
            title = stringResource(R.string.group_photo_title),
            onCamera = {
                avatarMenu = false
                if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) launchCamera() else cameraPermission.launch(android.Manifest.permission.CAMERA)
            },
            onFromKumo = { avatarMenu = false; kumoPicker = true },
            onFromPhone = {
                avatarMenu = false
                pickFromPhone.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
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
        com.example.tuio.ui.contacts.AvatarCropDialog(
            source = source,
            onCrop = { bmp -> cropSource = null; viewModel.setAvatar(bmp) { avatarError() } },
            onDismiss = { cropSource = null },
        )
    }
}

@Composable
private fun MemberRow(m: GroupMember, clickable: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = clickable, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(m.name, 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (m.isMe) stringResource(R.string.group_you) else m.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (m.isMe) FontWeight.Medium else FontWeight.Normal,
            )
            when {
                m.blocked -> Text(stringResource(R.string.home_blocked_preview), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                !m.isMe && m.contactRequested -> Text(stringResource(R.string.peer_request_pending), style = MaterialTheme.typography.bodySmall, color = Accent)
                !m.isMe && !m.isContact -> Text(stringResource(R.string.group_member_stranger), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        }
        if (m.admin) {
            Surface(color = Accent.copy(alpha = 0.18f), shape = RoundedCornerShape(6.dp)) {
                Text(
                    stringResource(R.string.group_admin),
                    color = Accent,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun AddMembersDialog(
    loadCandidates: suspend () -> List<Contact>,
    max: Int,
    onDismiss: () -> Unit,
    onInvite: (List<Long>) -> Unit,
) {
    val candidates by produceState<List<Contact>?>(null) { value = loadCandidates() }
    val selected = remember { mutableStateListOf<Long>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.group_add_members)) },
        text = {
            val list = candidates
            when {
                list == null -> Unit
                list.isEmpty() -> Text(stringResource(R.string.group_no_candidates), style = MaterialTheme.typography.bodyMedium)
                else -> ContactChecklist(list, selected, max, Modifier.heightIn(max = 420.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = { onInvite(selected.toList()) }, enabled = selected.isNotEmpty()) {
                Text(stringResource(R.string.group_invite_button, selected.size))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
