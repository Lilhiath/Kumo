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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.lock.AppLock
import app.kumo.desktop.lock.KumoPin
import app.kumo.desktop.lock.Wipe
import androidx.compose.runtime.collectAsState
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
import app.kumo.desktop.account.AccountSlot
import app.kumo.desktop.account.AccountSlots
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.window.isTraySupported
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import java.awt.Frame
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** How this computer is used: chosen once, at the first start. */
enum class SetupChoice { NEW_ACCOUNT, LINK_PHONE }

fun main(args: Array<String>) {
    // One Kumo per data folder: a second start brings the running one to the front (see Instance).
    if (!Instance.start(AppDirs.data, args)) kotlin.system.exitProcess(0)
    // An "erase everything" of the anti-coercion PIN that couldn't delete every file: finished first.
    Wipe.finishPending(AppDirs.data)
    Lang.init(AppDirs.data)
    val bridges = BridgeSettings(AppDirs.data) { Keys.vault }
    val tor = TorRuntime(AppDirs.data, bridges::plan, { bridges.proxy.plan() })
    Runtime.getRuntime().addShutdownHook(Thread {
        tor.stop()
        if (Wipe.requested) Wipe.finishPending(AppDirs.data)
    })
    application {
        LaunchedEffect(Unit) { tor.start() }
        val tray = rememberTrayState()
        val clicks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        var unread by remember { mutableStateOf(0) }
        var frame by remember { mutableStateOf<ComposeWindow?>(null) }
        // Hidden = still running in the notification area: messages arrive, notifications show.
        var visible by remember { mutableStateOf(true) }
        var askClose by remember { mutableStateOf(false) }
        val closePref = remember { ClosePreference(AppDirs.data) }
        val quit = { tor.stop(); exitApplication() }
        // Kumo's lock: created once the master key is open (see App).
        var lock by remember { mutableStateOf<AppLock?>(null) }
        val pinSet by (lock?.pin?.isSet ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
        val decoy by (lock?.decoy ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
        val locked by (lock?.locked ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
        // The empty Kumo never shows a real count.
        val shownUnread = if (decoy) 0 else unread
        val hide = { visible = false; lock?.onWindowAway(hidden = true) }
        val show: () -> Unit = {
            visible = true
            frame?.let { w -> if (w.extendedState == Frame.ICONIFIED) w.extendedState = Frame.NORMAL; w.toFront(); w.requestFocus() }
        }
        // Kumo started again: this window comes up. The installer is updating Kumo: quit cleanly.
        LaunchedEffect(Unit) { Instance.showRequests.collect { show() } }
        LaunchedEffect(Unit) { Instance.quitRequests.collect { quit() } }
        // Without a notification area (some Linux desktops) the app could not be found again once
        // hidden: there, closing the window always quits.
        val canHide = isTraySupported
        Tray(
            icon = KumoIcon, state = tray,
            tooltip = if (shownUnread > 0) t("Kumo · {0} non letti", shownUnread) else t("Kumo"),
            // A click on the icon or on a notification: back to the window, on the notified chat.
            onAction = {
                show()
                clicks.tryEmit(Unit)
            },
            menu = {
                Item(t("Apri Kumo"), onClick = show)
                if (pinSet) Item(t("Blocca Kumo"), enabled = !locked, onClick = { lock?.lockNow() })
                Separator()
                CheckboxItem(
                    t("Resta attivo quando chiudo la finestra"),
                    checked = closePref.value == ClosePreference.Choice.BACKGROUND,
                    enabled = canHide,
                ) { on -> closePref.value = if (on) ClosePreference.Choice.BACKGROUND else ClosePreference.Choice.QUIT }
                Separator()
                Item(t("Esci da Kumo"), onClick = quit)
            },
        )
        Window(
            onCloseRequest = {
                when {
                    !canHide -> quit()
                    closePref.value == ClosePreference.Choice.BACKGROUND -> hide()
                    closePref.value == ClosePreference.Choice.QUIT -> quit()
                    else -> { show(); askClose = true }
                }
            },
            visible = visible,
            title = if (shownUnread > 0) t("Kumo ({0})", shownUnread) else t("Kumo"),
            icon = KumoIcon,
            state = rememberWindowState(size = DpSize(1000.dp, 700.dp)),
        ) {
            LaunchedEffect(Unit) {
                frame = window; WindowChrome.apply(window)
                // Minimized: the empty Kumo locks at once (the real one after the automatic-lock time).
                window.addWindowStateListener { e -> if (e.newState and Frame.ICONIFIED != 0) lock?.onWindowAway(hidden = false) }
                // Any use of the window counts as activity for the automatic lock.
                java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(
                    { lock?.touched() },
                    java.awt.AWTEvent.KEY_EVENT_MASK or java.awt.AWTEvent.MOUSE_EVENT_MASK or
                        java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK or java.awt.AWTEvent.MOUSE_WHEEL_EVENT_MASK,
                )
            }
            LaunchedEffect(lock) {
                val l = lock ?: return@LaunchedEffect
                while (true) { kotlinx.coroutines.delay(5_000); l.tick() }
            }
            var update by remember { mutableStateOf<UpdateCheck.Update?>(null) }
            UpdateWatcher(tor, UpdateCheck.prefs) { update = it }
            KumoTheme {
                // Not over the lock screen or before the PIN is chosen: it waits until then.
                update?.takeIf { pinSet && !locked }?.let { u ->
                    UpdateDialog(
                        u,
                        onSkip = { UpdateCheck.prefs.skip(u.version); update = null },
                        onDismiss = { update = null },
                    )
                }
                if (askClose) CloseDialog(
                    onBackground = { keep ->
                        askClose = false
                        if (keep) closePref.value = ClosePreference.Choice.BACKGROUND
                        hide()
                        tray.sendNotification(Notification(t("Kumo è ancora attivo"), t("Lo trovi nell'area di notifica, vicino all'orologio."), Notification.Type.None))
                    },
                    onQuit = { keep ->
                        if (keep) closePref.value = ClosePreference.Choice.QUIT
                        quit()
                    },
                    onCancel = { askClose = false },
                )
                App(
                    tor, bridges,
                    // Messages: never a name or a text (the system keeps notifications in its
                    // history, other programs can read them), only that something arrived.
                    // Calls: the caller's name while Kumo is unlocked (CallWatcher decides).
                    notify = { n ->
                        // The empty Kumo of the anti-coercion PIN: silent, as on the phone.
                        if (lock?.decoy?.value != true) tray.sendNotification(
                            Notification(t("Kumo"), if (n.call) n.text else t("Nuovo messaggio"), Notification.Type.None),
                        )
                    },
                    notificationClicks = clicks,
                    onUnread = { unread = it },
                    closePref = closePref,
                    onLock = { l ->
                        l.onWipe = {
                            tor.stop()
                            Wipe.now(AppDirs.data, Keys.vault)
                            exitApplication()
                        }
                        lock = l
                    },
                )
            }
        }
    }
    // The window is gone: end the process even if a library left a thread running, so the lock is
    // released at once (the installer waits for it). The shutdown hook stops Tor.
    kotlin.system.exitProcess(0)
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
fun App(
    tor: TorRuntime, bridges: BridgeSettings, notify: (Notice) -> Unit, notificationClicks: SharedFlow<Unit>, onUnread: (Int) -> Unit,
    closePref: ClosePreference, onLock: (AppLock) -> Unit,
) {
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
    val lock = remember { AppLock(KumoPin(Keys.vault)).also(onLock) }
    // The Kumo PIN comes first, before choosing between a new account and the phone (and for a
    // Kumo that still has none): nothing else starts until it is set.
    val pinSet by lock.pin.isSet.collectAsState()
    if (!pinSet) {
        Column(Modifier.fillMaxSize().background(SurfaceColor)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { PinSetupScreen(lock) }
            TorStatusBar(tor, bridges)
        }
        return
    }
    Tabs(tor, bridges, notify, notificationClicks, onUnread, closePref, lock)
}

/** Full pages shown over the tabs (which keep running underneath). */
private enum class Page { SETTINGS, GUIDE }

private const val PHONE_TAB = "phone"
private const val ACCOUNT_TAB = "account"
private const val ADD_TAB = "add"

/**
 * The computer's own account and the linked phone (at most one of each), one tab each, both
 * running at the same time (each receives messages and notifies while the other is in front).
 * While one of the two is missing, the "+" tab adds it. With nothing set up yet: the first
 * choice, without tabs.
 */
@Composable
private fun Tabs(
    tor: TorRuntime, bridges: BridgeSettings, notify: (Notice) -> Unit, notificationClicks: SharedFlow<Unit>, onUnread: (Int) -> Unit,
    closePref: ClosePreference, lock: AppLock,
) {
    val store = remember { LinkStore(Keys.vault) }
    val locked by lock.locked.collectAsState()
    val decoy by lock.decoy.collectAsState()
    val pinSet by lock.pin.isSet.collectAsState()
    // Only the real, unlocked Kumo draws chats.
    val open = !locked && !decoy
    val slots = remember { AccountSlots(AppDirs.data, Keys.vault) }
    var phone by remember { mutableStateOf(store.phone()) }
    var account by remember { mutableStateOf(slots.current()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<SetupChoice?>(null) }
    val statuses = remember { mutableStateMapOf<String, TabStatus>() }
    // A click on a notification: to the tab that sent it, then to its chat.
    val tabClicks = remember { MutableSharedFlow<String>(extraBufferCapacity = 4) }
    var lastNotifiedTab by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf<Page?>(null) }
    var accountService by remember { mutableStateOf<app.kumo.desktop.account.AccountService?>(null) }
    // Locking closes any page (Settings could show the account) and any chat stays behind the lock.
    LaunchedEffect(locked) { if (locked) { page = null; choice = null } }

    val keys = listOfNotNull(account?.let { ACCOUNT_TAB }, phone?.let { PHONE_TAB })
    val current = selected?.takeIf { it in keys || (it == ADD_TAB && keys.size == 1) } ?: keys.firstOrNull()
    LaunchedEffect(Unit) {
        notificationClicks.collect { lastNotifiedTab?.let { selected = it; choice = null; page = null; tabClicks.emit(it) } }
    }
    val unread = keys.sumOf { statuses[it]?.unread ?: 0 }
    LaunchedEffect(unread) { onUnread(unread) }
    fun notifyFrom(key: String): (Notice) -> Unit = { n ->
        lastNotifiedTab = key
        notify(n)
    }

    Column(Modifier.fillMaxSize().background(SurfaceColor)) {
        if (!locked && decoy) {
            TabBar(listOf(TabEntry("decoy", t("Kumo"), null)), "decoy".takeIf { page == null }, onSelect = { page = null }) {
                TextButton({ page = Page.GUIDE }) { Text(t("Guida"), color = if (page == Page.GUIDE) Accent else TextSecondary) }
                TextButton({ page = Page.SETTINGS }) { Text(t("Impostazioni"), color = if (page == Page.SETTINGS) Accent else TextSecondary) }
                TextButton({ lock.lockNow() }) { Text(t("Blocca"), color = TextSecondary) }
            }
        }
        if (open && keys.isNotEmpty()) {
            val tabs = keys.map { k -> TabEntry(k, statuses[k]?.name ?: "…", statuses[k]) } +
                listOfNotNull(
                    if (phone == null) TabEntry(ADD_TAB, t("+  Collega il telefono"), null)
                    else if (account == null) TabEntry(ADD_TAB, t("+  Account su questo computer"), null)
                    else null,
                )
            TabBar(tabs, current.takeIf { page == null }, onSelect = { selected = it; choice = null; page = null }) {
                TextButton({ page = Page.GUIDE }) { Text(t("Guida"), color = if (page == Page.GUIDE) Accent else TextSecondary) }
                TextButton({ page = Page.SETTINGS }) { Text(t("Impostazioni"), color = if (page == Page.SETTINGS) Accent else TextSecondary) }
                if (pinSet) TextButton({ lock.lockNow() }) { Text(t("Blocca"), color = TextSecondary) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            account?.let { slot ->
                key(slot) {
                    AccountTab(
                        tor, slot, lock, shown = open && page == null && current == ACCOUNT_TAB, notify = notifyFrom(ACCOUNT_TAB),
                        notificationClicks = tabClicks.filter { it == ACCOUNT_TAB }.map { },
                        onStatus = { statuses[ACCOUNT_TAB] = it },
                        onService = { accountService = it },
                    )
                }
            }
            phone?.let { linked ->
                key(linked) {
                    PhoneTab(
                        tor, store, linked, shown = open && page == null && current == PHONE_TAB,
                        onUnlink = {
                            VoicePlayer.stop(); MediaCache.clear()
                            store.unlink(); phone = null; statuses.remove(PHONE_TAB); selected = null; choice = null
                        },
                        notify = notifyFrom(PHONE_TAB),
                        notificationClicks = tabClicks.filter { it == PHONE_TAB }.map { },
                        onStatus = { statuses[PHONE_TAB] = it },
                    )
                }
            }
            if (locked) {
                Box(Modifier.fillMaxSize().background(SurfaceColor), contentAlignment = Alignment.Center) { LockScreen(lock) }
            } else when (page) {
                Page.SETTINGS -> SettingsScreen(
                    tor, bridges, accountService.takeIf { !decoy }, phone.takeIf { !decoy }, closePref, lock, restricted = decoy,
                    onGuide = { page = Page.GUIDE }, onClose = { page = null },
                )
                Page.GUIDE -> GuideScreen(onClose = { page = null })
                null -> if (decoy) Box(Modifier.fillMaxSize().background(SurfaceColor), contentAlignment = Alignment.Center) { DecoyHome() }
            }
            if (open && page == null && (current == null || current == ADD_TAB)) {
                // The "+" tab adds the one that is missing: straight to it.
                val step = choice ?: when {
                    keys.isEmpty() -> null
                    phone == null -> SetupChoice.LINK_PHONE
                    else -> SetupChoice.NEW_ACCOUNT
                }
                val back = { choice = null; if (keys.isNotEmpty()) selected = null }
                when (step) {
                    SetupChoice.LINK_PHONE -> PairScreen(
                        tor, store,
                        onLinked = { phone = it; selected = PHONE_TAB; choice = null },
                        onBack = back,
                    )
                    SetupChoice.NEW_ACCOUNT -> CreateAccountScreen(
                        slots,
                        onCreated = { slot -> account = slot; selected = ACCOUNT_TAB; choice = null },
                        onBack = back,
                    )
                    null -> Welcome(onChoose = { choice = it }, onGuide = { page = Page.GUIDE })
                }
            }
        }
        TorStatusBar(tor, bridges)
    }
}

/** The master key exists but the system key store didn't give it: nothing was touched. */
@Composable
private fun KeyStoreError(store: String, onRetry: () -> Unit) {
    Column(Modifier.width(560.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Chiave di Kumo non disponibile"), color = TextPrimary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        Text(
            t("Il portachiavi del sistema ({0}) non ha risposto. I tuoi dati sono al sicuro e non sono stati modificati. Sblocca il portachiavi (per esempio accedendo di nuovo alla sessione) e riprova.", store),
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onRetry, colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(t("Riprova")) }
    }
}

/** First start: link the phone or create the computer's account (the other one can be added later). */
@Composable
private fun Welcome(onChoose: (SetupChoice) -> Unit, onGuide: () -> Unit) {
    Column(Modifier.width(720.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Kumo"), color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(8.dp))
        Text(
            t("Messaggi cifrati da telefono a computer, senza server, attraverso Tor. Puoi avere entrambe le cose: l'altra si aggiunge dopo, dalla scheda +."),
            color = TextSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(40.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            ChoiceCard(
                title = t("Collega il mio telefono"),
                body = t("Vedi e scrivi le stesse chat del tuo telefono. Il telefono resta acceso e connesso; nelle sue impostazioni vedrai questo computer tra i dispositivi collegati."),
                action = t("Mostra il QR da scansionare"),
                primary = true,
                modifier = Modifier.weight(1f),
            ) { onChoose(SetupChoice.LINK_PHONE) }
            ChoiceCard(
                title = t("Crea un nuovo account"),
                body = t("Questo computer diventa un Kumo indipendente, con la sua identità: funziona anche a telefono spento. I contatti lo aggiungono con un invito."),
                action = t("Crea account"),
                primary = false,
                modifier = Modifier.weight(1f),
            ) { onChoose(SetupChoice.NEW_ACCOUNT) }
        }
        Spacer(Modifier.height(16.dp))
        TextButton(onGuide) { Text(t("Leggi la guida e sicurezza"), color = Accent) }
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
