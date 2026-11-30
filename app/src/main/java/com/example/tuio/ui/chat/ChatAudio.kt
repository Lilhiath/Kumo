package com.example.tuio.ui.chat

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.PowerManager
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.example.tuio.data.AttachmentStore
import com.example.tuio.ui.theme.Accent
import com.example.tuio.ui.theme.TextPrimary
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

// ============================================================================ Registrazione

/**
 * Voice message recorder (mono AAC at 48 kbit/s: about 360 KB per minute).
 * The plaintext file exists only while recording, in a private app folder: as soon as it is done
 * it is encrypted into storage and deleted.
 */
class VoiceRecorder(private val context: Context, private val newFile: () -> File) {
    var recording by mutableStateOf(false); private set
    var elapsedMs by mutableLongStateOf(0L); private set
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    fun start(): Boolean = runCatching {
        val f = newFile()
        recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioChannels(1)
            setAudioSamplingRate(44_100)
            setAudioEncodingBitRate(48_000)
            setMaxDuration(MAX_DURATION_MS)
            setOutputFile(f.absolutePath)
            prepare()
            start()
        }
        file = f
        startedAt = System.currentTimeMillis()
        elapsedMs = 0
        recording = true
        true
    }.getOrElse {
        Log.e(TAG, "Avvio registrazione fallito", it)
        release()
        file?.delete()
        false
    }

    fun tick() {
        if (recording) elapsedMs = System.currentTimeMillis() - startedAt
    }

    /** Stops and returns the file, or null if too short/invalid (in which case it is deleted). */
    fun stop(): File? {
        val f = file
        val ok = runCatching { recorder?.stop() }.isSuccess && elapsedMs >= MIN_DURATION_MS
        release()
        return if (ok && f != null && f.length() > 0) f else { f?.delete(); null }
    }

    fun cancel() {
        runCatching { recorder?.stop() }
        release()
        file?.delete()
    }

    private fun release() {
        runCatching { recorder?.release() }
        recorder = null
        file = null
        recording = false
    }

    companion object {
        const val MAX_DURATION_MS = 15 * 60 * 1000
        const val MIN_DURATION_MS = 700L
        private const val TAG = "TuIoVoice"
    }
}

// ============================================================================ Riproduzione

/**
 * Chat voice-note player: one at a time, decrypted on the fly from storage (no plaintext copy on
 * disk), with 1x / 1.5x / 2x speed as in other apps.
 */
@OptIn(UnstableApi::class)
class ChatAudioController(private val context: Context, internal val store: AttachmentStore) {
    var playingKey by mutableStateOf<String?>(null); private set
    var isPlaying by mutableStateOf(false); private set
    var position by mutableLongStateOf(0L); private set
    var duration by mutableLongStateOf(0L); private set
    var speed by mutableFloatStateOf(1f); private set
    /** Error message (string resource), null = no error. */
    var error by mutableStateOf<Int?>(null); private set
    /** The voice note plays through the earpiece (phone at the ear) instead of the speaker. */
    var atEar by mutableStateOf(false); private set
    private var player: ExoPlayer? = null

    /** New speed chosen by the user: to be saved (it stays for all voice notes, later too). */
    var onSpeedChanged: ((Float) -> Unit)? = null

    /**
     * Voice note to play right after this one (null = stop): the next one in the chat only if it is
     * adjacent, with no other messages in between. Set by the chat.
     */
    var nextAfter: ((String) -> String?)? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** All'orecchio: capsula + schermo spento; lontano: vivavoce. */
    private val ear = EarpieceRouter(context) { near ->
        atEar = near
        player?.let { p ->
            // ExoPlayer handles audio focus by itself only for "media" audio (speaker).
            p.setAudioAttributes(audioAttributes(near), !near)
            // Bringing the phone close loses the last moment: rewind slightly.
            if (near) p.seekTo((p.currentPosition - EAR_REWIND_MS).coerceAtLeast(0))
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = updateEar()

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) {
                // Finished: the next voice note starts if adjacent to this one, otherwise go back
                // to the start, paused. The switch happens outside the player's callback.
                val next = playingKey?.let { nextAfter?.invoke(it) }
                if (next != null) {
                    main.post { advanceTo(next) }
                    return
                }
                player?.run { pause(); seekTo(0) }
            }
            updateEar()
        }

