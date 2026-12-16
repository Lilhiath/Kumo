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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.viewinterop.AndroidView
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.camera.view.PreviewView
import com.example.tuio.net.CallVideo
import com.example.tuio.net.VideoFormat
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
    val granted = { p: String -> ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED }
    // Answering requires the microphone (and the camera to answer with video): if missing they are
    // requested, then we answer. Without the camera the call is answered voice only.
    var answerWithCamera by remember { mutableStateOf(false) }
    val answerPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val mic = res[Manifest.permission.RECORD_AUDIO] ?: granted(Manifest.permission.RECORD_AUDIO)
        val cam = res[Manifest.permission.CAMERA] ?: granted(Manifest.permission.CAMERA)
        if (!mic) {
            Toast.makeText(context, R.string.call_mic_needed, Toast.LENGTH_LONG).show()
        } else {
            if (answerWithCamera && !cam) Toast.makeText(context, R.string.call_camera_needed, Toast.LENGTH_LONG).show()
            calls.accept(withCamera = answerWithCamera && cam)
        }
    }
    val accept: (Boolean) -> Unit = { withCamera ->
        answerWithCamera = withCamera
        val missing = listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA.takeIf { withCamera },
        ).filterNot(granted)
        if (missing.isEmpty()) calls.accept(withCamera) else answerPermissions.launch(missing.toTypedArray())
    }
    // Camera turned on during the call: permission first, if missing.
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) calls.setCamera(true) else Toast.makeText(context, R.string.call_camera_needed, Toast.LENGTH_LONG).show()
    }
    val toggleCamera: (Boolean) -> Unit = { on ->
        if (!on || granted(Manifest.permission.CAMERA)) calls.setCamera(on) else cameraPermission.launch(Manifest.permission.CAMERA)
    }
    // "Answer" tapped in the notification: answer as soon as the screen is open.
    val answerRequested by calls.answerRequested.collectAsStateWithLifecycle()
    LaunchedEffect(answerRequested, state is CallState.Incoming) {
        val s = state
        if (answerRequested && s is CallState.Incoming) {
            calls.answerRequested.value = false
            accept(s.video)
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
    CallScreen(state, contact, muted, speaker, headset, calls, accept, toggleCamera)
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
    onAccept: (withCamera: Boolean) -> Unit,
    onToggleCamera: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val video = state is CallState.Active && state.video
    val cameraOn by calls.cameraOn.collectAsStateWithLifecycle()
    val sending by calls.cameraSending.collectAsStateWithLifecycle()
    val remoteCamera by calls.remoteCamera.collectAsStateWithLifecycle()
    val remoteFormat by calls.remoteVideo.collectAsStateWithLifecycle()
    // The contact's picture is on screen: name and controls go over it.
    val showRemote = video && remoteCamera && remoteFormat != null
    val hasCamera = remember { CallVideo.hasCamera(context) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0B3B33), Color(0xFF0E1A20))))
            // Touches don't pass through to the app below.
            .clickable(enabled = true, indication = null, interactionSource = null) { },
    ) {
        if (video && remoteCamera) {
            RemoteVideo(calls, remoteFormat, Modifier.fillMaxSize())
            if (showRemote) {
                // Light shading at the top and bottom so the text and buttons stay readable.
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.45f), 0.25f to Color.Transparent,
                            0.7f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.55f),
                        )
                    )
                )
            }
        }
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
            if (showRemote) {
                // Video on screen: only the name and the duration, small, at the top.
                Text(
                    contact?.name.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(statusText(state), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium)
            } else {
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
            }
            Spacer(Modifier.weight(1f))
            when (state) {
                is CallState.Incoming -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallButton(KumoIcons.Phone, stringResource(R.string.call_decline), Color(0xFFE5484D), rotate = true) { calls.decline() }
                    if (state.video) {
                        CallButton(KumoIcons.Phone, stringResource(R.string.call_voice_only), Color.White.copy(alpha = 0.15f)) { onAccept(false) }
                        CallButton(KumoIcons.Video, stringResource(R.string.call_accept), Color(0xFF00A884)) { onAccept(true) }
                    } else {
                        CallButton(KumoIcons.Phone, stringResource(R.string.call_accept), Color(0xFF00A884)) { onAccept(false) }
                    }
                }
                is CallState.Active, is CallState.Outgoing -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    // Video call: five buttons, a bit smaller to fit.
                    val size = if (video) 60.dp else 72.dp
                    CallButton(if (muted) KumoIcons.MicOff else KumoIcons.Mic, stringResource(R.string.call_mute), toggleColor(muted), selected = muted, size = size) { calls.setMuted(!muted) }
                    if (video && hasCamera) {
                        CallButton(if (cameraOn) KumoIcons.Video else KumoIcons.VideoOff, stringResource(R.string.call_camera), toggleColor(cameraOn), selected = cameraOn, size = size) { onToggleCamera(!cameraOn) }
                    }
                    CallButton(KumoIcons.Phone, stringResource(R.string.call_hangup), Color(0xFFE5484D), rotate = true, size = size) { calls.hangUp() }
                    if (video && cameraOn) {
                        CallButton(KumoIcons.CameraSwitch, stringResource(R.string.call_switch_camera), toggleColor(false), size = size) { calls.switchCamera() }
                    }
                    CallButton(KumoIcons.Speaker, stringResource(R.string.call_speaker), toggleColor(speaker), selected = speaker, size = size) { calls.setSpeaker(!speaker) }
                }
                else -> Spacer(Modifier.height(96.dp))
            }
            Spacer(Modifier.height(24.dp))
        }
        // My camera, small, in the top corner (as long as it is really sending).
        if (video && sending) {
            LocalPreview(
                calls,
                Modifier
                    .align(Alignment.TopEnd)
                    .safeDrawingPadding()
                    .padding(top = 56.dp, end = 16.dp)
                    .size(width = 104.dp, height = 148.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black),
            )
        }
    }
}

