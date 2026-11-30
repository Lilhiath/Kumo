package com.example.tuio.ui.contacts

import com.example.tuio.ui.settings.noEmoji

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import android.provider.ContactsContract
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.crypto.SafetyCode
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.VerificationMethod
import com.example.tuio.invite.Invite
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ModeSelector
import com.example.tuio.ui.components.QrCode
import com.example.tuio.ui.components.SafetyCodeView
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.label
import kotlin.time.Duration.Companion.milliseconds
import androidx.lifecycle.compose.LifecycleResumeEffect

// ============================================================================ Method choice

@Composable
fun AddContactScreen(
    viewModel: InviteViewModel,
    onBack: () -> Unit,
    onShowMyQr: (ConnectionMode) -> Unit,
    onShareInvite: (ConnectionMode) -> Unit,
    onInviteFound: (Invite, VerificationMethod) -> Unit,
) {
    val context = LocalContext.current
    var mode by rememberSaveable { mutableStateOf(ConnectionMode.FAST) }
    var pasteDialog by rememberSaveable { mutableStateOf(false) }
    var pasted by rememberSaveable { mutableStateOf("") }
    val scan = rememberQrScanner(viewModel::isOwn) { onInviteFound(it, VerificationMethod.QR_IN_PERSON) }

    // Invite received via SMS/another app: read from the clipboard (the user copied the message).
    // If there is no valid invite in the clipboard, the field to paste it manually opens.
    val pasteFromClipboard: () -> Unit = {
        val clip = context.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        val invite = Invite.parse(text)
        when {
            invite == null -> { pasted = ""; pasteDialog = true }
            viewModel.isOwn(invite) -> Toast.makeText(context, R.string.add_paste_own, Toast.LENGTH_LONG).show()
            else -> onInviteFound(invite, VerificationMethod.NONE)
        }
    }

    if (pasteDialog) {
        AlertDialog(
            onDismissRequest = { pasteDialog = false },
            title = { Text(stringResource(R.string.add_paste_title)) },
            text = {
                OutlinedTextField(
                    value = pasted,
                    onValueChange = { pasted = it },
                    placeholder = { Text(stringResource(R.string.add_paste_hint)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = pasted.isNotBlank(), onClick = {
                    val invite = Invite.parse(pasted)
                    when {
                        invite == null -> Toast.makeText(context, R.string.add_paste_invalid, Toast.LENGTH_LONG).show()
                        viewModel.isOwn(invite) -> Toast.makeText(context, R.string.add_paste_own, Toast.LENGTH_LONG).show()
                        else -> { pasteDialog = false; pasted = ""; onInviteFound(invite, VerificationMethod.NONE) }
                    }
                }) { Text(stringResource(R.string.add_paste_add)) }
            },
            dismissButton = { TextButton(onClick = { pasteDialog = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    val colors = MaterialTheme.colorScheme
    // Step 1: choose the mode (two large buttons). Step 2: how to exchange keys.
    var modeChosen by rememberSaveable { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = modeChosen) { modeChosen = false }

    if (!modeChosen) {
        ScrollScreen(stringResource(R.string.add_title), onBack) {
            SectionHeader(stringResource(R.string.add_step1))
            ModeBigButton(
                title = stringResource(R.string.mode_fast_option_title).substringAfter(' '),
                body = stringResource(R.string.mode_fast_option_body),
                color = FastGreen,
                icon = com.example.tuio.ui.components.KumoIcons.BoltWhite,
            ) { mode = ConnectionMode.FAST; modeChosen = true }
            ModeBigButton(
                title = stringResource(R.string.mode_hidden_option_title).substringAfter(' '),
                body = stringResource(R.string.mode_hidden_option_body),
                color = HiddenRed,
                icon = com.example.tuio.ui.components.KumoIcons.OnionWhite,
            ) { mode = ConnectionMode.HIDDEN; modeChosen = true }
            Text(stringResource(R.string.add_mode_note), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)

            // Invite received: does not depend on the mode (its creator decides it).
            HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 4.dp), color = colors.outlineVariant)
            MethodCard(
                title = stringResource(R.string.add_received_title),
                badge = null,
                body = stringResource(R.string.add_received_info),
                accent = colors.secondary,
            ) {
                FilledTonalButton(onClick = pasteFromClipboard, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.add_paste_button).noEmoji())
                }
            }
        }
        return
    }

    ScrollScreen(stringResource(R.string.add_title), { modeChosen = false }) {
        // Chosen mode, with the option to change it.
        val fast = mode == ConnectionMode.FAST
        Surface(color = (if (fast) FastGreen else HiddenRed).copy(alpha = 0.18f), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(34.dp).clip(RoundedCornerShape(17.dp)).background(if (fast) FastGreen else HiddenRed), contentAlignment = Alignment.Center) {
                    com.example.tuio.ui.components.KumoIcon(if (fast) com.example.tuio.ui.components.KumoIcons.BoltWhite else com.example.tuio.ui.components.KumoIcons.OnionWhite, null, 20.dp)
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(if (fast) R.string.mode_fast_option_title else R.string.mode_hidden_option_title).substringAfter(' '),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { modeChosen = false }) { Text(stringResource(R.string.add_change_mode)) }
            }
        }

        // --- Key exchange
        SectionHeader(stringResource(R.string.add_step2), Modifier.padding(top = 12.dp))

        MethodCard(
            title = stringResource(R.string.add_qr_title),
            badge = stringResource(R.string.add_qr_badge),
            body = stringResource(R.string.add_qr_body),
            accent = colors.primary,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { onShowMyQr(mode) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.add_qr_show), textAlign = TextAlign.Center) }
                Button(
                    onClick = scan,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.tertiary, contentColor = colors.onTertiary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.add_qr_scan), textAlign = TextAlign.Center) }
            }
        }

        MethodCard(
            title = stringResource(R.string.add_remote_title),
            badge = stringResource(R.string.add_remote_badge),
            body = stringResource(R.string.add_remote_body),
            accent = colors.tertiary,
        ) {
            Button(
                onClick = { onShareInvite(mode) },
                colors = ButtonDefaults.buttonColors(containerColor = colors.tertiary, contentColor = colors.onTertiary),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.add_remote_send)) }
        }

    }
}