        override fun onPlayerError(e: PlaybackException) {
            Log.e("TuIoVoice", "Errore riproduzione vocale (${e.errorCodeName})", e)
            error = com.example.tuio.R.string.voice_error_play
        }
    }

    /**
     * Sensor on only while the user wants to listen (play, not paused and not finished). isPlaying
     * is NOT followed: when switching audio output the player stops for an instant, and turning the
     * sensor off at that moment would bounce earpiece/speaker forever.
     */
    private fun updateEar() {
        val p = player
        val listening = p != null && p.playWhenReady &&
            p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE
        if (listening) ear.start() else ear.stop()
    }

    fun toggle(key: String) {
        if (playingKey == key) {
            player?.let { if (it.isPlaying) it.pause() else it.play() }
            return
        }
        stop()
        error = null
        startPlayback(key)
    }

    /**
     * Moves to the next voice note without stopping the proximity sensor: if the phone is at the
     * ear, the next one also plays through the earpiece.
     */
    private fun advanceTo(key: String) {
        player?.run { removeListener(listener); release() }
        player = null
        position = 0
        duration = 0
        error = null
        startPlayback(key)
    }

    private fun startPlayback(key: String) {
        playingKey = key
        player = ExoPlayer.Builder(context)
            // Automatic pause if a call arrives or other audio starts.
            .setAudioAttributes(audioAttributes(ear.atEar), !ear.atEar)
            .setHandleAudioBecomingNoisy(true) // pause if headphones are unplugged
            .build().apply {
                addListener(listener)
                setMediaSource(
                    ProgressiveMediaSource.Factory { EncryptedFileDataSource(store, key) }
                        .createMediaSource(MediaItem.fromUri("tuio-local://audio/$key"))
                )
                setPlaybackSpeed(speed)
                prepare()
                playWhenReady = true
            }
    }

    /** 1x → 1.5x → 2x → 1x. The chosen speed stays for all voice notes. */
    fun cycleSpeed() {
        speed = when (speed) {
            1f -> 1.5f
            1.5f -> 2f
            else -> 1f
        }
        player?.setPlaybackSpeed(speed)
        onSpeedChanged?.invoke(speed)
    }

    /** Speed saved last time (only the button's values). */
    fun restoreSpeed(saved: Float) {
        if (saved != 1f && saved != 1.5f && saved != 2f) return
        speed = saved
        player?.setPlaybackSpeed(saved)
    }

    fun seekTo(fraction: Float) {
        val p = player ?: return
        if (duration > 0) p.seekTo((duration * fraction).toLong())
    }

    fun pause() = player?.pause()

    fun stop() {
        main.removeCallbacksAndMessages(null)
        ear.stop()
        player?.run { removeListener(listener); release() }
        player = null
        playingKey = null
        isPlaying = false
        position = 0
        duration = 0
    }

    fun updateProgress() {
        player?.let {
            position = it.currentPosition.coerceAtLeast(0)
            duration = it.duration.takeIf { d -> d > 0 } ?: duration
        }
    }
}

/** Speaker = "media" audio; at the ear = "call" audio, which Android routes to the earpiece. */
@OptIn(UnstableApi::class)
private fun audioAttributes(atEar: Boolean): AudioAttributes =
    AudioAttributes.Builder()
        .setUsage(if (atEar) C.USAGE_VOICE_COMMUNICATION else C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
        .build()

private const val EAR_REWIND_MS = 1_500L

/**
 * Voice notes at the ear, as in other apps: while a voice note plays the proximity sensor decides
 * where the audio goes. Phone at the ear → earpiece (as in a call) and screen off, so the cheek
 * touches nothing; away → speaker. With headphones or earbuds connected nothing changes (the
 * audio stays with them).
 */
private class EarpieceRouter(context: Context, private val onChange: (Boolean) -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val proximity: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val screenOff: PowerManager.WakeLock? = context.getSystemService(PowerManager::class.java)
        ?.takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
        ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "kumo:voice-at-ear")
    private var listening = false
    var atEar = false; private set

    fun start() {
        if (listening || proximity == null || sensors == null) return
        listening = true
        sensors.registerListener(this, proximity, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() {
        if (!listening) return
        listening = false
        sensors?.unregisterListener(this)
        setEar(false)
    }

    override fun onSensorChanged(event: SensorEvent) {
        // Many sensors only report "near" (0) or "far" (= maximum range).
        val near = event.values[0] < minOf(event.sensor.maximumRange, NEAR_CM)
        setEar(near && !headsetConnected())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun setEar(ear: Boolean) {
        if (ear == atEar || audio == null) return
        atEar = ear
        runCatching {
            if (ear) {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= 31) {
                    audio.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                        ?.let(audio::setCommunicationDevice)
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = false
                }
                screenOff?.takeIf { !it.isHeld }?.acquire(MAX_EAR_MS)
            } else {
                if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice()
                audio.mode = AudioManager.MODE_NORMAL
                screenOff?.takeIf { it.isHeld }?.release()
            }
        }.onFailure { Log.w("TuIoVoice", "Cambio uscita audio non riuscito", it) }
        onChange(ear)
    }

    private fun headsetConnected(): Boolean = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any {
        it.type in HEADSETS || (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
    } == true

    private companion object {
        const val NEAR_CM = 3f
        /** Safety: the screen does not stay off beyond the maximum length of a voice note. */
        const val MAX_EAR_MS = 16 * 60 * 1000L
        val HEADSETS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
        )
    }
}

@Composable
fun rememberChatAudioController(store: AttachmentStore): ChatAudioController {
    val context = LocalContext.current
    val controller = remember { ChatAudioController(context.applicationContext, store) }
    // The chosen speed stays saved: the next voice notes (also in other chats) start with it.
    val container = com.example.tuio.ui.components.appContainer()
    LaunchedEffect(controller) { controller.restoreSpeed(container.settings.voiceSpeed.first()) }
    controller.onSpeedChanged = { s -> container.appScope.launch { container.settings.setVoiceSpeed(s) } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        // Leaving the app stops the voice note, but NOT when the screen turns off because the
        // phone is at the ear (on some phones this also pauses the app).
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE && !controller.atEar) controller.pause() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.stop()
        }
    }
    LaunchedEffect(controller.playingKey) {
        while (controller.playingKey != null) {
            controller.updateProgress()
            delay(200)
        }
    }
    return controller
}

