package com.example.tuio.net

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Call audio (experimental).
 *
 * - Microphone capture in "communication" mode with the phone's echo cancellation, noise
 *   suppression and automatic gain (when available).
 * - [VoiceCodec] encoding: Opus at 16 kHz if both phones support it (clearer voice and a quarter
 *   of the data), otherwise G.711 μ-law at 8 kHz. Each packet is [frameMs] of voice (40 ms
 *   direct, 60 ms over Tor: fewer packets for the onion circuit), preceded by a sequence number.
 *   Muted = silence is sent (steady timing for the other side's buffer, and the traffic doesn't
 *   reveal when the microphone is off).
 * - Sending on a separate thread: if the network slows down, the oldest packets are dropped
 *   instead of accumulating delay.
 * - Playback through an adaptive [JitterBuffer]: the reserve follows how irregularly packets
 *   arrive (small direct, larger over Tor), and the accumulated delay is recovered by playing
 *   slightly faster instead of throwing voice away.
 */
class CallAudio(
    @Suppress("unused") private val context: Context,
    /** Sends an audio packet (full frame) to the contact; false = connection unavailable. */
    private val send: (ByteArray) -> Boolean,
    /** Codec agreed with the other phone at the start of the call. */
    private val codec: VoiceCodec = UlawCodec(),
    /** Direct connection (otherwise Tor): smaller packets and a smaller initial reserve. */
    direct: Boolean = false,
) {
    private val sampleRate = codec.sampleRate
    private val frameMs = if (direct) DIRECT_FRAME_MS else TOR_FRAME_MS
    private val frameSamples = sampleRate * frameMs / 1000
    private val frameNs = frameSamples * 1_000_000_000L / sampleRate
    private val concealFrames = (CONCEAL_MS + frameMs - 1) / frameMs

    @Volatile private var running = false
    @Volatile var muted = false

    private var recordThread: Thread? = null
    private var sendThread: Thread? = null
    private var playThread: Thread? = null
    private val outgoing = LinkedBlockingDeque<ByteArray>(maxSendQueue())
    private val jitter = JitterBuffer(sampleRate, if (direct) DIRECT_INITIAL_TARGET_MS else TOR_INITIAL_TARGET_MS)
    private val incomingLock = Object()
    private var lastSeq = -1

    // Statistics (debug log only).
    @Volatile private var statSent = 0
    @Volatile private var statSendFail = 0
    @Volatile private var statDroppedOut = 0
    @Volatile private var statRecv = 0
    @Volatile private var statUnderrun = 0
    @Volatile private var statRebuffer = 0
    private var lastStatAt = 0L

    @SuppressLint("MissingPermission") // the microphone permission is requested by the call screen
    fun start() {
        if (running) return
        running = true
        recordThread = Thread({ recordLoop() }, "kumo-call-rec").apply { start() }
        sendThread = Thread({ sendLoop() }, "kumo-call-send").apply { start() }
        playThread = Thread({ playLoop() }, "kumo-call-play").apply { start() }
    }

    fun stop() {
        if (!running) return
        running = false
        synchronized(incomingLock) { incomingLock.notifyAll() }
        listOf(recordThread, sendThread, playThread).forEach { runCatching { it?.join(1_000) } }
        recordThread = null; sendThread = null; playThread = null
        outgoing.clear()
        synchronized(incomingLock) { jitter.clear() }
        codec.close()
    }

    /** Received audio packet (without the type byte): sequence number + μ-law samples. */
    fun onPacket(payload: ByteArray) {
        if (!running || payload.size < 3 || payload.size > MAX_PACKET) return
        val seq = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        // Old or duplicate packet (after the 16-bit counter wraps around it starts over).
        if (lastSeq >= 0) {
            val diff = (seq - lastSeq) and 0xFFFF
            if (diff == 0 || diff > 0x8000) return
        }
        // Skipped packets (dropped by the sender when the network slows down): the jump in the
        // sequence number reveals them. They are marked as "gaps" so playback conceals them.
        val missing = if (lastSeq < 0) 0 else (((seq - lastSeq) and 0xFFFF) - 1).coerceIn(0, MAX_GAP_FILL)
        lastSeq = seq
        val pcm = codec.decode(payload.copyOfRange(2, payload.size))?.takeIf { it.isNotEmpty() } ?: return
        synchronized(incomingLock) {
            jitter.push(pcm, missing, nowMs())
            statRecv++
            incomingLock.notifyAll()
        }
    }

    /**
     * Microphone, recreated if the system closes it (audio device change, audio server restarted).
     * The pace is always real time: one packet per [frameMs], never more, even if the microphone
     * returned data faster (it happens on some devices when switching audio output).
     */
    private fun recordLoop() {
        var seq = 0
        val startedAt = System.nanoTime()
        var produced = 0L
        var failures = 0
        while (running && failures < MAX_MIC_RESTARTS) {
            val result = recordSession(seq, startedAt, produced)
            seq = result.first
            produced = result.second
            if (running) {
                failures++
                Thread.sleep(200)
            }
        }
        // No microphone any more: silence at the same pace. The other side keeps its buffer going
        // and knows the call is still on (a call that goes quiet on the network gets closed).
        val silence = ShortArray(frameSamples)
        while (running) {
            produced++
            val waitNs = produced * frameNs - (System.nanoTime() - startedAt)
            if (waitNs > 0) Thread.sleep(waitNs / 1_000_000)
            val payload = codec.encode(silence) ?: continue
            val frame = ByteArray(3 + payload.size)
            frame[0] = PeerProtocol.CALL_AUDIO
            frame[1] = (seq shr 8).toByte()
            frame[2] = seq.toByte()
            System.arraycopy(payload, 0, frame, 3, payload.size)
            seq = (seq + 1) and 0xFFFF
            if (!outgoing.offerLast(frame)) {
                outgoing.pollFirst()
                outgoing.offerLast(frame)
            }
        }
    }

    /** One microphone session; returns (next sequence number, packets produced). */
    @SuppressLint("MissingPermission")
    private fun recordSession(startSeq: Int, startedAt: Long, alreadyProduced: Long): Pair<Int, Long> {
        var seq = startSeq
        var produced = alreadyProduced
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, frameSamples * 2 * 4),
            )
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Microfono non disponibile")
            record?.release()
            return seq to produced
        }
        // Phone effects: echo (essential on speakerphone), noise, volume.
        val effects = listOfNotNull(
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null,
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId) else null,
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(record.audioSessionId) else null,
        )
        effects.forEach { runCatching { it.enabled = true } }
        val buf = ShortArray(frameSamples)
        try {
            record.startRecording()
            var errors = 0
            while (running) {
                var read = 0
                var error = 0
                while (read < frameSamples && running) {
                    val n = record.read(buf, read, frameSamples - read)
                    if (n <= 0) { error = n; break }
                    read += n
                }
                if (error < 0) {
                    // Microphone closed by the system: recreate it (see recordLoop).
                    if (error == AudioRecord.ERROR_DEAD_OBJECT || ++errors > 50) break
                    Thread.sleep(20)
                    continue
                }
                if (read < frameSamples) continue
                errors = 0
                // Metronome: one packet every [frameMs] of real time. Slightly early: wait;
                // if the microphone runs ahead (data faster than real time) the packet is dropped.
                produced++
                val dueNs = produced * frameNs
                val elapsed = System.nanoTime() - startedAt
                if (dueNs > elapsed + MAX_AHEAD_NS) { produced--; Thread.sleep(10); continue }
                if (dueNs > elapsed) Thread.sleep((dueNs - elapsed) / 1_000_000)
                // Muted: silence goes out instead of nothing (see the class comment).
                if (muted) buf.fill(0)
                val payload = codec.encode(buf) ?: continue
                val frame = ByteArray(3 + payload.size)
                frame[0] = PeerProtocol.CALL_AUDIO
                frame[1] = (seq shr 8).toByte()
                frame[2] = seq.toByte()
                System.arraycopy(payload, 0, frame, 3, payload.size)
                seq = (seq + 1) and 0xFFFF
                // Queue full (slow network): drop the oldest packet, the present matters.
                if (!outgoing.offerLast(frame)) {
                    outgoing.pollFirst()
                    outgoing.offerLast(frame)
                    statDroppedOut++
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Registrazione interrotta: ${e.javaClass.simpleName}")
        } finally {
            runCatching { record.stop() }
            effects.forEach { runCatching { it.release() } }
            record.release()
        }
        return seq to produced
    }

    private fun sendLoop() {
        while (running) {
            val frame = outgoing.pollFirst(200, TimeUnit.MILLISECONDS) ?: continue
            if (send(frame)) statSent++ else { statSendFail++; Thread.sleep(50) }
            logStats()
        }
    }

    private fun playLoop() {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                // ~160 ms hardware cushion: absorbs thread slowdowns (GC, CPU) without making the
                // audio output "stutter".
                .setBufferSizeInBytes(maxOf(minBuf, sampleRate * TRACK_BUFFER_MS / 1000 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return
        val silence = ShortArray(frameSamples)
        var lastFrame: ShortArray? = null   // last real frame, to conceal gaps
        var conceal = 0                      // consecutive concealed gaps
        var speed = 1f
        var speedWorks = true                // time-stretching refused by this device: no more tries
        try {
            track.play()
            while (running) {
                var wanted = 1f
                val (item, buffering) = synchronized(incomingLock) {
                    val f = jitter.poll()
                    wanted = jitter.desiredSpeed()
                    f to jitter.buffering
                }
                val out: ShortArray = when {
                    // Real audio (after a concealed gap it comes in with a short fade).
                    item != null && item.isNotEmpty() -> {
                        if (conceal > 0) fadeIn(item, (1f - conceal.toFloat() / concealFrames).coerceAtLeast(0f))
                        lastFrame = item; conceal = 0; item
                    }
                    // Signalled gap (lost packet) in the middle of speech: conceal it, then
                    // continue with the following audio (no buffer restart).
                    item != null -> { statUnderrun++; concealment(lastFrame, ++conceal) }
                    // Waiting for the reserve.
                    buffering -> silence
                    // Empty queue (late packets): conceal for ~200 ms...
                    conceal < concealFrames && lastFrame != null -> { statUnderrun++; concealment(lastFrame, ++conceal) }
                    // ...then silence and wait for the (now bigger) reserve, to avoid stuttering.
                    else -> {
                        synchronized(incomingLock) { jitter.rebuffer(nowMs()) }
                        statRebuffer++; conceal = 0; lastFrame = null; silence
                    }
                }
                // Slightly faster/slower playback, pitch unchanged (system time-stretching).
                if (speedWorks && wanted != speed) {
                    speedWorks = runCatching {
                        track.playbackParams = PlaybackParams().setSpeed(wanted).setPitch(1f)
                    }.isSuccess
                    if (speedWorks) speed = wanted else Log.w(TAG, "Velocità di riproduzione non supportata")
                }
                // write() blocks: it paces real time.
                track.write(out, 0, out.size)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Riproduzione interrotta: ${e.javaClass.simpleName}")
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    /**
     * Progressively attenuated copy of the last frame: fills a gap (lost or late packet) without
     * the "click" of sharp silence, fading to zero if the gap lasts several frames.
     */
    private fun concealment(last: ShortArray?, step: Int): ShortArray =
        concealFrame(last, step, concealFrames) ?: ShortArray(frameSamples)

    /** Sending queue: ~1 s of audio, then the oldest packets are dropped. */
    private fun maxSendQueue() = maxOf(1, 1000 / (if (frameMs > 0) frameMs else DIRECT_FRAME_MS))

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun logStats() {
        if (!com.example.tuio.BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastStatAt < 5_000) return
        lastStatAt = now
        val (buffered, target, quiet, voice) = synchronized(incomingLock) {
            listOf(jitter.bufferedMs, jitter.targetMs, jitter.droppedQuiet, jitter.droppedVoice)
        }
        Log.d(TAG, "inviati=$statSent falliti=$statSendFail scartatiOut=$statDroppedOut ricevuti=$statRecv " +
            "vuoti=$statUnderrun ripartenze=$statRebuffer riserva=${buffered}ms obiettivo=${target}ms " +
            "pauseSaltate=$quiet voceScartata=$voice codaOut=${outgoing.size}")
    }

    companion object {
        private const val TAG = "CallAudio"
        /** Maximum size of a received packet (sequence number + encoded voice). */
        private const val MAX_PACKET = 4_000
        /** Maximum tolerated lead over real time. */
        private const val MAX_AHEAD_NS = 200_000_000L
        private const val MAX_MIC_RESTARTS = 5
        /** Voice per packet: direct, and over Tor (fewer, larger packets for the onion circuit). */
        const val DIRECT_FRAME_MS = 40
        const val TOR_FRAME_MS = 60
        /** Reserve before the first measurements (Tor delivers in waves from the start). */
        private const val DIRECT_INITIAL_TARGET_MS = 120
        private const val TOR_INITIAL_TARGET_MS = 300
        /** Playback hardware cushion. */
        private const val TRACK_BUFFER_MS = 160
        /** How long to conceal an empty queue before giving in to silence. */
        private const val CONCEAL_MS = 200
        /** Max consecutive gaps to fill for a sequence jump. */
        private const val MAX_GAP_FILL = 10

        /**
         * Concealment frame number [step] (1, 2, ...) derived from the last real frame:
         * - alternating reversed/forward copies, so every junction is continuous (the end of one
         *   copy equals the start of the next): no "click";
         * - volume falling continuously within the frame, down to zero after [max] frames.
         * null = gap too long, silence.
         */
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

        /**
         * Short fade-in (~5 ms) on the first real frame after a concealed gap, from the volume
         * [from] the concealment had reached (0 = from silence) up to full.
         */
        internal fun fadeIn(pcm: ShortArray, from: Float) {
            val len = minOf(FADE_IN_SAMPLES, pcm.size)
            for (i in 0 until len) {
                val g = from + (1f - from) * i / len
                pcm[i] = (pcm[i] * g).toInt().toShort()
            }
        }

        private const val FADE_IN_SAMPLES = 40

        /** Nearly silent packet (mean of absolute values). */
        internal fun isQuiet(pcm: ShortArray): Boolean = JitterBuffer.isQuiet(pcm)

        // ------------------------------------------------ G.711 μ-law
        private const val BIAS = 0x84
        private const val CLIP = 32635

        fun ulawEncode(sample: Short): Byte {
            var s = sample.toInt()
            val sign = if (s < 0) 0x80 else 0
            if (s < 0) s = -s
            if (s > CLIP) s = CLIP
            s += BIAS
            var exponent = 7
            var mask = 0x4000
            while (exponent > 0 && (s and mask) == 0) { exponent--; mask = mask shr 1 }
            val mantissa = (s shr (exponent + 3)) and 0x0F
            return (sign or (exponent shl 4) or mantissa).inv().toByte()
        }

        fun ulawDecode(b: Byte): Short {
            val u = b.toInt().inv() and 0xFF
            val sign = u and 0x80
            val exponent = (u shr 4) and 0x07
            val mantissa = u and 0x0F
            val magnitude = ((mantissa shl 3) + BIAS) shl exponent
            val sample = magnitude - BIAS
            return (if (sign != 0) -sample else sample).toShort()
        }
    }
}
