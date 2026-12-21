package app.kumo.desktop.media

import app.kumo.desktop.t

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/**
 * Plays a video with the bundled FFmpeg run in the [Sandbox]: one process decodes the picture to
 * raw frames, another the sound to PCM, both reading the video from a pipe (decrypted in memory,
 * never written to disk). Kumo only shows the frames and plays the samples. Pause stops reading
 * (the pipes fill and the decoders wait); seeking restarts the decoders at the new position.
 */
class VideoPlayback(private val decoder: File, private val src: MediaSource) : Closeable {
    sealed interface State
    data object Loading : State
    data class Ready(val info: VideoInfo) : State
    data object Ended : State
    data class Failed(val message: String) : State

    private val _state = MutableStateFlow<State>(Loading)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame.asStateFlow()
    private val _position = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _position.asStateFlow()
    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private var plan: Mp4.Plan? = null
    private var session: Session? = null
    @Volatile private var closed = false

    /** Reads the container (in Kotlin) and starts playing from the beginning. Blocking: call off the UI thread. */
    fun open() {
        val p = try { Mp4.plan(src) } catch (_: Exception) { _state.value = Failed(UNSUPPORTED); return }
        if (!p.info.hasVideo && !p.info.hasAudio) { _state.value = Failed(UNSUPPORTED); return }
        plan = p
        _state.value = Ready(p.info)
        start(0, play = true)
    }

    @Synchronized fun toggle() {
        val p = plan ?: return
        if (_state.value == Ended) { _state.value = Ready(p.info); start(0, play = true); return }
        val s = session ?: return
        s.setPlaying(!_playing.value)
    }

    @Synchronized fun seek(ms: Long) {
        val p = plan ?: return
        val to = ms.coerceIn(0, maxOf(0, p.info.durationMs - 500))
        if (_state.value == Ended) _state.value = Ready(p.info)
        start(to, play = _playing.value || _state.value == Ended)
    }

    @Synchronized override fun close() {
        closed = true
        session?.stop()
        session = null
        _playing.value = false
        runCatching { src.close() }
    }

    @Synchronized private fun start(atMs: Long, play: Boolean) {
        if (closed) return
        session?.stop()
        _position.value = atMs
        session = Session(plan!!, atMs).also { it.begin(play) }
    }

