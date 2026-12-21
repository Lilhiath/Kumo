package app.kumo.desktop.account

import app.kumo.desktop.t

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine

/**
 * Records a voice note from the microphone, only between [start] and [finish]/[cancel] (the
 * microphone is opened on start and closed right after). The sound is encoded to Opus in memory
 * as it arrives: no raw audio and no temporary file ever reach the disk; [finish] hands the
 * encoded note to the encrypted store.
 */
object VoiceRecorder {
    sealed interface State {
        data object Idle : State
        /** [level] 0..1 of the last 20 ms, for the meter; [seconds] recorded so far. */
        data class Recording(val seconds: Int, val level: Float) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Notes longer than this stop by themselves (the player's limit is 30 minutes). */
    const val MAX_SECONDS = 15 * 60
    private const val MIN_SAMPLES = OggOpus.RATE / 2

    private class Session(val line: TargetDataLine) {
        @Volatile var stopped = false
        @Volatile var discard = false
        val writer = OggOpus.Writer()
        var thread: Thread? = null
    }

    @Volatile private var current: Session? = null

    @Synchronized
    fun start() {
        if (current != null) return
        val format = AudioFormat(OggOpus.RATE.toFloat(), 16, 1, true, false)
        val line = runCatching { AudioSystem.getTargetDataLine(format).apply { open(format, OggOpus.FRAME * 2 * 10); start() } }.getOrElse {
            _state.value = State.Failed(t("Microfono non disponibile"))
            return
        }
        val s = Session(line)
        current = s
        _state.value = State.Recording(0, 0f)
        s.thread = Thread.ofPlatform().daemon().name("kumo-recorder").start { record(s) }
    }

    private fun record(s: Session) {
        val buf = ByteArray(OggOpus.FRAME * 2)
        val pcm = ShortArray(OggOpus.FRAME)
        try {
            while (!s.stopped) {
                var got = 0
                while (got < buf.size && !s.stopped) {
                    val n = s.line.read(buf, got, buf.size - got)
                    if (n <= 0) break
                    got += n
                }
                if (got < buf.size) break
                var peak = 0
                for (i in 0 until OggOpus.FRAME) {
                    val v = ((buf[2 * i + 1].toInt() shl 8) or (buf[2 * i].toInt() and 0xFF)).toShort()
                    pcm[i] = v
                    peak = maxOf(peak, kotlin.math.abs(v.toInt()))
                }
                s.writer.frame(pcm)
                val seconds = (s.writer.samples / OggOpus.RATE).toInt()
                if (current === s) _state.value = State.Recording(seconds, peak / 32768f)
                if (seconds >= MAX_SECONDS) break
            }
        } catch (_: Throwable) {
            s.discard = true
            if (current === s) _state.value = State.Failed(t("Registrazione non riuscita"))
        } finally {
            buf.fill(0); pcm.fill(0)
            runCatching { s.line.stop(); s.line.close() }
        }
    }

    /** Stops and returns the encoded note (Ogg Opus), or null if too short or failed. */
    fun finish(): ByteArray? {
        val s = synchronized(this) { current?.also { current = null } } ?: return null
        s.stopped = true
        runCatching { s.line.stop(); s.line.close() }
        s.thread?.join(2_000)
        val failed = s.discard
        if (_state.value !is State.Failed) _state.value = State.Idle
        if (failed || s.writer.samples < MIN_SAMPLES) return null
        return s.writer.finish()
    }

    /** Stops and throws the recording away. */
    fun cancel() {
        val s = synchronized(this) { current?.also { current = null } }
        if (s != null) {
            s.stopped = true; s.discard = true
            runCatching { s.line.stop(); s.line.close() }
        }
        _state.value = State.Idle
    }

    fun clearError() { if (_state.value is State.Failed) _state.value = State.Idle }
}