/** Colors of the two modes: green Fast, red Invisible (muted tones). */
private val FastGreen = Color(0xFF2E7D5B)
private val HiddenRed = Color(0xFF9E3B3B)

/** Large button to choose the mode: icon, name and explanation. */
@Composable
private fun ModeBigButton(title: String, body: String, color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Surface(
        color = color,
        contentColor = Color.White,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(26.dp)).background(Color.White.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                com.example.tuio.ui.components.KumoIcon(icon, null, 30.dp)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.88f))
            }
        }
    }
}

/** Section title with a colored bar on the left. */
@Composable
private fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(width = 4.dp, height = 22.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
        )
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

/** Connection method: top band tinted with [accent], then text and actions. */
@Composable
private fun MethodCard(
    title: String,
    badge: String?,
    body: String,
    accent: Color,
    actions: @Composable () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(accent.copy(alpha = 0.12f))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            badge?.let {
                Surface(shape = RoundedCornerShape(50), color = accent, contentColor = contentColorFor(accent)) {
                    Text(it, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
        }
        HorizontalDivider(color = accent.copy(alpha = 0.35f))
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(body, style = MaterialTheme.typography.bodyMedium)
            actions()
        }
    }
}

// ============================================================================ My QR (in person)

@Composable
fun MyQrScreen(
    mode: ConnectionMode,
    viewModel: InviteViewModel,
    onBack: () -> Unit,
    onInviteScanned: (Invite) -> Unit,
) {
    LaunchedEffect(mode) { viewModel.prepareInvite(mode, inPerson = true) }
    val invite by viewModel.myInvite.collectAsStateWithLifecycle()
    val scan = rememberQrScanner(viewModel::isOwn, onInviteScanned)

    ScrollScreen(stringResource(R.string.myqr_title, mode.label()), onBack) {
        Text(stringResource(R.string.myqr_intro), textAlign = TextAlign.Center)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            val current = invite
            if (current == null || current.mode != mode) CircularProgressIndicator(Modifier.padding(64.dp))
            else {
                QrCode(current.toText())
                Text(
                    stringResource(R.string.myqr_fingerprint, SafetyCode.fingerprint(current.publicKey)),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        Button(onClick = scan, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.myqr_scan).noEmoji()) }
        InfoBox(stringResource(R.string.myqr_note))
    }
}

