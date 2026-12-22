package app.kumo.desktop.call

import com.example.tuio.net.JitterBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/**
 * Where a call's sound comes from and goes to. [SYSTEM] = microphone, speakers and call tones;
 * tests use a synthetic [source] and no [playback] (no real audio is ever captured or played).
 * [video]: the video call programs, null = voice calls only (tests, or no decoder/sandbox here).
 */
class CallMedia(
    /** Frames of [Int] samples at the codec's rate instead of the microphone. */
    val source: ((Int) -> ShortArray)? = null,
    val playback: Boolean = true,
    val tones: Boolean = true,
    val video: VideoTools? = null,
) {
    companion object { val SYSTEM by lazy { CallMedia(video = VideoTools.system()) } }
}

/** Levels of the received voice (diagnostics only, never the audio itself). */
data class AudioStats(
    val packetsIn: Int,
    val decoded: Int,
    val peak: Int,
    val rms: Int,
    val clipped: Long,
)

/**
 * Call audio on the computer, the same on the wire as the phone's CallAudio:
 * - one packet per [frameMs] (60 ms over Tor), `[CALL_AUDIO][seq hi][seq lo][voice]`, muted =
 *   silence (steady timing, and the traffic doesn't tell when the microphone is off);
 * - sending on its own thread, oldest packets dropped if the network slows down;
 * - playback through the phone's adaptive [JitterBuffer] (shared source), gaps concealed, the
 *   accumulated delay recovered by playing slightly faster (time-stretch here, pitch kept).
 *
 * Microphone and speakers run at 48 kHz (what every sound card accepts) and are resampled to the
 * codec's rate. There is no echo canceller on the computer: headphones avoid the echo.
 */
