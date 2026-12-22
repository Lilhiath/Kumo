package app.kumo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.DesktopIdentity
import app.kumo.desktop.account.ProfilePhoto
import app.kumo.desktop.link.PhoneLink
import app.kumo.desktop.call.MicAccess
import app.kumo.desktop.tor.BridgeMode
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.NativeTools
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

/** Where the privacy policy is published (the same page as the phone app's). */
const val PRIVACY_URL = "https://kumo-messenger.netlify.app/privacy.html"

/**
 * Settings of Kumo on this computer: the account's profile and privacy (when the computer has its
 * own account), the linked phone, Tor, the window, and the information pages.
 */
@Composable
fun SettingsScreen(
    tor: TorRuntime, bridges: BridgeSettings, account: AccountService?, phone: PhoneLink?,
    closePref: ClosePreference, lock: app.kumo.desktop.lock.AppLock, restricted: Boolean, onGuide: () -> Unit, onClose: () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(SurfaceColor)) {
        PageHeader(t("Impostazioni"), onClose)
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.width(680.dp).padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                // The empty Kumo of the anti-coercion PIN: nothing can be changed, nothing real is shown.
                if (restricted) {
                    AboutSection(tor, onGuide)
                    return@Column
                }
                Section(t("Sicurezza")) {
                    var notice by remember { mutableStateOf<String?>(null) }
                    PinSettings(lock, onDone = { notice = it })
                    notice?.let { Text(it, color = Online, style = MaterialTheme.typography.bodySmall) }
                }
                if (account != null) {
                    ProfileSection(account)
                    PrivacySection(account)
                    MicSection()
                    var storage by remember { mutableStateOf(false) }
                    Section(t("Spazio occupato")) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                t("Quanto occupano messaggi e allegati dell'account su questo computer, e come liberare spazio."),
                                color = TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                            )
                            OutlinedButton({ storage = true }) { Text(t("Apri"), color = Accent) }
                        }
                    }
                    if (storage) StorageDialog(account) { storage = false }
                    var wall by remember { mutableStateOf(false) }
                    Section(t("Sfondi")) {
                        Text(
                            t("Lo sfondo di tutte le chat. Una singola chat può averne uno suo (icona della tavolozza in alto nella chat)."),
                            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ wall = true }) { Text(t("Sfondo delle chat"), color = Accent) }
                        }
                    }
                    if (wall) WallpaperDialog(account.store, contactId = null) { wall = false }
                }
                if (phone != null) Section(t("Telefono collegato")) {
                    Text(phone.name, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        t("Le chat del telefono restano sul telefono: questo computer le mostra e ci scrive finché il telefono è acceso e connesso. Nome, foto e impostazioni delle chat si cambiano sul telefono; lì, in Impostazioni → Computer collegati, vedi anche ogni accesso di questo computer."),
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                }
                NetworkSection(tor, bridges)
                LanguageSection()
                WindowSection(closePref)
                UpdatesSection()
                AboutSection(tor, onGuide)
            }
        }
    }
}

/** Title bar of a full page (Settings, Guide) with the way back. */
@Composable
fun PageHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Bar).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(DeskIcons.Back, t("Indietro"), onBack)
        Spacer(Modifier.width(4.dp))
        Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Bar, RoundedCornerShape(14.dp)).padding(20.dp)) {
        Text(title, color = Accent, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun SwitchRow(title: String, body: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextPrimary)
            Text(body, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onChange, enabled = enabled, colors = SwitchDefaults.colors(checkedTrackColor = Accent))
    }
}

