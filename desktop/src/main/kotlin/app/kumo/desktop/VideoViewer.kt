package app.kumo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.kumo.desktop.media.MediaSource
import app.kumo.desktop.media.Sandbox
import app.kumo.desktop.media.VideoPlayback
import app.kumo.desktop.tor.NativeTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Why videos can't be played on this computer, or null when they can. */
fun videoUnavailableReason(): String? =
    if (NativeTools.decoder() == null) t("Il lettore video non è incluso in questa versione di Kumo.") else Sandbox.unavailableReason()

/**
 * A video over the conversation, played by the sandboxed decoder ([VideoPlayback]). [open] gives
 * the plaintext (a decrypting reader or bytes in memory: never a file); null = not available.
 */
@Composable
fun VideoViewer(title: String, open: suspend () -> MediaSource?, onClose: () -> Unit) {
    var player by remember { mutableStateOf<VideoPlayback?>(null) }
    var error by remember { mutableStateOf(videoUnavailableReason()) }
    LaunchedEffect(Unit) {
        if (error != null) return@LaunchedEffect
        val src = runCatching { open() }.getOrNull()
        if (src == null) { error = t("Il video non è disponibile."); return@LaunchedEffect }
        val p = VideoPlayback(NativeTools.decoder()!!, src)
        player = p
        withContext(Dispatchers.IO) { p.open() }
    }
    DisposableEffect(Unit) { onDispose { player?.close() } }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(1000.dp).background(Color.Black, RoundedCornerShape(10.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                IconAction(DeskIcons.Close, t("Chiudi"), onClose, tint = Color.White)
            }
            val p = player
            val state = p?.state?.collectAsState()?.value
            val failed = error ?: (state as? VideoPlayback.Failed)?.message
            Box(Modifier.fillMaxWidth().height(560.dp), contentAlignment = Alignment.Center) {
                val frame = p?.frame?.collectAsState()?.value
                when {
                    failed != null -> Text(failed, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
                    frame != null -> Image(frame, contentDescription = title, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().height(560.dp))
                    state is VideoPlayback.Ready && !state.info.hasVideo -> IconLabel(t("🔊 Solo audio"), color = Color.White, iconSize = 22.dp)
                    else -> CircularProgressIndicator(color = Accent, modifier = Modifier.size(36.dp))
                }
            }
            if (p != null && failed == null) Controls(p)
        }
    }
}

@Composable
private fun Controls(p: VideoPlayback) {
    val state by p.state.collectAsState()
    val playing by p.playing.collectAsState()
    val pos by p.positionMs.collectAsState()
    val duration = (state as? VideoPlayback.Ready)?.info?.durationMs ?: 0L
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton({ p.toggle() }, enabled = state is VideoPlayback.Ready || state == VideoPlayback.Ended) {
            Ic(if (playing) DeskIcons.Pause else DeskIcons.Play, 24.dp, Color.White, contentDescription = if (playing) t("Pausa") else t("Riproduci"))
        }
        Spacer(Modifier.width(4.dp))
        val shown = dragging ?: if (duration > 0) (pos.toFloat() / duration).coerceIn(0f, 1f) else 0f
        Slider(
            value = shown,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { p.seek((it * duration).toLong()) }; dragging = null },
            enabled = duration > 0,
            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        val at = dragging?.let { (it * duration).toLong() } ?: pos
        Text("${clock(at)} / ${clock(duration)}", color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}

private fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
