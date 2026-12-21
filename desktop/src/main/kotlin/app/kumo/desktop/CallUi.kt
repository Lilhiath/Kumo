package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import com.example.tuio.ui.components.KumoIcons
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import app.kumo.desktop.account.AccountService
import app.kumo.desktop.call.CallEngine
import app.kumo.desktop.call.CallState
import app.kumo.desktop.call.EndReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The call panel, at the top of the window over whatever is shown (any tab), while a call is
 * ringing, ongoing or just ended. While Kumo is [locked] it has no name and no answer button
 * (decline and hang up only); after the unlock it shows who it is. Never drawn in the empty Kumo
 * ([visible] false).
 */
@Composable
fun CallPanel(service: AccountService, visible: Boolean, hiddenShown: Boolean, locked: Boolean = false) {
    val calls = service.calls
    val state by calls.state.collectAsState()
    if (state == CallState.Idle || !visible) return
    val contactId = when (val s = state) {
        is CallState.Outgoing -> s.contactId
        is CallState.Incoming -> s.contactId
        is CallState.Active -> s.contactId
        is CallState.Ended -> s.contactId
        CallState.Idle -> return
    }
    val contact by produceState<app.kumo.desktop.peer.Contact?>(null, contactId) {
        value = withContext(Dispatchers.IO) { service.store.contact(contactId) }
    }
    // A hidden chat's name only while hidden chats are shown; never while Kumo is locked (the
    // panel then only says that a call is there: the PIN shows who it is).
    val name = when {
        locked -> if (state is CallState.Incoming) t("Chiamata in arrivo") else t("Chiamata")
        else -> contact?.takeIf { !it.hidden || hiddenShown }?.name ?: t("Contatto")
    }
    val muted by calls.muted.collectAsState()
    val problem by calls.audioProblem.collectAsState()
    Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, 56)) {
        Column(
            Modifier.widthIn(min = 360.dp, max = 460.dp).shadow(12.dp, RoundedCornerShape(14.dp))
                .background(Bar, RoundedCornerShape(14.dp)).padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val status = when (val s = state) {
                is CallState.Incoming -> if (locked) t("Sblocca Kumo per vedere chi chiama e rispondere") else t("Chiamata vocale in arrivo")
                is CallState.Outgoing -> if (s.ringing) t("Squilla…") else t("Collegamento attraverso Tor…")
                is CallState.Active -> if (s.reconnecting) t("Riconnessione…") else null
                is CallState.Ended -> endText(s.reason)
                CallState.Idle -> null
            }
            if (status != null) Text(status, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            (state as? CallState.Active)?.let { a ->
                val elapsed by produceState(0, a.since) { while (true) { value = ((System.currentTimeMillis() - a.since) / 1000).toInt(); delay(500) } }
                if (!a.reconnecting) Text(CallEngine.duration(elapsed), color = Accent, style = MaterialTheme.typography.bodyMedium)
            }
            problem?.let { p ->
                Text(p.text, color = Danger, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                if (p.micSettings && app.kumo.desktop.call.MicAccess.available) androidx.compose.material3.TextButton({ app.kumo.desktop.call.MicAccess.openSettings() }) {
                    Text(t("Impostazioni microfono"), color = Accent)
                }
            }
            Spacer(Modifier.size(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.Top) {
                when (state) {
                    is CallState.Incoming -> {
                        CallButton(DeskIcons.HangUp, t("Rifiuta"), Danger) { calls.decline() }
                        if (!locked) CallButton(KumoIcons.Phone, t("Rispondi"), Online) { calls.accept() }
                    }
                    is CallState.Outgoing -> CallButton(DeskIcons.HangUp, t("Annulla"), Danger) { calls.hangUp() }
                    is CallState.Active -> {
                        CallButton(
                            if (muted) KumoIcons.MicOff else KumoIcons.Mic,
                            if (muted) t("Microfono spento") else t("Microfono acceso"),
                            if (muted) TextPrimary.copy(alpha = 0.85f) else SurfaceColor,
                            iconTint = if (muted) Bar else null,
                        ) { calls.setMuted(!muted) }
                        CallButton(DeskIcons.HangUp, t("Riattacca"), Danger) { calls.hangUp() }
                    }
                    else -> Unit
                }
            }
            if (state is CallState.Incoming || state is CallState.Outgoing) Text(
                t("Cifrata da un capo all'altro, attraverso Tor. Usa le cuffie: il computer non cancella l'eco."),
                color = TextSecondary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 8.dp).width(380.dp),
            )
        }
    }
}

/** A round call button with its label below, as on the phone's call screen. */
@Composable
private fun CallButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, color: Color, iconTint: Color? = Color.White, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(54.dp).clip(CircleShape).background(color).clickable(onClickLabel = label, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Ic(icon, 26.dp, iconTint, contentDescription = label) }
        Text(label, color = TextSecondary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
    }
}

private fun endText(r: EndReason) = when (r) {
    EndReason.HANGUP -> t("Chiamata terminata")
    EndReason.DECLINED -> t("Chiamata rifiutata")
    EndReason.BUSY -> t("Occupato")
    EndReason.NO_ANSWER -> t("Nessuna risposta")
    EndReason.UNREACHABLE -> t("Non raggiungibile adesso")
    EndReason.LOST -> t("Collegamento perso")
}

/**
 * Calls of the account while it runs (any tab in front): the anti-coercion state, the
 * notification for an incoming call: the caller's name while Kumo is unlocked, only "Incoming
 * call" while it is locked (and for a hidden chat not shown now). Messages never carry a name.
 */
@Composable
fun CallWatcher(service: AccountService, lock: app.kumo.desktop.lock.AppLock, notify: (app.kumo.desktop.link.Notice) -> Unit) {
    LaunchedEffect(service) { service.silenced = { lock.decoy.value } }
    LaunchedEffect(service) {
        service.calls.rings.collect { id ->
            val contact = withContext(Dispatchers.IO) { service.store.contact(id) } ?: return@collect
            notify(app.kumo.desktop.link.Notice(id, t("Kumo"), callNoticeText(contact.name, lock.locked.value, contact.hidden, lock.hiddenShown.value), call = true))
        }
    }
}

/** The text of an incoming call's notification: who calls only if Kumo is open for the user. */
internal fun callNoticeText(name: String, locked: Boolean, hidden: Boolean, hiddenShown: Boolean): String =
    if (locked || (hidden && !hiddenShown) || name.isBlank()) t("Chiamata in arrivo") else t("Chiamata da {0}", name)