@Composable
private fun ProfileSection(service: AccountService) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val current by service.name.collectAsState()
    Section(t("Profilo")) {
        val photo by produceState<ImageBitmap?>(null, changes) {
            value = withContext(Dispatchers.IO) { store.myPhoto().second?.let(ProfilePhoto::toImage)?.toComposeImageBitmap() }
        }
        var photoError by remember { mutableStateOf<String?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(AccentDark), contentAlignment = Alignment.Center) {
                photo?.let { Image(it, t("Foto profilo"), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                    ?: Text(current.take(1).uppercase(), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(t("Foto profilo"), color = TextPrimary)
                Text(
                    t("Facoltativa. La vedono i tuoi contatti (non i membri dei gruppi che non conosci); viaggia cifrata, senza server. Se la rimuovi sparisce anche da loro."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
                photoError?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall) }
                Row {
                    TextButton({
                        val dialog = java.awt.FileDialog(null as java.awt.Frame?, t("Scegli una foto"), java.awt.FileDialog.LOAD)
                        dialog.isVisible = true
                        val picked = dialog.files.firstOrNull()
                        if (picked != null) scope.launch {
                            val ok = withContext(Dispatchers.IO) { ProfilePhoto.fromFile(picked)?.let { store.setMyPhoto(it); true } ?: false }
                            photoError = if (ok) null else t("Non è un'immagine utilizzabile (JPEG, PNG, GIF o BMP).")
                            if (ok) service.node.wakeAll()
                        }
                    }) { Text(if (photo == null) t("Scegli una foto…") else t("Cambia foto…"), color = Accent) }
                    if (photo != null) TextButton({
                        scope.launch { withContext(Dispatchers.IO) { store.setMyPhoto(null) }; service.node.wakeAll() }
                    }) { Text(t("Rimuovi"), color = TextSecondary) }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        var name by remember(current) { mutableStateOf(current) }
        var saved by remember { mutableStateOf(false) }
        val clean = DesktopIdentity.cleanName(name)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                name, { if (it.length <= DesktopIdentity.MAX_NAME) { name = it; saved = false } },
                label = { Text(t("Il tuo nome")) }, singleLine = true, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            Button(
                {
                    scope.launch {
                        saved = withContext(Dispatchers.IO) { runCatching { service.rename(clean) }.isSuccess }
                    }
                },
                enabled = clean.isNotEmpty() && clean != current,
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text(t("Salva")) }
        }
        Text(
            if (saved) t("Nome aggiornato.") else t("Viene inviato solo ai contatti, dentro il canale cifrato, al prossimo collegamento."),
            color = if (saved) Accent else TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(16.dp))
        Text(t("Indirizzo onion di questo computer"), color = TextSecondary, style = MaterialTheme.typography.labelMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f)) { Text(service.identity.onionAddress, color = TextPrimary, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            TextButton({ Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(service.identity.onionAddress), null) }) {
                Text(t("Copia"), color = Accent)
            }
        }
        Text(
            t("Chiavi e messaggi sono cifrati su disco. Il computer è raggiungibile solo attraverso Tor: il suo indirizzo IP non arriva mai ai contatti. Per aggiungere qualcuno usa \"Invita\": l'indirizzo da solo non basta."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun PrivacySection(service: AccountService) {
    val store = service.store
    val changes by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    Section(t("Privacy")) {
        val receipts by produceState<Boolean?>(null, changes) { value = withContext(Dispatchers.IO) { store.readReceipts() } }
        SwitchRow(
            t("Conferme di lettura"),
            t("Se attive, i contatti vedono quando hai letto i loro messaggi (doppia spunta blu). Spente di base; anche nei gruppi."),
            checked = receipts == true, enabled = receipts != null,
        ) { on -> scope.launch { withContext(Dispatchers.IO) { store.setReadReceipts(on) } } }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = SurfaceColor)
        Spacer(Modifier.height(12.dp))
        Text(t("Notifiche"), color = TextPrimary)
        Text(
            t("Per i messaggi dicono solo «Kumo – Nuovo messaggio», mai chi ti ha scritto né il testo. Per le chiamate mostrano il nome di chi chiama solo con Kumo sbloccato. Il sistema conserva le notifiche nella sua cronologia e altri programmi possono leggerle."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = SurfaceColor)
        Spacer(Modifier.height(12.dp))
        BlockedUsers(service)
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = SurfaceColor)
        Spacer(Modifier.height(12.dp))
        val pending by produceState(0, changes) { value = withContext(Dispatchers.IO) { store.pendingInvites() } }
        var confirm by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t("Inviti non ancora usati: {0}", pending), color = TextPrimary)
                Text(
                    t("Chi ne ha uno può ancora aggiungerti (una sola volta, entro 48 ore). Annullali se li hai mandati alla persona sbagliata."),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                )
            }
            if (pending > 0) TextButton({ confirm = true }) { Text(t("Annulla"), color = Danger) }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(t("Annullare gli inviti?")) },
            text = { Text(t("Nessuno potrà più usare gli inviti che hai già mandato. I contatti già aggiunti restano.")) },
            confirmButton = {
                TextButton({ confirm = false; scope.launch { withContext(Dispatchers.IO) { store.revokeInvites() } } }) { Text(t("Annulla gli inviti"), color = Danger) }
            },
            dismissButton = { TextButton({ confirm = false }) { Text(t("Indietro")) } },
        )
    }
}

/**
 * The microphone for calls: whether Windows lets Kumo use it (many computers come with it off),
 * the way to the right page of Windows Settings, and a level test (nothing recorded or sent).
 */
@Composable
private fun MicSection() {
    Section(t("Microfono")) {
        Text(
            t("Le chiamate usano il microfono predefinito del computer. Kumo non cambia da solo le impostazioni di privacy del sistema: ti dice cosa è spento e apre la pagina giusta."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
        if (MicAccess.available) {
            // Read again every few seconds: the user comes back from Windows Settings to this page.
            val block by produceState<MicAccess.Block?>(null) {
                while (true) { value = withContext(Dispatchers.IO) { MicAccess.block() }; kotlinx.coroutines.delay(3_000) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                when (block) {
                    MicAccess.Block.DEVICE -> t("Spento in Windows per tutto il computer: può riattivarlo solo un amministratore.")
                    MicAccess.Block.USER -> t("Spento in Windows: attiva «Accesso al microfono» in Privacy e sicurezza › Microfono.")
                    MicAccess.Block.DESKTOP_APPS -> t("Windows non lo lascia usare alle app desktop: attiva l'accesso per le app desktop in Privacy e sicurezza › Microfono.")
                    null -> t("Windows ne permette l'uso.")
                },
                color = if (block == null) Online else Danger,
            )
        }
        Spacer(Modifier.height(8.dp))
        var testing by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (MicAccess.available) {
                OutlinedButton({ MicAccess.openSettings() }) { Text(t("Impostazioni microfono"), color = Accent) }
                OutlinedButton({ MicAccess.openSoundSettings() }) { Text(t("Impostazioni audio"), color = Accent) }
            }
            OutlinedButton({ testing = !testing }) { Text(if (testing) t("Ferma la prova") else t("Prova il microfono"), color = Accent) }
        }
        if (testing) MicTest()
    }
}

/** Level bar of the microphone while the test runs; the line is closed when it leaves the screen. */
@Composable
private fun MicTest() {
    var level by remember { mutableStateOf(0f) }
    var elapsed by remember { mutableStateOf(0) }
    val test = remember { MicAccess.Test { level = it } }
    androidx.compose.runtime.DisposableEffect(Unit) {
        test.start()
        onDispose { test.stop() }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(500); elapsed += 500 } }
    Spacer(Modifier.height(10.dp))
    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(SurfaceColor)) {
        Box(Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).height(8.dp).background(Accent))
    }
    Spacer(Modifier.height(6.dp))
    Text(
        when {
            test.opened == false -> t("Nessun microfono trovato.")
            elapsed >= 3_000 && test.peak == 0 -> t("Arriva solo silenzio: il microfono è spento o silenziato nelle impostazioni del computer.")
            else -> t("Parla: la barra si muove se il microfono funziona. Niente viene registrato né inviato.")
        },
        color = if (test.opened == false || (elapsed >= 3_000 && test.peak == 0)) Danger else TextSecondary,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun NetworkSection(tor: TorRuntime, bridges: BridgeSettings) {
    val state by tor.state.collectAsState()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var proxyEditing by remember { mutableStateOf(false) }
    Section(t("Rete Tor")) {
        Text(
            when (val s = state) {
                TorState.Online -> if (tor.usingBridges) t("Connesso con bridge") else t("Connesso")
                is TorState.Starting -> t("Connessione in corso: {0}%", s.progress)
                is TorState.Error -> t("Errore: {0}", s.message)
                TorState.Off -> t("Spento")
            },
            color = TextPrimary,
        )
        Text(
            t("Kumo usa solo Tor: nessuna connessione diretta, nessun server. Se la tua rete blocca Tor (un ufficio, alcuni Paesi), usa i bridge; se si esce su Internet solo da un proxy, impostalo qui."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
        tor.usingProxy?.takeIf { state == TorState.Online }?.let {
            Text(t("Tramite il proxy {0}", it.label()), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ editing = true }) {
                Text(
                    when (bridges.mode) {
                        BridgeMode.OFF -> t("Bridge: non usati")
                        BridgeMode.SNOWFLAKE -> t("Bridge: Snowflake")
                        BridgeMode.OBFS4 -> t("Bridge: obfs4")
                        BridgeMode.CUSTOM -> t("Bridge: personalizzati")
                        BridgeMode.MEEK -> t("Bridge: meek")
                        BridgeMode.WEBTUNNEL -> t("Bridge: WebTunnel")
                    },
                    color = Accent,
                )
            }
            OutlinedButton({ proxyEditing = true }) {
                Text(
                    when (bridges.proxy.mode) {
                        app.kumo.desktop.tor.ProxyMode.OFF -> t("Proxy: nessuno")
                        app.kumo.desktop.tor.ProxyMode.SYSTEM -> t("Proxy: del sistema")
                        app.kumo.desktop.tor.ProxyMode.MANUAL -> t("Proxy: manuale")
                        app.kumo.desktop.tor.ProxyMode.PAC -> t("Proxy: script PAC")
                    },
                    color = Accent,
                )
            }
            if (state is TorState.Error || state == TorState.Off) OutlinedButton({ scope.launch { tor.start() } }) { Text(t("Riprova"), color = Accent) }
        }
    }
    if (editing) BridgesDialog(
        bridges,
        onSave = { mode, custom ->
            editing = false
            scope.launch {
                val saved = withContext(Dispatchers.IO) { runCatching { bridges.save(mode, custom) }.isSuccess }
                if (saved) tor.restart()
            }
        },
        onClose = { editing = false },
    )
    if (proxyEditing) ProxyDialog(
        bridges,
        onSave = { mode, server, creds, pac -> proxyEditing = false; saveProxy(scope, tor, bridges, mode, server, creds, pac) },
        onClose = { proxyEditing = false },
    )
}

/** The app's language, as on the phone: the computer's or one of the six. Saved in the data folder, not secret. */
@Composable
private fun LanguageSection() {
    Section(t("Lingua")) {
        val system = Lang.displayName(Lang.systemTag) ?: "English"
        val options = listOf<Pair<String?, String>>(null to t("Lingua del sistema ({0})", system)) + Lang.available
        options.forEach { (tag, label) ->
            Row(Modifier.fillMaxWidth().clickable { Lang.set(tag) }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(Lang.choice == tag, { Lang.set(tag) }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                Text(label, color = TextPrimary)
            }
        }
    }
}

@Composable
private fun WindowSection(pref: ClosePreference) {
    Section(t("Quando chiudi la finestra")) {
        val options = listOf(
            null to t("Chiedi ogni volta"),
            ClosePreference.Choice.BACKGROUND to t("Resta attivo nell'area di notifica (i messaggi continuano ad arrivare)"),
            ClosePreference.Choice.QUIT to t("Chiudi Kumo del tutto"),
        )
        options.forEach { (choice, label) ->
            Row(Modifier.fillMaxWidth().clickable { pref.value = choice }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(pref.value == choice, { pref.value = choice }, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                Text(label, color = TextPrimary)
            }
        }
        if (!androidx.compose.ui.window.isTraySupported) Text(
            t("Questo sistema non ha un'area di notifica: chiudendo la finestra Kumo si chiude sempre."),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun UpdatesSection() {
    val prefs = UpdateCheck.prefs
    Section(t("Aggiornamenti")) {
        SwitchRow(
            t("Controlla se c'è una nuova versione"),
            t("All'avvio e poi una volta al giorno, sempre tramite Tor: GitHub vede solo una richiesta dell'elenco pubblico delle versioni, da Tor. Kumo non scarica né installa nulla da solo."),
            prefs.enabled,
        ) { prefs.enabled = it }
    }
}

@Composable
private fun AboutSection(tor: TorRuntime, onGuide: () -> Unit) {
    val state by tor.state.collectAsState()
    var warnBrowser by remember { mutableStateOf(false) }
    Section(t("Informazioni")) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onGuide, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Guida e sicurezza")) }
            OutlinedButton({ warnBrowser = true }) { Text(t("Informativa sulla privacy"), color = Accent) }
            legalDir()?.let { dir ->
                OutlinedButton({ runCatching { java.awt.Desktop.getDesktop().open(dir) } }) { Text(t("Licenze"), color = Accent) }
            }
        }
        Spacer(Modifier.height(12.dp))
        val torVersion = if (state == TorState.Online) remember { tor.getInfo("version")?.substringBefore(' ') } else null
        Text(
            t("Kumo per computer {0}", System.getProperty("jpackage.app-version") ?: t("(versione di sviluppo)")) +
                (torVersion?.let { " · Tor $it" } ?: ""),
            color = TextPrimary,
        )
        Text(
            t("Software libero (GNU GPL v3): il codice è su github.com/Lilhiath/Kumo. Contatto del progetto: kumo.app@protonmail.com"),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        )
    }
    if (warnBrowser) AlertDialog(
        onDismissRequest = { warnBrowser = false },
        title = { Text(t("Aprire nel browser?")) },
        text = {
            Column {
                Text(
                    t("Il browser non passa da Tor: il sito vedrà l'indirizzo IP di questo computer. Se preferisci, copia il link e aprilo in Tor Browser."),
                    color = TextSecondary,
                )
                Spacer(Modifier.height(8.dp))
                SelectionContainer { Text(PRIVACY_URL, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton({ warnBrowser = false; runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(PRIVACY_URL)) } }) { Text(t("Apri"), color = Accent) }
        },
        dismissButton = {
            TextButton({ warnBrowser = false; Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(PRIVACY_URL), null) }) {
                Text(t("Copia il link"))
            }
        },
    )
}

/** The license texts shipped with the app (see thirdPartyNotices in build.gradle.kts). */
private fun legalDir(): File? = NativeTools.dir()?.let { File(it, "legal") }?.takeIf { it.isDirectory }
