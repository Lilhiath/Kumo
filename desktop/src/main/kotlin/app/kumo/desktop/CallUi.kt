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
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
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
    val video by calls.video.collectAsState()
    val cameraOn by calls.cameraOn.collectAsState()
    val remoteCamera by calls.remoteCamera.collectAsState()
    val videoCall = (state as? CallState.Active)?.video == true && !locked
    Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, 56)) {
        Column(
            Modifier.widthIn(min = 360.dp, max = if (videoCall) 560.dp else 460.dp).shadow(12.dp, RoundedCornerShape(14.dp))
                .background(Bar, RoundedCornerShape(14.dp)).padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(name, color = TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val status = when (val s = state) {
                is CallState.Incoming -> when {
                    locked -> t("Sblocca Kumo per vedere chi chiama e rispondere")
                    s.video -> t("Videochiamata in arrivo")
                    else -> t("Chiamata vocale in arrivo")
                }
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
            val v = video
            if (videoCall && v != null) VideoArea(v, name, cameraOn, remoteCamera)
            Spacer(Modifier.size(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.Top) {
                when (state) {
                    is CallState.Incoming -> {
                        CallButton(DeskIcons.HangUp, t("Rifiuta"), Danger) { calls.decline() }
                        if (!locked) {
                            // A video call can be answered with the camera, or voice only (as on the phone).
                            if ((state as CallState.Incoming).video) {
                                CallButton(KumoIcons.Phone, t("Solo voce"), Online) { calls.accept() }
                                CallButton(KumoIcons.Video, t("Rispondi"), Online) { calls.accept(withCamera = true) }
                            } else CallButton(KumoIcons.Phone, t("Rispondi"), Online) { calls.accept() }
                        }
                    }
                    is CallState.Outgoing -> CallButton(DeskIcons.HangUp, t("Annulla"), Danger) { calls.hangUp() }
                    is CallState.Active -> {
                        CallButton(
                            if (muted) KumoIcons.MicOff else KumoIcons.Mic,
                            if (muted) t("Microfono spento") else t("Microfono acceso"),
                            if (muted) TextPrimary.copy(alpha = 0.85f) else SurfaceColor,
                            iconTint = if (muted) Bar else null,
                        ) { calls.setMuted(!muted) }
                        if (videoCall) CallButton(
                            if (cameraOn) KumoIcons.Video else KumoIcons.VideoOff,
                            if (cameraOn) t("Fotocamera accesa") else t("Fotocamera spenta"),
                            if (cameraOn) SurfaceColor else TextPrimary.copy(alpha = 0.85f),
                            iconTint = if (cameraOn) null else Bar,
                        ) { calls.setCamera(!cameraOn) }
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

/**
 * The video of a call: the other side large (upright, whole picture), my camera small in a
 * corner, mirrored like a mirror. Their camera off: their name instead of the picture.
 */
@Composable
private fun VideoArea(v: app.kumo.desktop.call.CallVideo, name: String, cameraOn: Boolean, remoteCamera: Boolean) {
    val remote by v.remote.collectAsState()
    val local by v.local.collectAsState()
    val camProblem by v.problem.collectAsState()
    Box(
        Modifier.padding(top = 10.dp).size(520.dp, 390.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val pic = remote
        if (pic != null) androidx.compose.foundation.Canvas(Modifier.matchParentSize()) { drawPicture(pic) }
        else Text(
            if (remoteCamera) t("Collegamento del video…") else t("{0} ha la fotocamera spenta", name),
            color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodyMedium,
        )
        val me = local
        if (cameraOn && me != null) androidx.compose.foundation.Canvas(
            Modifier.align(Alignment.BottomEnd).padding(10.dp).size(132.dp, 99.dp).clip(RoundedCornerShape(8.dp)),
        ) {
            scale(-1f, 1f) { drawImage(me, dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt())) }
        }
    }
    camProblem?.let { p ->
        Text(p.text, color = Danger, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
        if (p == app.kumo.desktop.call.CameraProblem.DENIED && app.kumo.desktop.call.CameraAccess.available) androidx.compose.material3.TextButton({ app.kumo.desktop.call.CameraAccess.openSettings() }) {
            Text(t("Impostazioni fotocamera"), color = Accent)
        }
    }
}

/** The picture turned upright and fitted whole into the area (black bands where it doesn't fill). */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPicture(p: app.kumo.desktop.call.VideoPicture) {
    val turned = p.rotation % 180 != 0
    val w = if (turned) p.height else p.width
    val h = if (turned) p.width else p.height
    val s = minOf(size.width / w, size.height / h)
    val dw = (p.width * s).toInt()
    val dh = (p.height * s).toInt()
    withTransform({
        translate(size.width / 2, size.height / 2)
        rotate(p.rotation.toFloat(), pivot = androidx.compose.ui.geometry.Offset.Zero)
    }) {
        drawImage(p.image, dstOffset = IntOffset(-dw / 2, -dh / 2), dstSize = androidx.compose.ui.unit.IntSize(dw, dh))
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
