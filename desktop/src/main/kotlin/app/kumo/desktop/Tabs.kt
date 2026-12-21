package app.kumo.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.account.AccountSlot
import app.kumo.desktop.link.LinkStore
import app.kumo.desktop.link.Notice
import app.kumo.desktop.link.PhoneLink
import app.kumo.desktop.link.PhoneSession
import app.kumo.desktop.link.PhoneState
import app.kumo.desktop.tor.TorRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a tab shows in the tab bar. */
class TabStatus(val name: String, val dot: Color, val meaning: String, val unread: Int, val phone: Boolean = false)

/** The connection's colour; what it means appears on hover (no status text in the headers). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StatusDot(color: Color, meaning: String, size: Int = 10) {
    TooltipArea(
        tooltip = {
            Text(
                meaning, color = TextPrimary, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.background(Bar, RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
            )
        },
        delayMillis = 300,
        tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 16.dp)),
    ) {
        Box(Modifier.size(size.dp).background(color, CircleShape))
    }
}

/** One tab of the bar: a desktop account, the linked phone, or the "+" tab. */
class TabEntry(val key: String, val label: String, val status: TabStatus?)

/** The tabs, then (on the right) the pages that are not a tab: [actions]. */
@Composable
fun TabBar(tabs: List<TabEntry>, selected: String?, onSelect: (String) -> Unit, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().background(ChatBackground), verticalAlignment = Alignment.CenterVertically) {
        TabRow(tabs, selected, onSelect, Modifier.weight(1f))
        actions()
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun TabRow(tabs: List<TabEntry>, selected: String?, onSelect: (String) -> Unit, modifier: Modifier) {
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { t ->
            val active = t.key == selected
            Column(Modifier.clickable { onSelect(t.key) }.widthIn(max = 260.dp)) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    t.status?.let { s ->
                        StatusDot(s.dot, s.meaning, size = 8)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        t.label, color = if (active) TextPrimary else TextSecondary,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (t.status?.phone == true) Text(t(" · telefono"), color = TextSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    val unread = t.status?.unread ?: 0
                    if (unread > 0) {
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.background(Accent, CircleShape).padding(horizontal = 6.dp, vertical = 1.dp)) {
                            Text(if (unread > 99) "99+" else unread.toString(), color = ChatBackground, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(2.dp).background(if (active) Accent else Color.Transparent))
            }
        }
    }
}

/**
 * One desktop account, its tab in front or not: the service (onion, contacts, notifications)
 * runs as long as the app does; the screen is drawn only when [shown].
 */
@Composable
fun AccountTab(
    tor: TorRuntime, slot: AccountSlot, lock: app.kumo.desktop.lock.AppLock, shown: Boolean,
    notify: (Notice) -> Unit, notificationClicks: Flow<Unit>, onStatus: (TabStatus) -> Unit,
    onService: (AccountService?) -> Unit,
) {
    // Keys and database are opened off the UI thread (SQLCipher key derivation, disk).
    val service by produceState<Result<AccountService>?>(null, slot) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val id = checkNotNull(slot.loadIdentity()) { "identity unreadable" }
                AccountService(tor, id, slot.openDb(), slot.attachments())
            }
        }
    }
    val ui = remember(slot) { AccountUi() }
    when (val r = service) {
        null -> if (shown) Box(Modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
        else -> r.fold(
            onSuccess = { AccountRunning(it, ui, lock, shown, notify, notificationClicks, onStatus, onService) },
            onFailure = {
                LaunchedEffect(Unit) { onStatus(TabStatus(t("Account"), Danger, t("Impossibile aprire l'account"), 0)) }
                // No "reset" here: the data may only be locked by another copy of Kumo or a wrong key.
                if (shown) Text(t("Impossibile aprire l'account su questo computer. I dati non sono stati modificati."), color = Danger)
            },
        )
    }
}

@Composable
private fun AccountRunning(
    service: AccountService, ui: AccountUi, lock: app.kumo.desktop.lock.AppLock, shown: Boolean,
    notify: (Notice) -> Unit, notificationClicks: Flow<Unit>, onStatus: (TabStatus) -> Unit,
    onService: (AccountService?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    DisposableEffect(service) {
        service.start(scope)
        onService(service)
        onDispose {
            onService(null)
            CoroutineScope(Dispatchers.IO).launch { service.stop() }
        }
    }
    var unread by remember { mutableStateOf(0) }
    AccountWatcher(service, ui, shown, notify, notificationClicks) { unread = it }
    CallWatcher(service, lock, notify)
    val callLocked by lock.locked.collectAsState()
    val callDecoy by lock.decoy.collectAsState()
    val callHidden by lock.hiddenShown.collectAsState()
    // Over any tab and over the lock (without the name there), never in the empty Kumo.
    CallPanel(service, visible = !callDecoy, hiddenShown = callHidden, locked = callLocked)
    val state by service.state.collectAsState()
    val (dot, meaning) = state.dot()
    val name by service.name.collectAsState()
    LaunchedEffect(dot, meaning, unread, name) { onStatus(TabStatus(name, dot, meaning, unread)) }
    if (shown) AccountChats(service, ui, lock)
}

/** The linked phone, its tab in front or not: the connection to the phone stays up. */
@Composable
fun PhoneTab(
    tor: TorRuntime, store: LinkStore, linked: PhoneLink, shown: Boolean, onUnlink: () -> Unit,
    notify: (Notice) -> Unit, notificationClicks: Flow<Unit>, onStatus: (TabStatus) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val session = remember(linked) { PhoneSession(tor, store, linked) }
    DisposableEffect(session) {
        session.start(scope)
        onDispose { session.stop() }
    }
    var unread by remember { mutableStateOf(0) }
    PhoneWatcher(session, shown, notify, notificationClicks) { unread = it }
    val state by session.state.collectAsState()
    val (dot, meaning) = state.dot(linked)
    val name = (state as? PhoneState.Connected)?.phoneName ?: linked.name
    LaunchedEffect(dot, meaning, unread, name) { onStatus(TabStatus(name, dot, meaning, unread, phone = true)) }
    if (shown) ChatsScreen(session, linked, onUnlink)
}
