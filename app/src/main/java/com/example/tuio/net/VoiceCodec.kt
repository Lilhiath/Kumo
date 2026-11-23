package com.example.tuio.net

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Codifica della voce di una chiamata. Ogni pacchetto di rete porta 40 ms di voce.
 * - [UlawCodec]: G.711 μ-law a 8 kHz (~64 kbit/s), sempre disponibile e compatibile con tutte le
 *   versioni di Kumo.
 * - [OpusCodec]: Opus a 16 kHz (voce a banda larga, ~18 kbit/s), con i codec di sistema
 *   (Android 10+). Un quarto dei dati: su Tor, dove i pacchetti arrivano "a ondate", meno dati
 *   vuol dire meno ritardo accumulato. Si usa solo se entrambi i telefoni lo supportano.
 */
interface VoiceCodec : AutoCloseable {
    val name: String
    /** Frequenza dei campioni registrati e riprodotti. */
    val sampleRate: Int
    /** Campioni per pacchetto (40 ms). */
    val frameSamples: Int
    /** Pacchetto da inviare per [frameSamples] campioni; null = ancora niente (ritardo del codec). */
    fun encode(pcm: ShortArray): ByteArray?
    /** Campioni decodificati (a [sampleRate]); null = pacchetto non valido. */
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
 * Opus con MediaCodec (encoder e decoder di sistema). Un pacchetto di rete contiene uno o più
 * pacchetti Opus (il codec li produce da 20 ms): `[n][len hi][len lo][dati]...`.
 */
class OpusCodec private constructor(
    private val encoder: MediaCodec,
    private val decoder: MediaCodec,
) : VoiceCodec {
    override val name = NAME
    override val sampleRate = RATE
    override val frameSamples = RATE * 40 / 1000
    /** Frequenza a cui il decoder restituisce i campioni (di solito 48 kHz): si riporta a [RATE]. */
    private var decodedRate = RATE
    private val inBytes = ByteArray(frameSamples * 2)

    override fun encode(pcm: ShortArray): ByteArray? = runCatching {
        ByteBuffer.wrap(inBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, minOf(pcm.size, frameSamples))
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

        /** Questo telefono ha sia l'encoder che il decoder Opus di sistema? */
        val supported: Boolean by lazy {
            runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val fmt = MediaFormat.createAudioFormat(MIME, RATE, 1)
                list.findEncoderForFormat(fmt) != null && list.findDecoderForFormat(fmt) != null
            }.getOrDefault(false)
        }

        /** Encoder e decoder pronti, o null (non supportato o errore): si usa μ-law. */
        fun create(): OpusCodec? {
            if (!supported) return null
            var enc: MediaCodec? = null
            var dec: MediaCodec? = null
            return runCatching {
                val encFormat = MediaFormat.createAudioFormat(MIME, RATE, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                }
                enc = MediaCodec.createEncoderByType(MIME).apply {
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
            putInt(RATE)                  // frequenza originale (solo informativa)
            putShort(0)                   // guadagno
            put(0)                        // mappatura canali
            flip()
        }

        private fun longLe(v: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).apply { flip() }

        /** Più pacchetti Opus in un pacchetto di rete. */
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

        /** Inverso di [pack]; null = pacchetto malformato (si scarta). */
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

        /** Ricampionamento lineare (es. 48 kHz del decoder → 16 kHz della chiamata). */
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
