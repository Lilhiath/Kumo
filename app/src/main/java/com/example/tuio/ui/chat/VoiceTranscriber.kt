package com.example.tuio.ui.chat

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import com.example.tuio.R
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.Waveform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Voice note → text, ONLY with the phone's on-device speech recognition: the audio never leaves
 * the phone (no online recognizer is ever used; without an on-device one the feature is hidden).
 *
 * The encrypted voice note is decoded in memory to PCM and streamed to the recognizer through a
 * pipe: no plaintext copy on disk. Needs Android 13+ (feeding audio to the recognizer).
 */
object VoiceTranscriber {
    sealed interface Result {
        data class Text(val text: String) : Result
        /** String resource with the reason. */
        data class Failed(val message: Int) : Result
    }

    /** On-device recognition present (checked each time: it can be installed/removed later). */
    fun isAvailable(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

    /**
     * One transcription at a time: the on-device recognizer refuses a second session while one is
     * running (it used to fail with "could not transcribe"). Mutex is fair, so requests wait in
     * the order they were made.
     */
    private val queue = kotlinx.coroutines.sync.Mutex()

    /** [onStart] is called when this voice note's turn comes (after the ones queued before it). */
    suspend fun transcribe(
        context: Context, store: AttachmentStore, key: String, durationMs: Long, onStart: () -> Unit = {},
    ): Result {
        if (Build.VERSION.SDK_INT < 33 || !isAvailable(context)) return Result.Failed(R.string.transcript_unavailable)
        return queue.withLock {
            onStart()
            // The timeout starts with this voice note's own turn, not while it waits.
            val timeout = durationMs / PACE + durationMs + 60_000
            withTimeoutOrNull(timeout) { run(context.applicationContext, store, key) } ?: Result.Failed(R.string.transcript_failed)
        }
    }

    @RequiresApi(33)
    private suspend fun run(context: Context, store: AttachmentStore, key: String): Result = withContext(Dispatchers.Main) {
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        var feeder: Job? = null
        try {
            suspendCancellableCoroutine { cont ->
                val parts = mutableListOf<String>()
                /** All the audio (and the closing silence) has been written to the pipe. */
                val fed = java.util.concurrent.atomic.AtomicBoolean(false)
                var restarts = 0
                fun finish(r: Result) { if (cont.isActive) cont.resume(r) }
                fun textOrNull() = parts.joinToString(" ").trim().takeIf { it.isNotEmpty() }
                fun Bundle?.best() = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                fun listen() = recognizer.startListening(intent().apply {
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readEnd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                    // The whole voice note, pauses included: the session ends when the audio ends.
                    putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                    // Recognizers that ignore segmented sessions: don't stop at the first short pause.
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
                })
                /**
                 * A session ended. Many recognizers stop at the first pause (or end a segmented
                 * session early) even though the voice note goes on: while there is still audio to
                 * read, a new session continues from where the pipe is. Once everything is written
                 * only silence is left unread (the tail is longer than the pipe buffer): done.
                 */
                fun sessionEnded() {
                    if (!fed.get() && restarts < MAX_RESTARTS && cont.isActive) {
                        restarts++
                        runCatching { listen() }.onSuccess { return }
                    }
                    finish(textOrNull()?.let(Result::Text) ?: Result.Failed(R.string.transcript_no_speech))
                }

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onSegmentResults(segmentResults: Bundle) {
                        segmentResults.best()?.takeIf { it.isNotEmpty() }?.let(parts::add)
                    }
                    override fun onEndOfSegmentedSession() = sessionEnded()
                    override fun onResults(results: Bundle) {
                        results.best()?.takeIf { it.isNotEmpty() }?.let(parts::add)
                        sessionEnded()
                    }
                    override fun onError(error: Int) {
                        Log.w(TAG, "Recognition error $error")
                        // A pause with no words in the middle of the voice note: go on with the rest.
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            sessionEnded(); return
                        }
                        // Some text already recognized: keep it (e.g. silence at the end).
                        textOrNull()?.let { finish(Result.Text(it)); return }
                        finish(Result.Failed(when (error) {
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                                // The language model is missing: ask the system to download it.
                                runCatching { recognizer.triggerModelDownload(intent()) }
                                R.string.transcript_language_downloading
                            }
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> R.string.transcript_language_unsupported
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.transcript_mic_permission
                            else -> R.string.transcript_failed
                        }))
                    }
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                listen()
                feeder = CoroutineScope(Dispatchers.IO).launch {
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { raw ->
                            val paced = PacedOutput(raw) { isActive }
                            decodeTo(store, key, paced) { isActive }
                            // A little silence: the last words are recognized before the end.
                            paced.write(ByteArray(SAMPLE_RATE * 2 * TAIL_SILENCE_MS / 1000))
                            fed.set(true)
                        }
                    } catch (e: Exception) {
                        // Broken pipe = the recognizer stopped reading (error or cancelled): not an issue.
                        Log.w(TAG, "Voice note decoding stopped: ${e.javaClass.simpleName}")
                    }
                }
                cont.invokeOnCancellation { feeder?.cancel() }
            }
        } finally {
            feeder?.cancel()
            runCatching { recognizer.cancel() }
            recognizer.destroy()
            runCatching { readEnd.close() }
        }
    }

    @RequiresApi(33)
    private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
    }

    /**
     * Waveform of an audio message that came without one (voice notes from older versions, audio
     * files): loudest sample every 100 ms of the decoded audio, as the recorder does with the mic.
     * Called only when the user plays it (the system player decodes it anyway at that moment).
     */
    fun waveform(store: AttachmentStore, key: String): String? = runCatching {
        val levels = ArrayList<Float>()
        val window = SAMPLE_RATE / 10
        var peak = 0
        var count = 0
        var low = -1 // first byte of a sample split across two writes
        val sink = object : OutputStream() {
            override fun write(b: Int) = sample(b and 0xFF)
            override fun write(b: ByteArray, off: Int, len: Int) {
                for (i in off until off + len) sample(b[i].toInt() and 0xFF)
            }
            private fun sample(byte: Int) {
                if (low < 0) { low = byte; return }
                val v = ((byte shl 8) or low).toShort().toInt()
                low = -1
                peak = maxOf(peak, kotlin.math.abs(v))
                if (++count == window) {
                    levels += peak / 32768f
                    peak = 0
                    count = 0
                }
            }
        }
        decodeTo(store, key, sink) { true }
        if (count > 0) levels += peak / 32768f
        Waveform.fromLevels(levels)
    }.getOrNull()

    /**
     * Voice note → 16 kHz mono 16-bit little-endian PCM, for a linked computer to play (it has no
     * AAC decoder of its own, and this way it never parses a file as received from a contact).
     */
    fun decodePcm(store: AttachmentStore, key: String, out: OutputStream, active: () -> Boolean) =
        decodeTo(store, key, out, active)

    /** Encrypted voice note → 16 kHz mono 16-bit PCM, written as it is decoded. */
    private fun decodeTo(store: AttachmentStore, key: String, out: OutputStream, active: () -> Boolean) {
        val source = EncryptedMediaDataSource(store, key)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("no audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var resampler = Resampler(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(format, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                if (!active()) return
                if (!inputDone) {
                    val i = c.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val n = extractor.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        resampler = Resampler(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE)
                    }
                    o >= 0 -> {
                        val buf = c.getOutputBuffer(o)!!
                        buf.position(info.offset).limit(info.offset + info.size)
                        val shorts = buf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frames = shorts.remaining() / channels
                        val mono = ShortArray(frames) { f ->
                            var sum = 0
                            for (ch in 0 until channels) sum += shorts.get(f * channels + ch)
                            (sum / channels).toShort()
                        }
                        c.releaseOutputBuffer(o, false)
                        resampler.process(mono, out)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            out.flush()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
            runCatching { source.close() }
        }
    }

    /**
     * The recognizer runs about as fast as the audio it is given and ends the session when the
     * audio ends: it is fed at most [PACE] times faster than real time (16 kHz mono 16-bit), so a
     * long voice note does not flood it all at once.
     */
    private class PacedOutput(private val out: OutputStream, private val active: () -> Boolean) : OutputStream() {
        private val start = System.nanoTime()
        private var bytes = 0L

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            val end = off + len
            while (o < end && active()) {
                val n = minOf(CHUNK, end - o)
                out.write(b, o, n)
                o += n
                bytes += n
                val audioMs = bytes * 1000 / (SAMPLE_RATE * 2)
                val waitMs = audioMs / PACE - (System.nanoTime() - start) / 1_000_000
                if (waitMs > 0) Thread.sleep(waitMs)
            }
        }

        override fun flush() = out.flush()

        private companion object { const val CHUNK = 3_200 } // 100 ms of audio
    }

    /** Biquad filter (RBJ audio EQ cookbook), state kept across chunks. */
    internal class Biquad private constructor(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double,
    ) {
        private var x1 = 0.0; private var x2 = 0.0
        private var y1 = 0.0; private var y2 = 0.0

        fun next(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }

        companion object {
            fun lowPass(rate: Int, cutoff: Double, q: Double): Biquad {
                val w0 = 2 * Math.PI * cutoff / rate
                val cos = kotlin.math.cos(w0)
                val alpha = kotlin.math.sin(w0) / (2 * q)
                val a0 = 1 + alpha
                return Biquad((1 - cos) / 2 / a0, (1 - cos) / a0, (1 - cos) / 2 / a0, -2 * cos / a0, (1 - alpha) / a0)
            }
        }
    }

    /**
     * Linear resampling, chunk by chunk. When going down (44.1 kHz voice note → 16 kHz) a low-pass
     * filter comes first: without it the hiss above 8 kHz folds back onto the voice and the
     * recognizer hears the wrong words.
     */
    internal class Resampler(inRate: Int, outRate: Int) {
        private val step = inRate.toDouble() / outRate
        private var pos = 0.0
        private var prev: Short = 0
        // 4th-order Butterworth (two biquads) at ~45% of the output rate.
        private val filters = if (inRate > outRate) {
            val cutoff = outRate * 0.45
            listOf(Biquad.lowPass(inRate, cutoff, 0.5412), Biquad.lowPass(inRate, cutoff, 1.3066))
        } else emptyList()

        fun process(raw: ShortArray, out: OutputStream) {
            val input = if (filters.isEmpty()) raw else ShortArray(raw.size) { i ->
                var v = raw[i].toDouble()
                for (f in filters) v = f.next(v)
                v.toInt().coerceIn(-32768, 32767).toShort()
            }
            val n = input.size
            if (n == 0) return
            val bytes = java.io.ByteArrayOutputStream((n / step).toInt() * 2 + 8)
            // pos is relative to input[0]; -1 = the last sample of the previous chunk.
            while (pos < n - 1) {
                val i0 = kotlin.math.floor(pos).toInt()
                val frac = pos - i0
                val s0 = if (i0 < 0) prev.toInt() else input[i0].toInt()
                val s1 = input[i0 + 1].toInt()
                val v = (s0 + (s1 - s0) * frac).toInt()
                bytes.write(v and 0xFF)
                bytes.write((v shr 8) and 0xFF)
                pos += step
            }
            pos -= n
            prev = input[n - 1]
            out.write(bytes.toByteArray())
        }
    }

    private const val SAMPLE_RATE = 16_000
    /**
     * At most 2x real time: fed much faster, on-device recognizers skip or garble stretches of
     * audio (wrong words, or stopping after the first sentence).
     */
    private const val PACE = 2
    /** Longer than the pipe buffer (64 KB = 2 s): once it is written, only silence is unread. */
    private const val TAIL_SILENCE_MS = 2_500
    /** New sessions after a pause, at most (a 15-minute voice note with many pauses). */
    private const val MAX_RESTARTS = 200
    private const val TIMEOUT_US = 10_000L
    private const val TAG = "TuIoTranscript"
}
