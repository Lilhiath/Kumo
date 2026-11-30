package com.example.tuio.ui.call

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import com.example.tuio.ui.components.KumoIcons
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.net.CallManager
import com.example.tuio.net.CallState
import com.example.tuio.net.EndReason
import com.example.tuio.ui.components.ContactAvatar
import com.example.tuio.ui.components.appContainer
import kotlinx.coroutines.delay

/**
 * Call screen, on top of the whole app while there is a call (outgoing, incoming, ongoing or just
 * ended). It is visible even on a locked phone and above Kumo's lock (it shows only the caller's
 * name and photo). During the call you can go back to the chats: the green [CallBanner] bar stays
 * at the top to reopen it.
 */
@Composable
fun CallOverlay() {
    val container = appContainer()
    val calls = container.calls
    val state by calls.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Locked phone: Kumo shows over the lock screen only during the call.
    val inCall = state !is CallState.Idle
    LaunchedEffect(inCall) {
        context.findActivity()?.apply {
            setShowWhenLocked(inCall)
            setTurnScreenOn(inCall)
        }
    }
    val minimized by calls.minimized.collectAsStateWithLifecycle()
    val contactId = when (val s = state) {
        is CallState.Outgoing -> s.contactId
        is CallState.Incoming -> s.contactId
        is CallState.Active -> s.contactId
        is CallState.Ended -> s.contactId
        CallState.Idle -> return
    }
    if (minimized && state !is CallState.Incoming) return
    val contact by produceState<Contact?>(null, contactId) { value = container.repository.getContact(contactId) }
    val muted by calls.muted.collectAsStateWithLifecycle()
    val speaker by calls.speaker.collectAsStateWithLifecycle()
    val headset by calls.headset.collectAsStateWithLifecycle()
    // Answering requires the microphone: if missing it is requested, then we answer.
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) calls.accept() else Toast.makeText(context, R.string.call_mic_needed, Toast.LENGTH_LONG).show()
    }
    val accept: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            calls.accept()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    // "Answer" tapped in the notification: answer as soon as the screen is open.
    val answerRequested by calls.answerRequested.collectAsStateWithLifecycle()
    LaunchedEffect(answerRequested, state is CallState.Incoming) {
        if (answerRequested && state is CallState.Incoming) {
            calls.answerRequested.value = false
            accept()
        }
    }
    // Screen always on with the call screen in front (at the ear the sensor turns it off).
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // Back: during the call it returns to the chats; while ringing it does nothing.
    BackHandler {
        if (state is CallState.Active || state is CallState.Outgoing) calls.minimized.value = true
    }
    CallScreen(state, contact, muted, speaker, headset, calls, accept)
}

/**
 * Green bar at the top of the app during a minimized call: duration (or state) and tap to return
 * to the call. It goes above the app content, which moves down.
 */
@Composable
fun CallBanner() {
    val calls = appContainer().calls
    val state by calls.state.collectAsStateWithLifecycle()
    val minimized by calls.minimized.collectAsStateWithLifecycle()
    if (!minimized || (state !is CallState.Active && state !is CallState.Outgoing)) return
    Box(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF00A884))
            .clickable { calls.minimized.value = false }
            .statusBarsPadding()
            .padding(vertical = 8.dp, horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Icon(
                com.example.tuio.ui.components.KumoIcons.Phone, contentDescription = null,
                tint = Color.White, modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                statusText(state) + " · " + stringResource(R.string.call_return),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Is the top bar shown during the call? (to move the app content down). */
@Composable
fun callBannerVisible(): Boolean {
    val calls = appContainer().calls
    val state by calls.state.collectAsStateWithLifecycle()
    val minimized by calls.minimized.collectAsStateWithLifecycle()
    return minimized && (state is CallState.Active || state is CallState.Outgoing)
}

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun CallScreen(
    state: CallState,
    contact: Contact?,
    muted: Boolean,
    speaker: Boolean,
    headset: Boolean,
    calls: CallManager,
    onAccept: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0B3B33), Color(0xFF0E1A20))))
            // Touches don't pass through to the app below.
            .clickable(enabled = true, indication = null, interactionSource = null) { },
    ) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Back to the chats (the call continues; reopen it from the green bar at the top).
            Box(Modifier.fillMaxWidth().height(40.dp)) {
                if (state is CallState.Active || state is CallState.Outgoing) {
                    Row(
                        Modifier
                            .align(Alignment.CenterStart)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { calls.minimized.value = true }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Icon(
                            com.example.tuio.ui.components.KumoIcons.ChevronDown, contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.call_minimize),
                            color = Color.White.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
            Text(
                stringResource(R.string.call_experimental),
                color = Color.White.copy(alpha = 0.75f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(32.dp))
            contact?.let { ContactAvatar(it, 128.dp) }
            Spacer(Modifier.height(20.dp))
            Text(
                contact?.name.orEmpty(),
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(statusText(state), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.titleMedium)
            if (state is CallState.Active && !state.reconnecting) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(if (state.direct) R.string.call_via_direct else R.string.call_via_tor),
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (headset && (state is CallState.Active || state is CallState.Outgoing)) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.call_headset),
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.weight(1f))
            when (state) {
                is CallState.Incoming -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallButton(KumoIcons.Phone, stringResource(R.string.call_decline), Color(0xFFE5484D), rotate = true) { calls.decline() }
                    CallButton(KumoIcons.Phone, stringResource(R.string.call_accept), Color(0xFF00A884)) { onAccept() }
                }
                is CallState.Active, is CallState.Outgoing -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallButton(if (muted) KumoIcons.MicOff else KumoIcons.Mic, stringResource(R.string.call_mute), toggleColor(muted), selected = muted) { calls.setMuted(!muted) }
                    CallButton(KumoIcons.Phone, stringResource(R.string.call_hangup), Color(0xFFE5484D), rotate = true) { calls.hangUp() }
                    CallButton(KumoIcons.Speaker, stringResource(R.string.call_speaker), toggleColor(speaker), selected = speaker) { calls.setSpeaker(!speaker) }
                }
                else -> Spacer(Modifier.height(96.dp))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun toggleColor(on: Boolean) = if (on) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.15f)

@Composable
private fun CallButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    color: Color,
    rotate: Boolean = false,
    /** Interruttore acceso (sfondo chiaro): icona scura per restare leggibile. */
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(color)
                .clickable(onClickLabel = label, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.material3.Icon(
                icon,
                contentDescription = null,
                tint = if (selected) Color(0xFF0E1A20) else Color.White,
                // Cornetta "abbassata" per riagganciare/rifiutare.
                modifier = Modifier.size(32.dp).then(if (rotate) Modifier.rotate(135f) else Modifier),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun statusText(state: CallState): String = when (state) {
    is CallState.Outgoing -> stringResource(if (state.ringing) R.string.call_ringing else R.string.call_connecting)
    is CallState.Incoming -> stringResource(R.string.call_incoming)
    is CallState.Active -> if (state.reconnecting) stringResource(R.string.call_reconnecting) else {
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(state.since) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
        CallManager.formatDuration(((now - state.since) / 1000).toInt().coerceAtLeast(0))
    }
    is CallState.Ended -> stringResource(
        when (state.reason) {
            EndReason.HANGUP -> R.string.call_end_hangup
            EndReason.DECLINED -> R.string.call_end_declined
            EndReason.BUSY -> R.string.call_end_busy
            EndReason.NO_ANSWER -> R.string.call_end_no_answer
            EndReason.UNREACHABLE -> R.string.call_end_unreachable
            EndReason.LOST -> R.string.call_end_lost
        }
    )
    CallState.Idle -> ""
}
