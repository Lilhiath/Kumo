package com.example.tuio.ui.chat

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.PlaybackException
import android.util.Log
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.media3.common.C
import androidx.compose.ui.platform.LocalView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import androidx.compose.foundation.layout.aspectRatio
import com.example.tuio.data.AttachmentStore
import com.example.tuio.ui.theme.Accent
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Media3 DataSource that reads the video from encrypted storage decrypting it on the fly, with
 * seek support. The plaintext video exists only in memory, in pieces, during playback.
 */
@OptIn(UnstableApi::class)
internal class EncryptedFileDataSource(
    private val store: AttachmentStore,
    private val key: String,
) : BaseDataSource(false) {
    private var channel: SeekableByteChannel? = null
    private var uri: Uri? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val ch = store.openSeekable(key)
        ch.position(dataSpec.position)
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else ch.size() - dataSpec.position
        channel = ch
        uri = dataSpec.uri
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = channel!!.read(ByteBuffer.wrap(buffer, offset, minOf(length.toLong(), remaining).toInt()))
        if (n < 0) return C.RESULT_END_OF_INPUT
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { channel?.close() }
        channel = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

/**
 * A single player per chat: one video at a time, first in the bubble and, on request, full
 * screen, keeping the playback position.
 */
@OptIn(UnstableApi::class)
class ChatVideoController(
    private val context: Context,
    private val store: AttachmentStore,
    /** Full screen only (e.g. Media gallery): no bubble player to return to. */
    val fullscreenOnly: Boolean = false,
) {
    /** "Play in another app" (receives the video key). null = button hidden. */
    var onOpenExternal: ((String) -> Unit)? = null
    var playingKey by mutableStateOf<String?>(null); private set
    var fullscreen by mutableStateOf(false)
    var isPlaying by mutableStateOf(false); private set
    var aspect by mutableFloatStateOf(16f / 9f); private set
    var position by mutableLongStateOf(0L); private set
    var duration by mutableLongStateOf(0L); private set
    var buffering by mutableStateOf(false); private set
    /** Error message (string resource), null = no error. */
    var error by mutableStateOf<Int?>(null); private set
    var player by mutableStateOf<ExoPlayer?>(null); private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var usingFallback = false
    private var fallbackFile: File? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlayerError(e: PlaybackException) {
            Log.e(TAG, "Errore di riproduzione (${e.errorCodeName}), ripiego: $usingFallback", e)
            val key = playingKey ?: return
            if (!usingFallback) playFromDecryptedCopy(key)
            else {
                buffering = false
                error = com.example.tuio.R.string.video_error_unsupported
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            buffering = state == Player.STATE_BUFFERING
            // At the end the video goes back to the start, paused (like other messaging apps).
            if (state == Player.STATE_ENDED) player?.run { pause(); seekTo(0) }
        }
    }

    private fun newPlayer(): ExoPlayer = ExoPlayer.Builder(context)
        // Audio focus: automatic pause if a call arrives or another app plays audio.
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build()
        .also { it.addListener(listener) }

    /** Starts the video: first as decrypted streaming from encrypted storage (no copy on disk). */
    fun play(key: String) {
        if (playingKey == key && error == null) { player?.play(); return }
        stop()
        aspect = 16f / 9f
        buffering = true
        playingKey = key
        val source = ProgressiveMediaSource.Factory { EncryptedFileDataSource(store, key) }
            .createMediaSource(MediaItem.fromUri("tuio-local://video/$key"))
        player = newPlayer().apply {
            setMediaSource(source)
            prepare()
            playWhenReady = true
        }
    }

    /**
     * Fallback if streaming fails: decrypts into a temporary copy PRIVATE to the app and plays it as
     * a normal file. The copy is deleted when the video closes.
     */
    private fun playFromDecryptedCopy(key: String) {
        usingFallback = true
        buffering = true
        scope.launch {
            val file = runCatching { withContext(Dispatchers.IO) { store.decryptForPlayback(key) } }
                .onFailure { Log.e(TAG, "Decifratura video fallita", it) }
                .getOrNull()
            if (playingKey != key) { file?.delete(); return@launch }
            if (file == null) {
                buffering = false
                error = com.example.tuio.R.string.video_error_damaged
                return@launch
            }
            fallbackFile = file
            player?.run { removeListener(listener); release() }
            player = newPlayer().apply {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                prepare()
                playWhenReady = true
            }
        }
    }

    /** Starts the video directly full screen, inside Kumo. */
    fun playFullscreen(key: String) {
        play(key)
        fullscreen = true
    }

    /** Leaves full screen: back to the bubble or, if there is none (gallery), closes the video. */
    fun exitFullscreen() {
        if (fullscreenOnly) stop() else fullscreen = false
    }

    fun togglePause() {
        player?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    fun pause() = player?.pause()

    /** Stops and closes the video (also from full screen). */
    fun stop() {
        player?.run { removeListener(listener); release() }
        player = null
        playingKey = null
        fullscreen = false
        isPlaying = false
        buffering = false
        error = null
        position = 0
        duration = 0
        usingFallback = false
        fallbackFile?.let { f -> scope.launch(Dispatchers.IO) { f.delete() } }
        fallbackFile = null
    }

    private companion object {
        const val TAG = "TuIoVideo"
    }

    fun updateProgress() {
        player?.let {
            position = it.currentPosition.coerceAtLeast(0)
            duration = it.duration.takeIf { d -> d > 0 } ?: 0
        }
    }
}

@Composable
fun rememberChatVideoController(store: AttachmentStore, fullscreenOnly: Boolean = false): ChatVideoController {
    val context = LocalContext.current
    val controller = remember { ChatVideoController(context.applicationContext, store, fullscreenOnly) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        // App in background → pausa; chat chiusa → lettore rilasciato.
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) controller.pause() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.stop()
        }
    }
    // Progress bar updates while a video is active.
    LaunchedEffect(controller.playingKey) {
        while (controller.playingKey != null) {
            controller.updateProgress()
            delay(250)
        }
    }
    FullscreenVideo(controller)
    return controller
}