class CallAudio(
    private val send: (ByteArray) -> Boolean,
    private val codec: VoiceCodec,
    direct: Boolean = false,
    private val media: CallMedia = CallMedia.SYSTEM,
) {
    private val rate = codec.sampleRate
    private val factor = DEVICE_RATE / rate
    private val frameMs = if (direct) DIRECT_FRAME_MS else TOR_FRAME_MS
    private val frameSamples = rate * frameMs / 1000
    private val concealFrames = (CONCEAL_MS + frameMs - 1) / frameMs

    @Volatile private var running = false
    @Volatile var muted = false
    /** The microphone could not be opened (the call goes on, the other side hears silence). */
    @Volatile var micFailed = false
        private set
    @Volatile var speakerFailed = false
        private set
    /**
     * The microphone opened but gives only exact zeros (not muted here): what Windows does when
     * its privacy settings deny the microphone, or when the input is muted in the system. A real
     * microphone always has some noise.
     */
    @Volatile var micSilent = false
        private set
    private var silentMs = 0

    /** Counters only (never the audio): packets received, decoded, and the loudest decoded sample. */
    @Volatile var packetsIn = 0
        private set
    @Volatile var packetsDecoded = 0
        private set
    @Volatile var peakIn = 0
        private set
    @Volatile private var clippedIn = 0L
    @Volatile private var samplesIn = 0L
    @Volatile private var energyIn = 0.0

    fun stats() = AudioStats(
        packetsIn, packetsDecoded, peakIn,
        rms = if (samplesIn == 0L) 0 else kotlin.math.sqrt(energyIn / samplesIn).toInt(),
        clipped = clippedIn,
    )

    private val threads = mutableListOf<Thread>()
    private val outgoing = LinkedBlockingDeque<ByteArray>(maxOf(1, 1000 / frameMs))
    private val jitter = JitterBuffer(rate, if (direct) 120 else 300)
    private val incomingLock = Object()
    private var lastSeq = -1
    @Volatile private var mic: TargetDataLine? = null
    @Volatile private var speaker: SourceDataLine? = null

    fun start() {
        if (running) return
        running = true
        threads += Thread({ recordLoop() }, "kumo-call-rec").apply { isDaemon = true; start() }
        threads += Thread({ sendLoop() }, "kumo-call-send").apply { isDaemon = true; start() }
        threads += Thread({ playLoop() }, "kumo-call-play").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running) return
        running = false
        synchronized(incomingLock) { incomingLock.notifyAll() }
        // Closing the lines unblocks reads and writes at once.
        runCatching { mic?.stop(); mic?.close() }
        runCatching { speaker?.stop(); speaker?.close() }
        threads.forEach { runCatching { it.join(1_000) } }
        threads.clear()
        outgoing.clear()
        synchronized(incomingLock) { jitter.clear() }
        codec.close()
    }

    /** Received packet without the type byte: sequence number + voice. */
    fun onPacket(payload: ByteArray) {
        if (!running || payload.size < 3 || payload.size > MAX_PACKET) return
        val seq = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val missing: Int
        synchronized(incomingLock) {
            if (lastSeq >= 0) {
                val diff = (seq - lastSeq) and 0xFFFF
                if (diff == 0 || diff > 0x8000) return
            }
            missing = if (lastSeq < 0) 0 else (((seq - lastSeq) and 0xFFFF) - 1).coerceIn(0, MAX_GAP_FILL)
            lastSeq = seq
        }
        packetsIn++
        val pcm = codec.decode(payload.copyOfRange(2, payload.size))?.takeIf { it.isNotEmpty() } ?: return
        packetsDecoded++
        var peak = peakIn
        var clipped = 0
        var energy = 0.0
        for (s in pcm) {
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
            if (a >= 32_767) clipped++
            energy += a.toDouble() * a
        }
        peakIn = peak
        clippedIn += clipped
        samplesIn += pcm.size
        energyIn += energy
        synchronized(incomingLock) {
            jitter.push(pcm, missing, nowMs())
            incomingLock.notifyAll()
        }
    }

    private fun recordLoop() {
        // A synthetic source instead of the microphone (tests): same pace, same packets.
        media.source?.let { src -> paced { src(frameSamples).let { if (muted) ShortArray(frameSamples) else it } }; return }
        val format = AudioFormat(DEVICE_RATE.toFloat(), 16, 1, true, false)
        val line = runCatching {
            AudioSystem.getTargetDataLine(format).apply { open(format, frameSamples * factor * 2 * 4); start() }
        }.getOrNull()
        if (line == null) { micFailed = true; silentSender(); return }
        mic = line
        var seq = 0
        val raw = ByteArray(frameSamples * factor * 2)
        val startedAt = System.nanoTime()
        var produced = 0L
        val frameNs = frameMs * 1_000_000L
        try {
            while (running) {
                var read = 0
                while (read < raw.size && running) {
                    val n = line.read(raw, read, raw.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (!running || read < raw.size) break
                // Real time only: a sound card that delivers faster is held back, as on the phone.
                produced++
                val ahead = produced * frameNs - (System.nanoTime() - startedAt)
                if (ahead > MAX_AHEAD_NS) { produced--; continue }
                val pcm = downsample(raw, factor)
                if (!muted) {
                    if (pcm.any { it.toInt() != 0 }) { silentMs = 0; micSilent = false }
                    else if (!micSilent) { silentMs += frameMs; if (silentMs >= SILENT_MS) micSilent = true }
                }
                if (muted) pcm.fill(0)
                seq = queue(pcm, seq)
            }
        } catch (_: Exception) {
            micFailed = true
        } finally {
            runCatching { line.stop(); line.close() }
        }
        if (running) silentSender(seq)
    }

    /** No microphone: silence at the same pace, so the other side's buffer keeps working. */
    private fun silentSender(startSeq: Int = 0) {
        val silence = ShortArray(frameSamples)
        paced(startSeq) { silence }
    }

    /** One frame from [next] every [frameMs] of real time. */
    private fun paced(startSeq: Int = 0, next: () -> ShortArray) {
        var seq = startSeq
        var due = System.nanoTime()
        while (running) {
            seq = queue(next(), seq)
            due += frameMs * 1_000_000L
            val wait = (due - System.nanoTime()) / 1_000_000
            if (wait > 0) Thread.sleep(wait)
        }
    }

    private fun queue(pcm: ShortArray, seq: Int): Int {
        val payload = codec.encode(pcm) ?: return seq
        val frame = ByteArray(3 + payload.size)
        frame[0] = CallWire.CALL_AUDIO
        frame[1] = (seq shr 8).toByte()
        frame[2] = seq.toByte()
        System.arraycopy(payload, 0, frame, 3, payload.size)
        if (!outgoing.offerLast(frame)) { outgoing.pollFirst(); outgoing.offerLast(frame) }
        return (seq + 1) and 0xFFFF
    }

    private fun sendLoop() {
        while (running) {
            val frame = runCatching { outgoing.pollFirst(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
            if (!send(frame)) Thread.sleep(50)
        }
    }

    private fun playLoop() {
        val format = AudioFormat(DEVICE_RATE.toFloat(), 16, 1, true, false)
        val line = if (!media.playback) null else runCatching {
            AudioSystem.getSourceDataLine(format).apply { open(format, DEVICE_RATE * TRACK_BUFFER_MS / 1000 * 2); start() }
        }.getOrNull()
        if (line == null && media.playback) { speakerFailed = true; return }
        speaker = line
        val silence = ShortArray(frameSamples)
        var lastFrame: ShortArray? = null
        var conceal = 0
        try {
            while (running) {
                var speed: Float
                val (item, buffering) = synchronized(incomingLock) {
                    val f = jitter.poll()
                    speed = jitter.desiredSpeed()
                    f to jitter.buffering
                }
                val out: ShortArray = when {
                    item != null && item.isNotEmpty() -> {
                        if (conceal > 0) fadeIn(item, (1f - conceal.toFloat() / concealFrames).coerceAtLeast(0f))
                        lastFrame = item; conceal = 0; stretch(item, speed)
                    }
                    item != null -> concealFrame(lastFrame, ++conceal, concealFrames) ?: silence
                    buffering -> silence
                    conceal < concealFrames && lastFrame != null -> concealFrame(lastFrame, ++conceal, concealFrames) ?: silence
                    else -> {
                        synchronized(incomingLock) { jitter.rebuffer(nowMs()) }
                        conceal = 0; lastFrame = null; silence
                    }
                }
                val bytes = upsample(out, factor)
                // write() blocks: it paces real time (no speakers in tests: a sleep does).
                if (line != null) line.write(bytes, 0, bytes.size) else Thread.sleep(out.size * 1000L / rate)
            }
        } catch (_: Exception) {
            // line closed by stop()
        } finally {
            runCatching { line?.drain(); line?.stop(); line?.close() }
        }
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    companion object {
        const val DEVICE_RATE = 48_000
        const val DIRECT_FRAME_MS = 40
        const val TOR_FRAME_MS = 60
        private const val MAX_PACKET = 4_000
        private const val MAX_AHEAD_NS = 200_000_000L
        private const val TRACK_BUFFER_MS = 160
        private const val CONCEAL_MS = 200
        private const val MAX_GAP_FILL = 10
        private const val FADE_IN_SAMPLES = 40
        private const val SILENT_MS = 2_500

        /** 48 kHz little-endian bytes → codec rate (average of [k] samples: a simple low-pass). */
        internal fun downsample(raw: ByteArray, k: Int): ShortArray {
            val n = raw.size / 2 / k
            return ShortArray(n) { i ->
                var sum = 0
                for (j in 0 until k) {
                    val at = (i * k + j) * 2
                    sum += (raw[at].toInt() and 0xFF) or (raw[at + 1].toInt() shl 8)
                }
                (sum / k).toShort()
            }
        }

        /** Codec rate → 48 kHz little-endian bytes (linear interpolation). */
        internal fun upsample(pcm: ShortArray, k: Int): ByteArray {
            val out = ByteArray(pcm.size * k * 2)
            var o = 0
            for (i in pcm.indices) {
                val a = pcm[i].toInt()
                val b = if (i + 1 < pcm.size) pcm[i + 1].toInt() else a
                for (j in 0 until k) {
                    val v = a + (b - a) * j / k
                    out[o++] = v.toByte(); out[o++] = (v shr 8).toByte()
                }
            }
            return out
        }

        /**
         * Slightly faster or slower playback with the pitch kept: a short piece in the middle of
         * the frame is cut out (or repeated), joined with a crossfade. Only 6-8 % at most, as
         * the phone's time-stretch.
         */
        internal fun stretch(pcm: ShortArray, speed: Float): ShortArray {
            if (speed == 1f || pcm.size < 64) return pcm
            val n = pcm.size
            val target = (n / speed).toInt()
            val delta = kotlin.math.abs(n - target)
            if (delta < 4) return pcm
            val fade = minOf(delta, n / 8)
            val mid = n / 2
            return if (target < n) {
                // Faster: drop [delta] samples after mid, crossfading over [fade].
                val out = ShortArray(target)
                pcm.copyInto(out, 0, 0, mid)
                for (i in 0 until fade) {
                    val g = i.toFloat() / fade
                    val a = pcm[mid + i]; val b = pcm[mid + delta + i]
                    out[mid + i] = (a * (1 - g) + b * g).toInt().toShort()
                }
                pcm.copyInto(out, mid + fade, mid + delta + fade, n)
                out
            } else {
                // Slower: repeat [delta] samples before mid, crossfading the joint.
                val out = ShortArray(target)
                pcm.copyInto(out, 0, 0, mid)
                val from = mid - delta
                for (i in 0 until delta) {
                    val src = pcm[from + i]
                    out[mid + i] = if (i < fade) {
                        val g = i.toFloat() / fade
                        (pcm[(mid + i).coerceAtMost(n - 1)] * (1 - g) + src * g).toInt().toShort()
                    } else src
                }
                pcm.copyInto(out, mid + delta, mid, n)
                out
            }
        }

        /** As the phone's: alternating reversed/forward copies of the last frame, fading out. */
        internal fun concealFrame(last: ShortArray?, step: Int, max: Int): ShortArray? {
            if (last == null || last.isEmpty() || step < 1 || step > max) return null
            val n = last.size
            val g0 = 1f - (step - 1).toFloat() / max
            val g1 = 1f - step.toFloat() / max
            val reversed = step % 2 == 1
            return ShortArray(n) { i ->
                val src = if (reversed) last[n - 1 - i] else last[i]
                val g = g0 + (g1 - g0) * i / n
                (src * g).toInt().toShort()
            }
        }

        internal fun fadeIn(pcm: ShortArray, from: Float) {
            val len = minOf(FADE_IN_SAMPLES, pcm.size)
            for (i in 0 until len) {
                val g = from + (1f - from) * i / len
                pcm[i] = (pcm[i] * g).toInt().toShort()
            }
        }
    }
}