// ============================================================================ Invito a distanza

@Composable
fun ShareInviteScreen(mode: ConnectionMode, viewModel: InviteViewModel, onBack: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    LaunchedEffect(mode) { viewModel.prepareInvite(mode, inPerson = false) }
    val invite by viewModel.myInvite.collectAsStateWithLifecycle()
    var phone by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }

    // After sending (SMS app or another app) we come back here: instead of the form, "Invite sent"
    // appears with a button to go back to the chats, so nobody is left pressing Back not knowing
    // what to do.
    var launched by rememberSaveable { mutableStateOf(false) }
    var done by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (launched) {
            launched = false
            done = true
        }
        onPauseOrDispose { }
    }

    // System contact picker: no permission needed, Kumo receives only the chosen contact
    // (temporary access to that single number).
    val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    phone = c.getString(0).orEmpty().filter { it.isDigit() || it == '+' }
                    name = c.getString(1).orEmpty().take(40)
                }
            }
        }
    }

    if (done) {
        ScrollScreen(stringResource(R.string.share_title, mode.label()), onBack) {
            InviteSentPanel(
                name = name.trim(),
                onDone = onDone,
                onSendAgain = { done = false },
            )
        }
        return
    }

    ScrollScreen(stringResource(R.string.share_title, mode.label()), onBack) {
        InfoBox(stringResource(R.string.share_cost_warning), warning = true)

        // The screen's main button (filled, colored, tall): users did not notice the
        // outlined version.
        androidx.compose.material3.Button(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            onClick = {
                runCatching {
                    // A single contact: once selected, the picker closes and we return here.
                    // (ALLOW_MULTIPLE = false for pickers, such as some Samsung ones, that
                    // otherwise offer multiple selection.)
                    pickContact.launch(
                        Intent(Intent.ACTION_PICK)
                            .setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE)
                            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                    )
                }.onFailure { Toast.makeText(context, R.string.share_no_contacts, Toast.LENGTH_LONG).show() }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text(
                    stringResource(R.string.share_pick_contact).noEmoji(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                )
                Text(
                    stringResource(R.string.share_pick_contact_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        OutlinedTextField(
            value = phone,
            onValueChange = { v -> phone = v.filter { it.isDigit() || it == '+' || it == ' ' } },
            label = { Text(stringResource(R.string.share_number)) },
            supportingText = { Text(stringResource(R.string.share_number_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(40) },
            label = { Text(stringResource(R.string.share_name)) },
            supportingText = { Text(stringResource(R.string.share_name_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        val current = invite?.takeIf { it.mode == mode }

        // The name chosen here is saved on the invite right away (even if typed AFTER sending it):
        // when the contact accepts, they appear in your chat with this name, not their own.
        // Name if you don't choose one (until the other accepts; then theirs is used).
        val fallbackName = stringResource(R.string.invited_default_name)
        LaunchedEffect(current, name, phone) {
            if (current == null) return@LaunchedEffect
            kotlinx.coroutines.delay(400.milliseconds)
            viewModel.labelInvite(name.trim(), phone.replace(" ", ""), fallbackName)
        }

        Button(
            enabled = current != null,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                // A few words + ONE clickable https link (Kumo installed: the app opens; otherwise
                // the website page). Text WITHOUT emoji or letters outside the standard SMS
                // alphabet (GSM-7): this way it stays 2 SMS instead of 5.
                val body = resources.getString(R.string.share_message, current!!.toLink())
                val number = phone.replace(" ", "")
                // The chat appears in the list right away, with the chosen name, "pending".
                viewModel.inviteSent(name.trim(), number, fallbackName) {
                    val intent = Intent(Intent.ACTION_SENDTO, "smsto:$number".toUri()).putExtra("sms_body", body)
                    runCatching { context.startActivity(intent); launched = true }
                        .onFailure { Toast.makeText(context, R.string.share_no_sms_app, Toast.LENGTH_LONG).show() }
                }
            },
        ) { Text(stringResource(R.string.share_send_sms).noEmoji()) }

        OutlinedButton(
            enabled = current != null,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val text = resources.getString(R.string.share_message, current!!.toLink())
                viewModel.inviteSent(name.trim(), phone.replace(" ", ""), fallbackName) {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(send, resources.getString(R.string.share_chooser)))
                    launched = true
                }
            },
        ) { Text(stringResource(R.string.share_send_link).noEmoji()) }

        Text(stringResource(R.string.share_after_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        Text(stringResource(R.string.share_after_steps), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun MergeOption(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Box shown on return from the SMS / share app: what happens now and "Back to chats". */
@Composable
private fun InviteSentPanel(name: String, onDone: () -> Unit, onSendAgain: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        androidx.compose.material3.Icon(com.example.tuio.ui.components.KumoIcons.Check, contentDescription = null, tint = com.example.tuio.ui.theme.Accent, modifier = Modifier.size(64.dp))
        Text(
            stringResource(R.string.share_done_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(
            if (name.isNotBlank()) stringResource(R.string.share_done_text_named, name)
            else stringResource(R.string.share_done_text),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(stringResource(R.string.share_done_button))
        }
        TextButton(onClick = onSendAgain) { Text(stringResource(R.string.share_done_again)) }
    }
}

// ============================================================================ New contact confirmation

@Composable
fun ConfirmContactScreen(
    invite: Invite?,
    method: VerificationMethod,
    initialName: String,
    initialPhone: String,
    viewModel: InviteViewModel,
    onBack: () -> Unit,
    onSaved: (Long) -> Unit,
) {
    if (invite == null) {
        ScrollScreen(stringResource(R.string.confirm_invalid_title), onBack) {
            InfoBox(stringResource(R.string.confirm_invalid_text), warning = true)
        }
        return
    }
    var name by rememberSaveable { mutableStateOf(initialName) }
    var phone by rememberSaveable { mutableStateOf(initialPhone) }
    var mergeWith by rememberSaveable { mutableStateOf<Long?>(null) }
    val code = remember(invite) { viewModel.safetyCode(invite) }

    ScrollScreen(stringResource(R.string.confirm_title), onBack) {
        if (method == VerificationMethod.QR_IN_PERSON) {
            InfoBox(stringResource(R.string.confirm_qr_info))
        } else {
            InfoBox(stringResource(R.string.confirm_remote_warning), warning = true)
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(40) },
            label = { Text(stringResource(R.string.confirm_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = phone,
            onValueChange = { v -> phone = v.filter { it.isDigit() || it == '+' || it == ' ' } },
            label = { Text(stringResource(R.string.confirm_number)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // Crossed invites: if I had already invited this person, the two chats become one.
        val pending by androidx.compose.runtime.produceState<List<com.example.tuio.data.Contact>>(emptyList()) {
            value = viewModel.invitedContacts()
        }
        LaunchedEffect(pending) {
            // Automatic suggestion only if the name matches the one I had chosen.
            if (mergeWith == null) pending.singleOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.let { mergeWith = it.id }
        }
        if (pending.isNotEmpty()) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.merge_title), fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.merge_text), style = MaterialTheme.typography.bodySmall)
                    MergeOption(stringResource(R.string.merge_none), selected = mergeWith == null) { mergeWith = null }
                    pending.forEach { p ->
                        MergeOption(stringResource(R.string.merge_option, p.name), selected = mergeWith == p.id) {
                            mergeWith = p.id
                            if (name.isBlank()) name = p.name
                        }
                    }
                }
            }
        }

        Text(stringResource(R.string.confirm_mode, invite.mode.label()), style = MaterialTheme.typography.titleMedium)
        InfoBox(
            stringResource(if (invite.mode == ConnectionMode.HIDDEN) R.string.confirm_mode_hidden else R.string.confirm_mode_fast)
        )

        if (method != VerificationMethod.QR_IN_PERSON) {
            var showCode by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { showCode = true }) { Text(stringResource(R.string.code_view)) }
            if (showCode) {
                AlertDialog(
                    onDismissRequest = { showCode = false },
                    title = { Text(stringResource(R.string.code_title)) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SafetyCodeView(code)
                            Text(stringResource(R.string.confirm_code_note), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    confirmButton = { TextButton(onClick = { showCode = false }) { Text(stringResource(R.string.action_close)) } },
                )
            }
        }

        Button(
            onClick = {
                viewModel.save(invite, name.trim(), phone.trim().ifBlank { null }, method, mergeWith, onSaved)
            },
            enabled = name.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.home_add_contact)) }
    }
}
