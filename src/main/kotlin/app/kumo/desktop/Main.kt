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
import app.kumo.desktop.tor.TorRuntime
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.rememberTrayState
import app.kumo.desktop.link.Notice
import java.awt.Frame
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** How this computer is used: chosen once, at the first start. */
enum class SetupChoice { NEW_ACCOUNT, LINK_PHONE }

fun main() {
    val tor = TorRuntime(AppDirs.data)
    Runtime.getRuntime().addShutdownHook(Thread { tor.stop() })
    application {
        LaunchedEffect(Unit) { tor.start() }
        val tray = rememberTrayState()
        val clicks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        var unread by remember { mutableStateOf(0) }
        var frame by remember { mutableStateOf<ComposeWindow?>(null) }
        Tray(
            icon = KumoTrayIcon, state = tray,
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
            state = rememberWindowState(size = DpSize(1000.dp, 700.dp)),
        ) {
            LaunchedEffect(Unit) { frame = window }
            KumoTheme {
                App(
                    tor,
                    // Name and, only if the phone shows previews, the text: as in the phone's notification.
                    notify = { n -> tray.sendNotification(Notification(n.title, n.text, Notification.Type.None)) },
                    notificationClicks = clicks,
                    onUnread = { unread = it },
                )
            }
        }
    }
}

/** Tray icon: the Kumo green dot. */
private object KumoTrayIcon : Painter() {
    override val intrinsicSize = Size(64f, 64f)
    override fun DrawScope.onDraw() {
        drawCircle(Accent)
        drawCircle(SurfaceColor, radius = size.minDimension * 0.18f)
    }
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
fun App(tor: TorRuntime, notify: (Notice) -> Unit, notificationClicks: SharedFlow<Unit>, onUnread: (Int) -> Unit) {
    val pass = Keys.guard as? PassphraseGuard
    var unlocked by remember { mutableStateOf(pass?.unlocked ?: true) }
    if (!unlocked) {
        Column(Modifier.fillMaxSize().background(SurfaceColor)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                UnlockScreen(pass!!) { unlocked = true }
            }
            TorStatusBar(tor)
        }
        return
    }
    val store = remember { LinkStore(Keys.vault) }
    var phone by remember { mutableStateOf(store.phone()) }
    var choice by remember { mutableStateOf<SetupChoice?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().background(SurfaceColor)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val linked = phone
            when {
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
                choice == null -> Welcome(onChoose = { choice = it })
                else -> ComingNext(choice!!, onBack = { choice = null })
            }
        }
        TorStatusBar(tor)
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

/** Placeholder until the two flows exist (see ROADMAP.md). */
@Composable
private fun ComingNext(choice: SetupChoice, onBack: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            when (choice) {
                SetupChoice.LINK_PHONE -> "Collegamento al telefono: in costruzione"
                SetupChoice.NEW_ACCOUNT -> "Nuovo account: in costruzione"
            },
            color = TextPrimary, style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onBack) { Text("Indietro", color = Accent) }
    }
}