/**
 * Video surface with the video's real aspect ratio, centered (black bars if needed).
 * TextureView instead of SurfaceView: respects rounded corners and list scrolling.
 */
@OptIn(UnstableApi::class)
@Composable
private fun VideoSurface(controller: ChatVideoController, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        PlayerSurface(
            player = controller.player,
            surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
            modifier = Modifier.aspectRatio(controller.aspect, matchHeightConstraintsFirst = controller.aspect < 1f),
        )
    }
}

/**
 * Video inside the bubble. Tap to start it; while active, tap the video to show the controls:
 * pause/resume, ✕ stop, ⛶ full screen.
 */
@Composable
fun InlineVideo(
    controller: ChatVideoController,
    key: String,
    sizeLabel: String,
    width: Dp = 250.dp,
    onLongPress: () -> Unit = {},
) {
    val active = controller.playingKey == key
    val height = if (active) (width / controller.aspect).coerceIn(140.dp, 360.dp) else 150.dp
    var showControls by remember(key) { mutableStateOf(false) }

    Box(
        Modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        when {
            !active -> {
                Box(
                    Modifier.fillMaxSize().combinedClickable(
                        // Tap = full-screen video inside Kumo (⤡ to return to the bubble).
                        onClick = { controller.playFullscreen(key); showControls = false },
                        onLongClick = onLongPress,
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    RoundIcon("▶", 56.dp)
                    Text(
                        sizeLabel,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                    )
                }
            }
            controller.fullscreen -> Text(
                androidx.compose.ui.res.stringResource(com.example.tuio.R.string.video_fullscreen),
                color = Color.White, style = MaterialTheme.typography.labelMedium,
            )
            controller.error != null -> Box(Modifier.fillMaxSize().clickable { controller.stop() }, contentAlignment = Alignment.Center) {
                Text(
                    androidx.compose.ui.res.stringResource(controller.error!!) + "\n" +
                        androidx.compose.ui.res.stringResource(com.example.tuio.R.string.video_tap_to_close),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp),
                )
            }
            else -> {
                VideoSurface(controller, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().clickable { showControls = !showControls })
                if (controller.buffering) CircularProgressIndicator(color = Accent)
                else if (showControls || !controller.isPlaying) {
                    VideoControls(
                        controller = controller,
                        compact = true,
                        onClose = { controller.stop() },
                        onToggleFullscreen = { controller.fullscreen = true; showControls = false },
                    )
                }
            }
        }
    }
}

