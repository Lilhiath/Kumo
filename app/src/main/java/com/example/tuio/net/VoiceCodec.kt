package com.example.tuio.net

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Voice encoding for a call. Each network packet carries 40 ms of voice (60 ms over Tor, see
 * [CallAudio]); decoders accept any packet length up to a few hundred ms.
 * - [UlawCodec]: G.711 μ-law at 8 kHz (~64 kbit/s), always available and compatible with all
 *   Kumo versions.
 * - [OpusCodec]: Opus at 16 kHz (wideband voice, ~18 kbit/s), with the system codecs
 *   (Android 10+). A quarter of the data: on Tor, where packets arrive "in waves", less data
 *   means less accumulated delay. Used only if both phones support it.
 */
interface VoiceCodec : AutoCloseable {
    val name: String
    /** Sample rate of recorded and played samples. */
    val sampleRate: Int
    /** Nominal samples per packet (40 ms): bounds for incoming packets. */
    val frameSamples: Int
    /** Packet to send for [pcm]; null = nothing yet (codec delay). */
    fun encode(pcm: ShortArray): ByteArray?
    /** Decoded samples (at [sampleRate]); null = invalid packet. */
    fun decode(payload: ByteArray): ShortArray?
    override fun close() {}
}

class UlawCodec : VoiceCodec {
    override val name = NAME
    override val sampleRate = 8_000
    override val frameSamples = 320
    override fun encode(pcm: ShortArray) = ByteArray(pcm.size) { CallAudio.ulawEncode(pcm[it]) }
    override fun decode(payload: ByteArray) =
        if (payload.isEmpty() || payload.size > frameSamples * 4) null
        else ShortArray(payload.size) { CallAudio.ulawDecode(payload[it]) }

    companion object { const val NAME = "ulaw" }
}

/**
 * Opus with MediaCodec (system encoder and decoder). A network packet contains one or more
 * Opus packets (the codec produces 20 ms ones): `[n][len hi][len lo][data]...`.
 */
