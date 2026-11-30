package com.example.tuio.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import com.example.tuio.crypto.SafetyCode
import com.example.tuio.ui.components.label
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.WallSlot
import com.example.tuio.ui.components.InfoBox
import com.example.tuio.ui.components.ScrollScreen
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.theme.TextSecondary
import com.example.tuio.security.AppLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenBlocked: () -> Unit,
    onOpenArchived: () -> Unit,
) {
    val context = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val activity = context as FragmentActivity
    val container = appContainer()
    val scope = rememberCoroutineScope()
    val lockEnabled by container.appLock.enabled.collectAsStateWithLifecycle()
    val readReceipts by container.readReceipts.collectAsStateWithLifecycle()
    val autoImages by container.autoDownloadImages.collectAsStateWithLifecycle()
    val autoVideos by container.autoDownloadVideos.collectAsStateWithLifecycle()
    val warnLinks by container.warnLinks.collectAsStateWithLifecycle()
    val warnOpen by container.warnOpenExternal.collectAsStateWithLifecycle()
    val groupHub by container.groupHub.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf("") }
    var fingerprints by remember { mutableStateOf<List<Pair<ConnectionMode, String>>>(emptyList()) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.Default) {
            name = container.identity.displayName
            fingerprints = listOf(
                ConnectionMode.FAST to SafetyCode.fingerprint(container.identity.identity(ConnectionMode.FAST).publicKey),
                ConnectionMode.HIDDEN to SafetyCode.fingerprint(container.identity.identity(ConnectionMode.HIDDEN).publicKey),
            )
        }
    }

    // Pagina principale: un elenco ordinato di sezioni; ogni sezione apre la sua pagina.
    var section by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // Licenze open source: si entra da Note legali; [openLicense] = componente di cui leggo la licenza.
    var openLicense by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // Indietro torna di un livello: testo licenza → elenco licenze → Note legali → Impostazioni.
    val goBack: () -> Unit = {
        when {
            openLicense != null -> openLicense = null
            section == SEC_LICENSES -> section = SEC_LEGAL
            else -> section = null
        }
    }
    androidx.activity.compose.BackHandler(enabled = section != null, onBack = goBack)
    if (section == null) {
        SettingsHome(name = name, onOpen = { s -> if (s == SEC_GUIDE) onOpenGuide() else section = s }, onBack = onBack)
        return
    }
    val sectionTitle = when (section) {
        SEC_PROFILE -> R.string.settings_sec_profile
        SEC_PRIVACY -> R.string.settings_sec_privacy
        SEC_CHATS -> R.string.settings_sec_chats
        SEC_DATA -> R.string.settings_sec_data
        SEC_GROUPS -> R.string.settings_sec_groups
        SEC_BATTERY -> R.string.settings_sec_battery
        SEC_BACKUP -> R.string.settings_sec_backup
        SEC_LEGAL -> R.string.settings_sec_legal
        SEC_REPORT -> R.string.settings_sec_report
        SEC_LICENSES -> R.string.settings_licenses
        else -> R.string.settings_sec_language
    }
    val licenseShown = if (section == SEC_LICENSES) ossComponent(openLicense) else null
    ScrollScreen(licenseShown?.name ?: stringResource(sectionTitle), goBack) {
        when (section) {
            // ------------------------------------------------ Profilo: nome e identità
            SEC_PROFILE -> {
                MyPhotoSection(name)
                SettingsDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SettingsIconBox(SettingsIcons.Person)
                    OutlinedTextField(
                        value = name, onValueChange = { name = it.take(40) }, singleLine = true,
                        label = { Text(stringResource(R.string.settings_your_name)) },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = name.isNotBlank(),
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.Default) { container.identity.displayName = name.trim() }
                                Toast.makeText(context, R.string.settings_name_updated, Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) { Text(stringResource(R.string.action_save)) }
                }
                Text(
                    stringResource(R.string.settings_name_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(start = 48.dp),
                )
                SettingsDivider()
                var showIdentities by remember { mutableStateOf(false) }
                SettingsActionRow(
                    SettingsIcons.Key, stringResource(R.string.settings_identities_title),
                    stringResource(R.string.settings_identities_show).noEmoji(),
                    onClick = { showIdentities = true },
                )
                if (showIdentities) {
                    AlertDialog(
                        onDismissRequest = { showIdentities = false },
                        title = { Text(stringResource(R.string.settings_identities_title)) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                fingerprints.forEach { (mode, fp) ->
                                    Column {
                                        Text(mode.label(), fontWeight = FontWeight.Bold)
                                        Text(fp, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                InfoBox(stringResource(R.string.settings_identities_info))
                            }
                        },
                        confirmButton = { TextButton(onClick = { showIdentities = false }) { Text(stringResource(R.string.action_close)) } },
                    )
                }
                // SOLO DEBUG: chat di fantasia per gli screenshot di Google Play (non esiste nella release).
                if (com.example.tuio.BuildConfig.DEBUG) {
                    TextButton(onClick = {
                        val italian = res.configuration.locales[0].language == "it"
                        scope.launch {
                            container.repository.seedDemoData(italian)
                            Toast.makeText(context, "Demo OK", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("Load demo data (debug only)") }
                }
            }

            // ------------------------------------------------ Privacy e sicurezza
            SEC_PRIVACY -> {
                SettingSwitchRow(
                    SettingsIcons.Lock, stringResource(R.string.settings_lock_title).noEmoji(),
                    stringResource(R.string.settings_lock_body), checked = lockEnabled == true,
                ) { enable ->
                    if (!AppLock.isAvailable(activity)) {
                        Toast.makeText(context, R.string.settings_lock_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        // Anche per cambiare l'impostazione serve autenticarsi.
                        val title = res.getString(if (enable) R.string.settings_lock_enable else R.string.settings_lock_disable)
                        container.appLock.authenticate(activity, title) {
                            scope.launch { container.settings.setAppLock(enable) }
                        }
                    }
                }
                SettingSwitchRow(
                    SettingsIcons.Ticks, stringResource(R.string.settings_receipts_title).noEmoji(),
                    stringResource(R.string.settings_receipts_body), checked = readReceipts,
                ) { v -> scope.launch { container.settings.setReadReceipts(v) } }

                // Avvisi di sicurezza (riattivabili dopo "Non mostrare più").
                SettingsGroupLabel(stringResource(R.string.settings_warnings_title).noEmoji(), stringResource(R.string.settings_warnings_body))
                SettingSwitchRow(SettingsIcons.Link, stringResource(R.string.settings_warn_links), null, checked = warnLinks) { v ->
                    scope.launch { container.settings.setWarnLinks(v) }
                }
                SettingSwitchRow(SettingsIcons.External, stringResource(R.string.settings_warn_open), null, checked = warnOpen) { v ->
                    scope.launch { container.settings.setWarnOpenExternal(v) }
                }
                SettingsDivider()
                // Bridge Tor: spenti di default, per le reti dove Tor è bloccato.
                BridgesRow()
                SettingsDivider()

                val blockedFlow = remember { container.repository.observeBlocked() }
                val blockedCount = blockedFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value.size
                SettingsActionRow(SettingsIcons.Block, stringResource(R.string.settings_blocked, blockedCount).noEmoji(), null, onOpenBlocked)

                // Inviti non ancora usati: chi ne possiede uno può ancora aggiungerti (una volta).
                val invitesFlow = remember { container.repository.observePendingInvites() }
                val pendingInvites = invitesFlow.collectAsStateWithLifecycle(initialValue = 0).value
                SettingsActionRow(
                    SettingsIcons.Ticket, stringResource(R.string.settings_invites, pendingInvites).noEmoji(),
                    stringResource(R.string.settings_invites_info), onClick = null,
                    trailing = {
                        TextButton(
                            enabled = pendingInvites > 0,
                            onClick = {
                                scope.launch { container.repository.revokePendingInvites() }
                                Toast.makeText(context, R.string.settings_invites_revoked, Toast.LENGTH_SHORT).show()
                            },
                        ) { Text(stringResource(R.string.settings_invites_revoke)) }
                    },
                )
            }

            // ------------------------------------------------ Chat: sfondi e archivio
            SEC_CHATS -> {
                // Sfondo di tutte le chat (ogni chat può averne uno suo dal menu ⋮) e dell'elenco chat.
                var wallPicker by remember { mutableStateOf<WallSlot?>(null) }
                val currentWall by container.settings.wallpaper.collectAsStateWithLifecycle(initialValue = "")
                val homeWall by container.settings.homeWallpaper.collectAsStateWithLifecycle(initialValue = "")
                SettingsActionRow(SettingsIcons.Image, stringResource(R.string.settings_wallpaper).noEmoji(), null, onClick = { wallPicker = WallSlot.AllChats })
                SettingsActionRow(SettingsIcons.Phone, stringResource(R.string.settings_home_wallpaper).noEmoji(), null, onClick = { wallPicker = WallSlot.Home })
                wallPicker?.let { slot ->
                    com.example.tuio.ui.chat.WallpaperPicker(slot, current = if (slot == WallSlot.Home) homeWall else currentWall, onDismiss = { wallPicker = null })
                }
                SettingsDivider()
                val archivedFlow = remember { container.repository.observeChats(archived = true) }
                val archivedCount = archivedFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value.size
                SettingsActionRow(SettingsIcons.Archive, stringResource(R.string.settings_archived, archivedCount).noEmoji(), null, onOpenArchived)
                // Android 14+: senza questo permesso, a telefono bloccato le chiamate arrivano solo
                // come notifica. La riga compare solo se manca; si ricontrolla tornando qui.
                var fullScreenOk by remember { mutableStateOf(container.notifier.canUseFullScreenCalls()) }
                androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                    fullScreenOk = container.notifier.canUseFullScreenCalls()
                    onPauseOrDispose { }
                }
                if (!fullScreenOk) {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    SettingsDivider()
                    SettingsActionRow(
                        SettingsIcons.Phone, stringResource(R.string.calls_fullscreen_title),
                        stringResource(R.string.calls_fullscreen_text),
                        onClick = { runCatching { ctx.startActivity(container.notifier.fullScreenCallsSettingsIntent()) } },
                    )
                }
            }

            // ------------------------------------------------ Spazio e dati
            SEC_DATA -> {
                SettingsActionRow(SettingsIcons.Storage, stringResource(R.string.settings_storage).noEmoji(), null, onOpenStorage)
                SettingsGroupLabel(stringResource(R.string.settings_autodl_title).noEmoji(), stringResource(R.string.settings_autodl_body))
                SettingSwitchRow(SettingsIcons.Image, stringResource(R.string.settings_autodl_images).noEmoji(), null, checked = autoImages) { v ->
                    scope.launch { container.settings.setAutoDownloadImages(v) }
                }
                SettingSwitchRow(SettingsIcons.Video, stringResource(R.string.settings_autodl_videos).noEmoji(), null, checked = autoVideos) { v ->
                    scope.launch { container.settings.setAutoDownloadVideos(v) }
                }
                // Qualità di invio: spento = foto e video ridotti (veloci via Tor), acceso = originali.
                val sendHd by container.sendHd.collectAsStateWithLifecycle()
                SettingsGroupLabel(stringResource(R.string.send_quality_title).noEmoji(), stringResource(R.string.send_quality_text))
                SettingSwitchRow(
                    SettingsIcons.Image, stringResource(R.string.send_quality_hd).noEmoji(),
                    stringResource(R.string.send_quality_normal).noEmoji().takeIf { !sendHd }, checked = sendHd,
                ) { v -> scope.launch { container.settings.setSendHd(v) } }
            }

            // ------------------------------------------------ Nodo per i gruppi
            SEC_GROUPS -> {
                SettingSwitchRow(
                    SettingsIcons.Groups, stringResource(R.string.settings_group_hub_title).noEmoji(),
                    stringResource(R.string.settings_group_hub_text), checked = groupHub,
                ) { v -> scope.launch { container.settings.setGroupHub(v) } }
            }

            // ------------------------------------------------ Batteria
            SEC_BATTERY -> {
                // Testo dei messaggi nelle notifiche: scelta dell'utente, spenta di default.
                val preview by container.notificationPreview.collectAsStateWithLifecycle()
                SettingSwitchRow(
                    SettingsIcons.Bell, stringResource(R.string.settings_notif_preview_title),
                    stringResource(R.string.settings_notif_preview_body), checked = preview,
                ) { v ->
                    scope.launch { container.settings.setNotificationPreview(v) }
                    // Le notifiche già presenti non mostrano subito il testo (né lo tengono
                    // spegnendo): si aggiornano al prossimo messaggio.
                }
                SettingsDivider()
                // Tutto ciò che può impedire la ricezione a schermo spento, con il pulsante che apre
                // l'impostazione giusta (anche il risparmio energetico del produttore del telefono).
                BackgroundChecklist(rememberBackgroundStatus())
            }

            // ------------------------------------------------ Backup cifrato
            SEC_BACKUP -> BackupSection()

            // ------------------------------------------------ Registro errori (cifrato, senza dati personali)
            SEC_REPORT -> ReportSection()

            // ------------------------------------------------ Note legali e condizioni d'uso
            SEC_LEGAL -> {
                Text(
                    stringResource(R.string.legal_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                SettingsDivider()
                SettingsActionRow(
                    SettingsIcons.Legal, stringResource(R.string.settings_licenses),
                    stringResource(R.string.settings_licenses_sub),
                    onClick = { openLicense = null; section = SEC_LICENSES },
                )
            }

            // ------------------------------------------------ Licenze open source (Kumo e librerie)
            SEC_LICENSES -> if (licenseShown != null) LicenseText(licenseShown)
                else LicensesList(onOpen = { openLicense = it.id })

            // ------------------------------------------------ Lingua
            else -> LanguageList()
        }
    }
}

private const val SEC_PROFILE = "profile"
private const val SEC_PRIVACY = "privacy"
private const val SEC_CHATS = "chats"
private const val SEC_DATA = "data"
private const val SEC_GROUPS = "groups"
private const val SEC_BATTERY = "battery"
private const val SEC_BACKUP = "backup"
private const val SEC_LANGUAGE = "language"
private const val SEC_GUIDE = "guide"
private const val SEC_LEGAL = "legal"
private const val SEC_REPORT = "report"
private const val SEC_LICENSES = "licenses"

/** Toglie l'emoji iniziale dai testi (es. "🔒 Blocco app" → "Blocco app"): qui l'icona c'è già. */
internal fun String.noEmoji(): String {
    val t = trimStart()
    return if (t.isNotEmpty() && !t[0].isLetterOrDigit()) t.substringAfter(' ', t).trim() else t
}

/**
 * Pagina principale delle Impostazioni: in alto il profilo, poi le sezioni (icona sobria a tratto,
 * titolo e cosa contiene), come negli elenchi delle impostazioni di Android.
 */
@Composable
private fun SettingsHome(name: String, onOpen: (String) -> Unit, onBack: () -> Unit) {
    ScrollScreen(stringResource(R.string.settings_title), onBack) {
        // Profilo: nome e identità.
        Row(
            Modifier
                .fillMaxWidth()
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                .clickable { onOpen(SEC_PROFILE) }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MyAvatar(name, 56.dp)
            Spacer(Modifier.size(14.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.settings_sec_profile_sub), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
        }
        SettingsDivider()
        SettingsRow(SettingsIcons.Shield, R.string.settings_sec_privacy, R.string.settings_sec_privacy_sub) { onOpen(SEC_PRIVACY) }
        SettingsRow(SettingsIcons.Chats, R.string.settings_sec_chats, R.string.settings_sec_chats_sub) { onOpen(SEC_CHATS) }
        SettingsRow(SettingsIcons.Storage, R.string.settings_sec_data, R.string.settings_sec_data_sub) { onOpen(SEC_DATA) }
        SettingsRow(SettingsIcons.Groups, R.string.settings_sec_groups, R.string.settings_sec_groups_sub) { onOpen(SEC_GROUPS) }
        SettingsRow(SettingsIcons.Battery, R.string.settings_sec_battery, R.string.settings_sec_battery_sub) { onOpen(SEC_BATTERY) }
        SettingsRow(SettingsIcons.Backup, R.string.settings_sec_backup, R.string.settings_sec_backup_sub) { onOpen(SEC_BACKUP) }
        SettingsRow(SettingsIcons.Language, R.string.settings_sec_language, R.string.settings_sec_language_sub) { onOpen(SEC_LANGUAGE) }
        SettingsRow(SettingsIcons.Guide, R.string.settings_sec_guide, R.string.settings_sec_guide_sub) { onOpen(SEC_GUIDE) }
        SettingsRow(SettingsIcons.Report, R.string.settings_sec_report, R.string.settings_sec_report_sub) { onOpen(SEC_REPORT) }
        SettingsRow(SettingsIcons.Legal, R.string.settings_sec_legal, R.string.settings_sec_legal_sub) { onOpen(SEC_LEGAL) }
        Text(
            stringResource(R.string.settings_footer, org.torproject.jni.TorService.VERSION_NAME),
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/** La mia foto profilo (o l'iniziale del nome se non c'è); si aggiorna appena la cambio. */
@Composable
private fun MyAvatar(name: String, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    val repo = appContainer().repository
    val revision by repo.myProfileRevision.collectAsStateWithLifecycle()
    val photo by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, revision) {
        value = withContext(Dispatchers.IO) { repo.myPhotoBitmap() }?.asImageBitmap()
    }
    val p = photo
    if (p == null) {
        com.example.tuio.ui.components.Avatar(name.ifBlank { "?" }, size, modifier)
    } else {
        androidx.compose.foundation.Image(
            p, contentDescription = null,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape),
        )
    }
}

/**
 * Foto profilo (facoltativa): la scelgo dalla fotocamera, dal telefono o da Kumo, la ritaglio nel
 * cerchio e decido se condividerla con i miei contatti. Gli altri non possono cambiarla: la loro
 * foto la scelgono loro.
 */
@Composable
private fun MyPhotoSection(name: String) {
    val container = appContainer()
    val repo = container.repository
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by repo.myProfileRevision.collectAsStateWithLifecycle()
    val hasPhoto by androidx.compose.runtime.produceState(false, revision) {
        value = withContext(Dispatchers.IO) { repo.myPhotoBitmap() != null }
    }
    val share = remember(revision) { repo.shareMyPhoto }
    var menu by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var kumoPicker by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var cropSource by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    val photoError = { Toast.makeText(context, R.string.avatar_error, Toast.LENGTH_LONG).show() }
    val pickFromPhone = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let { scope.launch { repo.loadAvatarSourceFromUri(it)?.let { b -> cropSource = b } ?: photoError() } }
    }
    // Fotocamera: l'app fotocamera scrive in un file temporaneo di Kumo, cancellato subito dopo.
    var cameraFile by androidx.compose.runtime.saveable.rememberSaveable(stateSaver = com.example.tuio.ui.chat.CaptureSaver) {
        mutableStateOf<Pair<java.io.File, android.net.Uri>?>(null)
    }
    val takePhoto = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.TakePicture()
    ) { ok ->
        val f = cameraFile ?: return@rememberLauncherForActivityResult
        cameraFile = null
        scope.launch {
            val src = if (ok && f.first.length() > 0) repo.loadAvatarSourceFromUri(f.second) else null
            withContext(Dispatchers.IO) { f.first.delete() }
            if (src != null) cropSource = src else if (ok) photoError()
        }
    }
    val launchCamera: () -> Unit = {
        val f = container.attachments.newCameraFile(false)
        cameraFile = f
        try {
            takePhoto.launch(f.second)
        } catch (_: android.content.ActivityNotFoundException) {
            cameraFile = null
            f.first.delete()
            Toast.makeText(context, R.string.chat_error_no_camera_app, Toast.LENGTH_LONG).show()
        }
    }
    val cameraPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchCamera() else Toast.makeText(context, R.string.chat_error_camera_permission, Toast.LENGTH_LONG).show()
    }

    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        androidx.compose.foundation.layout.Box {
            MyAvatar(name, 104.dp, Modifier.clickable { menu = true })
            com.example.tuio.ui.components.CameraBadge(
                stringResource(R.string.profile_photo_title),
                onClick = { menu = true },
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
        Text(
            stringResource(R.string.profile_photo_note),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    SettingSwitchRow(
        SettingsIcons.Image, stringResource(R.string.profile_photo_share),
        stringResource(if (share) R.string.profile_photo_share_on else R.string.profile_photo_share_off),
        checked = share,
    ) { v -> scope.launch { repo.setShareMyPhoto(v) } }

    if (menu) {
        com.example.tuio.ui.contacts.AvatarOptionsDialog(
            hasAvatar = hasPhoto,
            title = stringResource(R.string.profile_photo_title),
            note = stringResource(R.string.profile_photo_note),
            onCamera = {
                menu = false
                if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) launchCamera() else cameraPermission.launch(android.Manifest.permission.CAMERA)
            },
            onFromKumo = { menu = false; kumoPicker = true },
            onFromPhone = {
                menu = false
                pickFromPhone.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
            },
            onRemove = { menu = false; scope.launch { repo.removeMyPhoto() } },
            onDismiss = { menu = false },
        )
    }
    if (kumoPicker) {
        com.example.tuio.ui.contacts.KumoImagePickerDialog(
            loadImages = { repo.allImages() },
            onPick = { m ->
                kumoPicker = false
                scope.launch { repo.loadAvatarSourceFromMessage(m.id)?.let { b -> cropSource = b } ?: photoError() }
            },
            onDismiss = { kumoPicker = false },
        )
    }
    cropSource?.let { source ->
        com.example.tuio.ui.contacts.AvatarCropDialog(
            source = source,
            onCrop = { bmp -> cropSource = null; scope.launch { if (!repo.setMyPhoto(bmp)) photoError() } },
            onDismiss = { cropSource = null },
        )
    }
}

/** Una voce dell'elenco principale: icona grigia a sinistra, titolo e sottotitolo. */
@Composable
private fun SettingsRow(icon: ImageVector, title: Int, subtitle: Int, onClick: () -> Unit) =
    SettingsActionRow(icon, stringResource(title), stringResource(subtitle), onClick)

@Composable
private fun SettingsIconBox(icon: ImageVector) {
    Icon(icon, contentDescription = null, tint = TextSecondary, modifier = Modifier.padding(end = 22.dp).size(26.dp))
}

/** Voce delle pagine interne: icona, titolo, sottotitolo e (facoltativo) qualcosa a destra. */
@Composable
internal fun SettingsActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsIconBox(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
        trailing?.invoke()
    }
}

/** Voce con interruttore: si tocca tutta la riga o lo switch. */
@Composable
private fun SettingSwitchRow(icon: ImageVector, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsActionRow(icon, title, subtitle, onClick = { onChange(!checked) }, trailing = {
        Spacer(Modifier.size(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    })
}

/** Piccola intestazione di un gruppo di voci, con spiegazione facoltativa. */
@Composable
private fun SettingsGroupLabel(title: String, body: String? = null) {
    Column(Modifier.padding(top = 14.dp, start = 4.dp, end = 4.dp, bottom = 2.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        if (body != null) Text(body, style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = TextSecondary.copy(alpha = 0.15f))
}

/** Schermata mostrata quando l'app è bloccata. */
@Composable
fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            androidx.compose.material3.Icon(
                com.example.tuio.ui.components.KumoIcons.Lock, contentDescription = null,
                tint = com.example.tuio.ui.theme.Accent, modifier = Modifier.size(72.dp),
            )
            Spacer(Modifier.size(16.dp))
            Text(stringResource(R.string.lock_title), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.size(8.dp))
            Text(
                stringResource(R.string.lock_text),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(24.dp))
            Button(onClick = onUnlock) { Text(stringResource(R.string.lock_unlock)) }
        }
    }
}
