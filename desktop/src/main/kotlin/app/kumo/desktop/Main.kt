package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.launch
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.PhoneSession
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.rememberTrayState
import app.kumo.desktop.link.Notice
import app.kumo.desktop.account.DesktopIdentity
import java.awt.Frame
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** How this computer is used: chosen once, at the first start. */
enum class SetupChoice { NEW_ACCOUNT, LINK_PHONE }

fun main() {
    val bridges = BridgeSettings(AppDirs.data) { Keys.vault }
    val tor = TorRuntime(AppDirs.data, bridges::plan)
    Runtime.getRuntime().addShutdownHook(Thread { tor.stop() })
    application {
        LaunchedEffect(Unit) { tor.start() }
        val tray = rememberTrayState()
        val clicks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        var unread by remember { mutableStateOf(0) }
        var frame by remember { mutableStateOf<ComposeWindow?>(null) }
        Tray(
            icon = KumoIcon, state = tray,
            tooltip = if (unread > 0) "Kumo · $unread non letti" else "Kumo",
            // A click on the icon or on a notification: back to the window, on the notified chat.
            onAction = {
                frame?.let { w -> if (w.extendedState == Frame.ICONIFIED) w.extendedState = Frame.NORMAL; w.toFront(); w.requestFocus() }
                clicks.tryEmit(Unit)
            },
        )
        Window(
            onCloseRequest = { tor.stop(); exitApplication() },
            title = if (unread > 0) "Kumo ($unread)" else "Kumo",
            icon = KumoIcon,
            state = rememberWindowState(size = DpSize(1000.dp, 700.dp)),
        ) {
            LaunchedEffect(Unit) { frame = window; WindowChrome.apply(window) }
            KumoTheme {
                App(
                    tor, bridges,
                    // Name and, only if the phone shows previews, the text: as in the phone's notification.
                    notify = { n -> tray.sendNotification(Notification(n.title, n.text, Notification.Type.None)) },
                    notificationClicks = clicks,
                    onUnread = { unread = it },
                )
            }
        }
    }
}

/** The phone app's icon (icons/kumo.png, from tools/make-icons.ps1): window, taskbar and tray. */
private val KumoIcon: Painter by lazy {
    val bytes = checkNotNull(Thread.currentThread().contextClassLoader.getResourceAsStream("icons/kumo.png")) { "icon missing" }
        .use { it.readBytes() }
    BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap(), filterQuality = FilterQuality.High)
}

/**
 * Master key of the local files: passphrase in the portable version (data next to the app, any
 * computer), the OS key store otherwise (DPAPI / Keychain / libsecret, nothing to remember).
 */
object Keys {
    val guard: KeyGuard = if (AppDirs.portable) PassphraseGuard(java.io.File(AppDirs.data, "master.pass"))
    else KeyGuard.forThisOs(AppDirs.data)
    val vault by lazy { SecretVault(AppDirs.data, guard) }
}