    /** One run of the decoders from [atMs]. */
    private inner class Session(private val plan: Mp4.Plan, private val atMs: Long) {
        @Volatile var alive = true
        private val procs = mutableListOf<Sandbox.Proc>()
        private val sources = mutableListOf<MediaSource>()
        private val firstFrame = CountDownLatch(1)
        private val clock = Clock(atMs)
        @Volatile private var line: SourceDataLine? = null
        @Volatile private var videoDone = !plan.info.hasVideo
        @Volatile private var audioDone = !plan.info.hasAudio
        private val w = plan.info.outputSize().first
        private val h = plan.info.outputSize().second

        fun begin(play: Boolean) {
            _playing.value = play
            clock.running(false)
            val ss = if (atMs > 0) listOf("-ss", "%.3f".format(java.util.Locale.ROOT, atMs / 1000.0)) else emptyList()
            val input = listOf("-hide_banner", "-nostats", "-loglevel", "error") + ss + listOf("-f", "mov", "-i", "pipe:0")
            try {
                if (plan.info.hasVideo) {
                    val p = spawn(input + listOf("-map", "0:v:0", "-an", "-sn", "-dn",
                        "-vf", "fps=30,scale=$w:$h:flags=bilinear,format=bgra", "-pix_fmt", "bgra", "-f", "rawvideo", "pipe:1"))
                    thread("video") { videoLoop(p) }
                } else firstFrame.countDown()
                if (plan.info.hasAudio) {
                    val p = spawn(input + listOf("-map", "0:a:0", "-vn", "-sn", "-dn",
                        "-ac", "2", "-ar", "$RATE", "-acodec", "pcm_s16le", "-f", "s16le", "pipe:1"))
                    thread("audio") { audioLoop(p) }
                }
            } catch (_: Exception) {
                stop()
                _state.value = Failed(NO_DECODER)
            }
        }

        private fun spawn(args: List<String>): Sandbox.Proc {
            val p = Sandbox.start(decoder, args)
            procs += p
            val s = src.fork().also { sources += it }
            thread("feed") {
                try { Mp4.stream(s, plan, p.stdin) { !alive } } catch (_: Exception) { } finally { runCatching { p.stdin.close() } }
            }
            return p
        }

        fun setPlaying(on: Boolean) {
            _playing.value = on
            if (firstFrame.count == 0L) clock.running(on)
            line?.let { if (on) it.start() else it.stop() }
        }

        fun stop() {
            alive = false
            line?.let { runCatching { it.stop(); it.flush(); it.close() } }
            procs.forEach { it.kill() }
            sources.forEach { if (it !== src) runCatching { it.close() } }
        }

        private fun videoLoop(p: Sandbox.Proc) {
            val size = w * h * 4
            val buf = ByteArray(size)
            val ring = ArrayDeque<Bitmap>()
            var i = 0L
            try {
                while (alive) {
                    if (!readFully(p.stdout, buf)) break
                    val t = atMs + i * 1000 / FPS
                    if (i == 0L) {
                        publish(buf, ring)
                        firstFrame.countDown()
                        clock.running(_playing.value)
                    } else {
                        while (alive) {
                            if (!_playing.value) { Thread.sleep(20); continue }
                            val now = clock.now()
                            if (now >= t - 4) break
                            Thread.sleep((t - now).coerceIn(1, 20))
                        }
                        if (!alive) break
                        if (clock.now() - t < LATE_MS) publish(buf, ring)
                    }
                    _position.value = t
                    i++
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
            firstFrame.countDown()
            if (!alive) return
            if (i == 0L && p.waitFor(2000) != 0) { alive = false; stop(); _state.value = Failed(UNSUPPORTED); return }
            videoDone = true
            finishIfDone()
        }

        private fun publish(buf: ByteArray, ring: ArrayDeque<Bitmap>) {
            val bmp = Bitmap()
            bmp.allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            bmp.installPixels(buf)
            bmp.setImmutable()
            _frame.value = bmp.asComposeImageBitmap()
            // A few frames back are still drawable; older ones are released now (native memory).
            ring.addLast(bmp)
            while (ring.size > 4) ring.removeFirst().close()
        }

        private fun audioLoop(p: Sandbox.Proc) {
            val format = AudioFormat(RATE.toFloat(), 16, 2, true, false)
            val chunk = ByteArray(RATE / 10 * 4) // 100 ms
            try {
                val l = AudioSystem.getSourceDataLine(format)
                l.open(format, RATE / 5 * 4)
                line = l
                firstFrame.await(5, TimeUnit.SECONDS)
                if (!alive) return
                clock.line = l
                if (_playing.value) l.start()
                while (alive) {
                    val n = readSome(p.stdout, chunk)
                    if (n <= 0) break
                    l.write(chunk, 0, n and 3.inv())
                }
                if (alive) l.drain()
            } catch (_: Exception) {
                // No audio device (or line busy): the picture goes on with the wall clock.
                p.kill()
            } finally {
                clock.audioFinished()
                line?.let { runCatching { it.close() } }
                line = null
            }
            if (!alive) return
            audioDone = true
            finishIfDone()
        }

        private fun finishIfDone() {
            if (!alive || !videoDone || !audioDone) return
            alive = false
            stop()
            _playing.value = false
            _state.value = Ended
        }

        private fun thread(name: String, body: () -> Unit) =
            Thread(body, "video-$name").apply { isDaemon = true; start() }
    }

    /** Audio drives the clock while there is sound; otherwise (or after it ends) the wall clock. */
    private class Clock(private val start: Long) {
        @Volatile var line: SourceDataLine? = null
        @Volatile private var audioOver = false
        private var acc = start
        private var from = -1L

        @Synchronized fun running(on: Boolean) {
            if (on && from < 0) from = System.nanoTime()
            if (!on && from >= 0) { acc += (System.nanoTime() - from) / 1_000_000; from = -1 }
        }

        fun now(): Long {
            val l = line
            if (l != null && !audioOver) return start + l.microsecondPosition / 1000
            return wall()
        }

        @Synchronized private fun wall() = acc + if (from >= 0) (System.nanoTime() - from) / 1_000_000 else 0

        @Synchronized fun audioFinished() {
            val l = line
            if (l != null && !audioOver) {
                val running = from >= 0
                acc = start + l.microsecondPosition / 1000
                from = if (running) System.nanoTime() else -1
            }
            audioOver = true
        }
    }

    companion object {
        const val FPS = 30
        const val RATE = 48_000
        private const val LATE_MS = 120
        val UNSUPPORTED get() = t("Questo video non si può riprodurre qui: salvalo per aprirlo con un altro programma.")
        val NO_DECODER get() = t("Il lettore video non si è avviato su questo computer.")

        private fun readFully(i: InputStream, b: ByteArray): Boolean {
            var o = 0
            while (o < b.size) {
                val n = i.read(b, o, b.size - o)
                if (n < 0) return false
                o += n
            }
            return true
        }

        private fun readSome(i: InputStream, b: ByteArray): Int {
            var o = 0
            while (o < b.size) {
                val n = i.read(b, o, b.size - o)
                if (n < 0) break
                o += n
            }
            return if (o == 0) -1 else o
        }
    }
}