/** Full screen: same player, same position. ✕ closes, ⤡ (or Back) returns to the chat. */
@Composable
private fun FullscreenVideo(controller: ChatVideoController) {
    if (!controller.fullscreen || controller.playingKey == null) return
    var showControls by remember { mutableStateOf(true) }
    Dialog(
        onDismissRequest = { controller.exitFullscreen() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SecureDialogWindow()
        BackHandler { controller.exitFullscreen() }
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true // no screen timeout while watching
            onDispose { view.keepScreenOn = false }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            VideoSurface(controller, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().clickable { showControls = !showControls })
            if (showControls || !controller.isPlaying) {
                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                    VideoControls(
                        controller = controller,
                        compact = false,
                        onClose = { controller.stop() },
                        onToggleFullscreen = if (controller.fullscreenOnly) null else ({ controller.fullscreen = false }),
                        onOpenExternal = controller.onOpenExternal?.let { open ->
                            {
                                val key = controller.playingKey
                                controller.pause()
                                if (key != null) open(key)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BoxScope.VideoControls(
    controller: ChatVideoController,
    compact: Boolean,
    onClose: () -> Unit,
    onToggleFullscreen: (() -> Unit)?,
    onOpenExternal: (() -> Unit)? = null,
) {
    val big = if (compact) 52.dp else 72.dp
    val small = if (compact) 36.dp else 48.dp
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))

    // Ferma / chiudi
    RoundIcon("✕", small, Modifier.align(Alignment.TopStart).padding(8.dp).clickable(onClick = onClose),
        label = androidx.compose.ui.res.stringResource(com.example.tuio.R.string.action_close))
    // Play in another app (full screen only)
    if (onOpenExternal != null) {
        Text(
            "↗ " + androidx.compose.ui.res.stringResource(com.example.tuio.R.string.viewer_play_external),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onOpenExternal)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    // Pausa / riprendi
    RoundIcon(
        if (controller.isPlaying) "❚❚" else "▶",
        big,
        Modifier.align(Alignment.Center).clickable { controller.togglePause() },
        label = androidx.compose.ui.res.stringResource(
            if (controller.isPlaying) com.example.tuio.R.string.a11y_pause else com.example.tuio.R.string.a11y_play
        ),
    )
    // Progress bar + full screen / shrink
    Row(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            formatTime(controller.position) + if (controller.duration > 0) " / " + formatTime(controller.duration) else "",
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
        )
        Spacer(Modifier.width(8.dp))
        LinearProgressIndicator(
            progress = { if (controller.duration > 0) (controller.position.toFloat() / controller.duration).coerceIn(0f, 1f) else 0f },
            color = Accent,
            trackColor = Color.White.copy(alpha = 0.3f),
            modifier = Modifier.weight(1f).height(3.dp),
        )
        if (onToggleFullscreen != null) {
            Spacer(Modifier.width(8.dp))
            RoundIcon(
                if (controller.fullscreen) "⤡" else "⛶", small, Modifier.clickable(onClick = onToggleFullscreen),
                label = androidx.compose.ui.res.stringResource(
                    if (controller.fullscreen) com.example.tuio.R.string.a11y_exit_fullscreen else com.example.tuio.R.string.a11y_fullscreen
                ),
            )
        }
    }
}

@Composable
private fun RoundIcon(symbol: String, size: Dp, modifier: Modifier = Modifier, label: String? = null) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.55f))
            // TalkBack reads the action ("Pause"), not the drawn symbol.
            .then(
                if (label != null) Modifier.clearAndSetSemantics {
                    contentDescription = label
                    role = androidx.compose.ui.semantics.Role.Button
                } else Modifier
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            symbol,
            color = Color.White,
            style = if (size >= 52.dp) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
        )
    }
}

private fun formatTime(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