/** The contact's video, drawn by the hardware decoder straight onto a TextureView. */
@Composable
private fun RemoteVideo(calls: CallManager, format: VideoFormat?, modifier: Modifier) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        val s = Surface(st)
                        surface = s
                        calls.setRemoteSurface(s)
                        fitVideo(this@apply, tag as? VideoFormat)
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                        fitVideo(this@apply, tag as? VideoFormat)
                    }
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        // The decoder lets go of the surface before it is destroyed.
                        calls.setRemoteSurface(null)
                        surface?.release()
                        surface = null
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        update = { tv ->
            tv.tag = format
            fitVideo(tv, format)
        },
        modifier = modifier,
    )
}

/**
 * The decoder fills the whole view: here it is turned upright and scaled keeping its proportions,
 * filling the screen (edges trimmed) when the picture has the same orientation as the screen,
 * whole (black bands) otherwise.
 */
private fun fitVideo(tv: TextureView, f: VideoFormat?) {
    val vw = tv.width.toFloat()
    val vh = tv.height.toFloat()
    if (f == null || vw <= 0f || vh <= 0f) return
    val upright = f.rotation % 180 == 0
    val cw = (if (upright) f.width else f.height).toFloat()
    val ch = (if (upright) f.height else f.width).toFloat()
    val cx = vw / 2
    val cy = vh / 2
    val m = Matrix()
    m.setScale(f.width / vw, f.height / vh, cx, cy)
    m.postRotate(f.rotation.toFloat(), cx, cy)
    val sameShape = (cw >= ch) == (vw >= vh)
    val s = if (sameShape) maxOf(vw / cw, vh / ch) else minOf(vw / cw, vh / ch)
    m.postScale(s, s, cx, cy)
    tv.setTransform(m)
}

/** Preview of my camera (CameraX; mirrored for the front camera, as in a mirror). */
@Composable
private fun LocalPreview(calls: CallManager, modifier: Modifier) {
    AndroidView(
        factory = { ctx ->
            PreviewView(ctx).apply {
                // TextureView inside: it can be clipped with rounded corners and sits above the
                // contact's video.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
                calls.setLocalPreview(surfaceProvider)
            }
        },
        onRelease = { calls.setLocalPreview(null) },
        modifier = modifier,
    )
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
    size: androidx.compose.ui.unit.Dp = 72.dp,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(size)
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
                modifier = Modifier.size(size * 4 / 9).then(if (rotate) Modifier.rotate(135f) else Modifier),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun statusText(state: CallState): String = when (state) {
    is CallState.Outgoing -> stringResource(if (state.ringing) R.string.call_ringing else R.string.call_connecting)
    is CallState.Incoming -> stringResource(if (state.video) R.string.call_incoming_video else R.string.call_incoming)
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