/** Reads the duration of an encrypted voice note without decrypting it to disk. */
internal class EncryptedMediaDataSource(store: AttachmentStore, key: String) : MediaDataSource() {
    private val channel = store.openSeekable(key)

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= channel.size()) return -1
        channel.position(position)
        return channel.read(ByteBuffer.wrap(buffer, offset, size))
    }

    override fun getSize(): Long = channel.size()

    override fun close() = channel.close()
}

private suspend fun voiceDuration(store: AttachmentStore, key: String): Long? = withContext(Dispatchers.IO) {
    runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(EncryptedMediaDataSource(store, key))
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } finally {
            retriever.release()
        }
    }.getOrNull()
}

/** Voice note bubble: ▶/❚❚, draggable progress bar, duration and speed. */
@Composable
fun VoiceMessage(controller: ChatAudioController, key: String) {
    val active = controller.playingKey == key
    val knownDuration by produceState<Long?>(null, key) { value = voiceDuration(controller.store, key) }
    val total = if (active && controller.duration > 0) controller.duration else knownDuration ?: 0L
    val fraction = if (active && total > 0) (controller.position.toFloat() / total).coerceIn(0f, 1f) else 0f

    // Compact: ▶ | thin bar + duration | speed, all on one row.
    Row(Modifier.width(VOICE_WIDTH), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(Accent).clickable { controller.toggle(key) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (active && controller.isPlaying) "❚❚" else "▶",
                color = MaterialTheme.colorScheme.onPrimary,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            SeekBar(fraction = fraction, enabled = active, onSeek = controller::seekTo)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (active && controller.position > 0) formatClock(controller.position) else formatClock(total),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                if (active) controller.error?.let {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        androidx.compose.ui.res.stringResource(it),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                    )
                }
            }
        }
        // Speed: tap to cycle 1x → 1.5x → 2x.
        Box(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black.copy(alpha = 0.25f))
                .clickable { controller.cycleSpeed() }
                .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            Text(speedLabel(controller.speed), color = TextPrimary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
    }
}

/** Width of the voice note bubble. */
val VOICE_WIDTH = 220.dp

/** Thin progress bar: tap or drag to seek within the voice note. */
@Composable
private fun SeekBar(fraction: Float, enabled: Boolean, onSeek: (Float) -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(20.dp)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { onSeek((it.x / size.width).coerceIn(0f, 1f)) }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures { change, _ -> onSeek((change.position.x / size.width).coerceIn(0f, 1f)) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(TextSecondary.copy(alpha = 0.4f)))
        Box(Modifier.fillMaxWidth(fraction).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Accent))
        // Dot at the current position.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .offset(x = (maxWidth - 10.dp) * fraction)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(Accent)
            )
        }
    }
}

private fun speedLabel(speed: Float) = when (speed) {
    1.5f -> "1.5x"
    2f -> "2x"
    else -> "1x"
}

fun formatClock(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