@Composable
fun App(tor: TorRuntime, bridges: BridgeSettings, notify: (Notice) -> Unit, notificationClicks: SharedFlow<Unit>, onUnread: (Int) -> Unit) {
    val pass = Keys.guard as? PassphraseGuard
    var unlocked by remember { mutableStateOf(pass?.unlocked ?: true) }
    val unlockScope = rememberCoroutineScope()
    if (!unlocked) {
        Column(Modifier.fillMaxSize().background(SurfaceColor)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                UnlockScreen(pass!!) {
                    unlocked = true
                    // Custom bridges are sealed in the vault: Tor was waiting for the unlock.
                    val s = tor.state.value
                    if (s is app.kumo.desktop.tor.TorState.Error || s == app.kumo.desktop.tor.TorState.Off) unlockScope.launch { tor.start() }
                }
            }
            TorStatusBar(tor, bridges)
        }
        return
    }
    // The key store must answer before anything is read: if it can't now, nothing is created
    // or replaced (see SecretVault), and the user can retry once the keyring is unlocked.
    var keyAttempt by remember { mutableStateOf(0) }
    val keyError = remember(keyAttempt) { runCatching { Keys.vault.ensureKey() }.exceptionOrNull() }
    if (keyError != null) {
        Column(Modifier.fillMaxSize().background(SurfaceColor)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                KeyStoreError(Keys.guard.label) { keyAttempt++ }
            }
            TorStatusBar(tor, bridges)
        }
        return
    }
    val store = remember { LinkStore(Keys.vault) }
    var phone by remember { mutableStateOf(store.phone()) }
    // The two modes exclude each other: a computer is either a phone's screen or its own account.
    var hasAccount by remember { mutableStateOf(DesktopIdentity.exists(Keys.vault)) }
    var choice by remember { mutableStateOf<SetupChoice?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().background(SurfaceColor)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val linked = phone
            when {
                hasAccount -> AccountScreen(tor, notify, notificationClicks, onUnread)
                linked != null -> {
                    val session = remember(linked) { PhoneSession(tor, store, linked) }
                    DisposableEffect(session) {
                        session.start(scope)
                        onDispose { session.stop() }
                    }
                    ChatsScreen(session, linked, onUnlink = {
                        VoicePlayer.stop(); MediaCache.clear()
                        store.unlink(); phone = null; choice = null
                    }, notify = notify, notificationClicks = notificationClicks, onUnread = onUnread)
                }
                choice == SetupChoice.LINK_PHONE -> PairScreen(tor, store, onLinked = { phone = it }, onBack = { choice = null })
                choice == SetupChoice.NEW_ACCOUNT -> CreateAccountScreen(onCreated = { hasAccount = true }, onBack = { choice = null })
                else -> Welcome(onChoose = { choice = it })
            }
        }
        TorStatusBar(tor, bridges)
    }
}

/** The master key exists but the system key store didn't give it: nothing was touched. */
@Composable
private fun KeyStoreError(store: String, onRetry: () -> Unit) {
    Column(Modifier.width(560.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Chiave di Kumo non disponibile", color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        Text(
            "Il portachiavi del sistema ($store) non ha risposto. I tuoi dati sono al sicuro e non " +
                "sono stati modificati. Sblocca il portachiavi (per esempio accedendo di nuovo alla " +
                "sessione) e riprova.",
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onRetry, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text("Riprova") }
    }
}

@Composable
private fun Welcome(onChoose: (SetupChoice) -> Unit) {
    Column(Modifier.width(720.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Kumo", color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Messaggi cifrati da telefono a computer, senza server, attraverso Tor.",
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(40.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            ChoiceCard(
                title = "Collega il mio telefono",
                body = "Vedi e scrivi le stesse chat del tuo telefono. Il telefono resta acceso e " +
                    "connesso; nelle sue impostazioni vedrai questo computer tra i dispositivi collegati.",
                action = "Mostra il QR da scansionare",
                primary = true,
                modifier = Modifier.weight(1f),
            ) { onChoose(SetupChoice.LINK_PHONE) }
            ChoiceCard(
                title = "Crea un nuovo account",
                body = "Questo computer diventa un Kumo indipendente, con la sua identità: funziona " +
                    "anche a telefono spento. I contatti lo aggiungono con un invito.",
                action = "Crea account",
                primary = false,
                modifier = Modifier.weight(1f),
            ) { onChoose(SetupChoice.NEW_ACCOUNT) }
        }
    }
}

@Composable
private fun ChoiceCard(
    title: String, body: String, action: String, primary: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Card(
        modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Bar),
    ) {
        Column(Modifier.padding(24.dp).height(220.dp)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            Text(body, color = TextSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (primary) {
                Button(onClick, Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(action) }
            } else {
                OutlinedButton(onClick, Modifier.fillMaxWidth()) { Text(action, color = Accent) }
            }
        }
    }
}
