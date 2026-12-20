package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
 * ringing, ongoing or just ended. Not drawn while Kumo is locked ([visible] false): the call goes
 * on and the panel comes back after the unlock.
 */
@Composable
fun CallPanel(service: AccountService, visible: Boolean, hiddenShown: Boolean) {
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
    // A hidden chat's name only while hidden chats are shown.
    val name = contact?.takeIf { !it.hidden || hiddenShown }?.name ?: "Contatto"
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
                is CallState.Incoming -> "Chiamata vocale in arrivo"
                is CallState.Outgoing -> if (s.ringing) "Squilla…" else "Collegamento attraverso Tor…"
                is CallState.Active -> if (s.reconnecting) "Riconnessione…" else null
                is CallState.Ended -> endText(s.reason)
                CallState.Idle -> null
            }
            if (status != null) Text(status, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            (state as? CallState.Active)?.let { a ->
                val elapsed by produceState(0, a.since) { while (true) { value = ((System.currentTimeMillis() - a.since) / 1000).toInt(); delay(500) } }
                if (!a.reconnecting) Text(CallEngine.duration(elapsed), color = Accent, style = MaterialTheme.typography.bodyMedium)
            }
            problem?.let { Text(it, color = Danger, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.size(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                when (state) {
                    is CallState.Incoming -> {
                        Button({ calls.decline() }, colors = ButtonDefaults.buttonColors(containerColor = Danger)) { Text("Rifiuta") }
                        Button({ calls.accept() }, colors = ButtonDefaults.buttonColors(containerColor = Online)) { Text("Rispondi") }
                    }
                    is CallState.Outgoing -> Button({ calls.hangUp() }, colors = ButtonDefaults.buttonColors(containerColor = Danger)) { Text("Annulla") }
                    is CallState.Active -> {
                        OutlinedButton({ calls.setMuted(!muted) }) {
                            Text(if (muted) "🔇 Microfono spento" else "🎙 Microfono acceso", color = if (muted) Danger else TextPrimary)
                        }
                        Button({ calls.hangUp() }, colors = ButtonDefaults.buttonColors(containerColor = Danger)) { Text("Riattacca") }
                    }
                    else -> Unit
                }
            }
            if (state is CallState.Incoming || state is CallState.Outgoing) Text(
                "Cifrata da un capo all'altro, attraverso Tor. Usa le cuffie: il computer non cancella l'eco.",
                color = TextSecondary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 8.dp).width(380.dp),
            )
        }
    }
}

private fun endText(r: EndReason) = when (r) {
    EndReason.HANGUP -> "Chiamata terminata"
    EndReason.DECLINED -> "Chiamata rifiutata"
    EndReason.BUSY -> "Occupato"
    EndReason.NO_ANSWER -> "Nessuna risposta"
    EndReason.UNREACHABLE -> "Non raggiungibile adesso"
    EndReason.LOST -> "Collegamento perso"
}

/**
 * Calls of the account while it runs (any tab in front): the anti-coercion state, the
 * notification for an incoming call (name only, none for a hidden chat).
 */
@Composable
fun CallWatcher(service: AccountService, lock: app.kumo.desktop.lock.AppLock, notify: (app.kumo.desktop.link.Notice) -> Unit) {
    LaunchedEffect(service) { service.silenced = { lock.decoy.value } }
    LaunchedEffect(service) {
        service.calls.rings.collect { id ->
            val c = withContext(Dispatchers.IO) { service.store.contact(id) } ?: return@collect
            notify(app.kumo.desktop.link.Notice(id, if (c.hidden) "Kumo" else c.name, "Chiamata in arrivo"))
        }
    }
}