class OpusCodec private constructor(
    private val encoder: MediaCodec,
    private val decoder: MediaCodec,
) : VoiceCodec {
    override val name = NAME
    override val sampleRate = RATE
    override val frameSamples = RATE * 40 / 1000
    /** Rate at which the decoder returns samples (usually 48 kHz): resampled to [RATE]. */
    private var decodedRate = RATE
    private var inBytes = ByteArray(frameSamples * 2)

    override fun encode(pcm: ShortArray): ByteArray? = runCatching {
        if (inBytes.size != pcm.size * 2) inBytes = ByteArray(pcm.size * 2)
        ByteBuffer.wrap(inBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
        val inIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
        if (inIndex >= 0) {
            val buf = encoder.getInputBuffer(inIndex)!!
            buf.clear()
            buf.put(inBytes)
            encoder.queueInputBuffer(inIndex, 0, inBytes.size, System.nanoTime() / 1000, 0)
        }
        val packets = ArrayList<ByteArray>(2)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (outIndex < 0) break
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val out = encoder.getOutputBuffer(outIndex)!!
                out.position(info.offset); out.limit(info.offset + info.size)
                packets += ByteArray(info.size).also { out.get(it) }
            }
            encoder.releaseOutputBuffer(outIndex, false)
        }
        if (packets.isEmpty()) null else pack(packets)
    }.onFailure { Log.w(TAG, "Codifica Opus non riuscita: ${it.javaClass.simpleName}") }.getOrNull()

    override fun decode(payload: ByteArray): ShortArray? = runCatching {
        val packets = unpack(payload) ?: return null
        val pcm = ArrayList<Short>(frameSamples * 3)
        val info = MediaCodec.BufferInfo()
        for (p in packets) {
            val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex < 0) continue
            val buf = decoder.getInputBuffer(inIndex)!!
            buf.clear(); buf.put(p)
            decoder.queueInputBuffer(inIndex, 0, p.size, System.nanoTime() / 1000, 0)
            while (true) {
                val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    decodedRate = decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    continue
                }
                if (outIndex < 0) break
                if (info.size > 0) {
                    val out = decoder.getOutputBuffer(outIndex)!!.order(ByteOrder.LITTLE_ENDIAN)
                    out.position(info.offset); out.limit(info.offset + info.size)
                    val shorts = out.asShortBuffer()
                    while (shorts.hasRemaining()) pcm += shorts.get()
                }
                decoder.releaseOutputBuffer(outIndex, false)
            }
        }
        resample(pcm.toShortArray(), decodedRate, RATE)
    }.onFailure { Log.w(TAG, "Decodifica Opus non riuscita: ${it.javaClass.simpleName}") }.getOrNull()

    override fun close() {
        runCatching { encoder.stop() }; runCatching { encoder.release() }
        runCatching { decoder.stop() }; runCatching { decoder.release() }
    }

    companion object {
        const val NAME = "opus"
        private const val TAG = "OpusCodec"
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS
        const val RATE = 16_000
        private const val BITRATE = 18_000
        private const val TIMEOUT_US = 2_000L
        private const val MAX_PACKETS = 8
        private const val MAX_PACKET_BYTES = 1_500

        /** Does this phone have both the system Opus encoder and decoder? */
        val supported: Boolean by lazy {
            runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val fmt = MediaFormat.createAudioFormat(MIME, RATE, 1)
                list.findEncoderForFormat(fmt) != null && list.findDecoderForFormat(fmt) != null
            }.getOrDefault(false)
        }

        /** Encoder and decoder ready, or null (unsupported or error): μ-law is used. */
        fun create(): OpusCodec? {
            if (!supported) return null
            var enc: MediaCodec? = null
            var dec: MediaCodec? = null
            return runCatching {
                enc = MediaCodec.createEncoderByType(MIME).apply {
                    // Constant bitrate when available (as qTox does): packet sizes then don't
                    // follow the speech, which over an encrypted channel could still hint at what
                    // is being said; steadier traffic for Tor too.
                    val cbr = runCatching {
                        codecInfo.getCapabilitiesForType(MIME).encoderCapabilities
                            ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
                    }.getOrDefault(false)
                    val encFormat = MediaFormat.createAudioFormat(MIME, RATE, 1).apply {
                        setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                        if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    }
                    configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                val decFormat = MediaFormat.createAudioFormat(MIME, RATE, 1).apply {
                    setByteBuffer("csd-0", opusHead())
                    setByteBuffer("csd-1", longLe(PRE_SKIP_NS))
                    setByteBuffer("csd-2", longLe(SEEK_PREROLL_NS))
                }
                dec = MediaCodec.createDecoderByType(MIME).apply {
                    configure(decFormat, null, null, 0)
                    start()
                }
                OpusCodec(enc!!, dec!!)
            }.onFailure {
                Log.w(TAG, "Opus non disponibile: ${it.javaClass.simpleName}")
                runCatching { enc?.release() }; runCatching { dec?.release() }
            }.getOrNull()
        }

        private const val PRE_SKIP_SAMPLES = 312 // a 48 kHz
        private const val PRE_SKIP_NS = PRE_SKIP_SAMPLES * 1_000_000_000L / 48_000
        private const val SEEK_PREROLL_NS = 80_000_000L

        /** Intestazione "OpusHead" (RFC 7845) per un flusso mono. */
        private fun opusHead(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1)                        // versione
            put(1)                        // canali
            putShort(PRE_SKIP_SAMPLES.toShort())
            putInt(RATE)                  // original rate (informational only)
            putShort(0)                   // guadagno
            put(0)                        // mappatura canali
            flip()
        }

        private fun longLe(v: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).apply { flip() }

        /** Several Opus packets in one network packet. */
        internal fun pack(packets: List<ByteArray>): ByteArray {
            val list = packets.take(MAX_PACKETS)
            val out = ByteArray(1 + list.sumOf { 2 + it.size })
            out[0] = list.size.toByte()
            var pos = 1
            for (p in list) {
                out[pos] = (p.size shr 8).toByte(); out[pos + 1] = p.size.toByte()
                System.arraycopy(p, 0, out, pos + 2, p.size)
                pos += 2 + p.size
            }
            return out
        }

        /** Inverse of [pack]; null = malformed packet (dropped). */
        internal fun unpack(data: ByteArray): List<ByteArray>? {
            if (data.isEmpty()) return null
            val n = data[0].toInt() and 0xFF
            if (n == 0 || n > MAX_PACKETS) return null
            val out = ArrayList<ByteArray>(n)
            var pos = 1
            repeat(n) {
                if (pos + 2 > data.size) return null
                val len = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (len == 0 || len > MAX_PACKET_BYTES || pos + 2 + len > data.size) return null
                out += data.copyOfRange(pos + 2, pos + 2 + len)
                pos += 2 + len
            }
            return if (pos == data.size) out else null
        }

        /** Linear resampling (e.g. the decoder's 48 kHz → the call's 16 kHz). */
        internal fun resample(pcm: ShortArray, from: Int, to: Int): ShortArray {
            if (from == to || pcm.isEmpty()) return pcm
            val outLen = (pcm.size.toLong() * to / from).toInt()
            if (outLen <= 0) return ShortArray(0)
            val ratio = from.toDouble() / to
            return ShortArray(outLen) { i ->
                val src = i * ratio
                val a = src.toInt().coerceAtMost(pcm.size - 1)
                val b = (a + 1).coerceAtMost(pcm.size - 1)
                val f = src - a
                (pcm[a] * (1 - f) + pcm[b] * f).toInt().toShort()
            }
        }
    }
}
