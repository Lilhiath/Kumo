package app.kumo.desktop.call

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal

/**
 * Voice codecs of a call, wire-compatible with the phone's (com.example.tuio.net.VoiceCodec):
 * - [UlawCodec]: G.711 μ-law at 8 kHz, understood by every Kumo version;
 * - [OpusCodec]: Opus at 16 kHz, ~18 kbit/s constant bitrate, in pure Java (Concentus): no native
 *   decoder ever sees the network data. A network packet holds several 20 ms Opus packets:
 *   `[n][len hi][len lo][data]...`.
 */
interface VoiceCodec : AutoCloseable {
    val name: String
    val sampleRate: Int
    fun encode(pcm: ShortArray): ByteArray?
    /** Decoded samples at [sampleRate]; null = invalid packet (dropped). */
    fun decode(payload: ByteArray): ShortArray?
    override fun close() {}
}

class UlawCodec : VoiceCodec {
    override val name = NAME
    override val sampleRate = 8_000
    override fun encode(pcm: ShortArray) = ByteArray(pcm.size) { Ulaw.encode(pcm[it]) }
    override fun decode(payload: ByteArray) =
        if (payload.isEmpty() || payload.size > MAX_SAMPLES) null else ShortArray(payload.size) { Ulaw.decode(payload[it]) }

    companion object {
        const val NAME = "ulaw"
        private const val MAX_SAMPLES = 320 * 4
    }
}

class OpusCodec : VoiceCodec {
    override val name = NAME
    override val sampleRate = RATE
    private val encoder = OpusEncoder(RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = BITRATE
        // Constant bitrate, as the phone: packet sizes don't follow the speech.
        useVBR = false
        setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
        complexity = 8
    }
    private val decoder = OpusDecoder(RATE, 1)
    private val packet = ByteArray(MAX_PACKET_BYTES)
    private val out = ShortArray(MAX_DECODED)

    /** [pcm] = a whole call frame (40 or 60 ms): cut into 20 ms Opus packets. */
    override fun encode(pcm: ShortArray): ByteArray? {
        if (pcm.size % SUB_FRAME != 0) return null
        val list = ArrayList<ByteArray>(pcm.size / SUB_FRAME)
        var at = 0
        while (at < pcm.size) {
            val n = encoder.encode(pcm, at, SUB_FRAME, packet, 0, packet.size)
            if (n <= 0) return null
            list += packet.copyOf(n)
            at += SUB_FRAME
        }
        return pack(list)
    }

    override fun decode(payload: ByteArray): ShortArray? = runCatching {
        val packets = unpack(payload) ?: return null
        val all = ArrayList<ShortArray>(packets.size)
        for (p in packets) {
            val n = decoder.decode(p, 0, p.size, out, 0, MAX_DECODED, false)
            if (n !in 1..MAX_DECODED) return null
            all += out.copyOf(n)
        }
        val total = all.sumOf { it.size }
        if (total > MAX_TOTAL) return null
        ShortArray(total).also { r -> var o = 0; for (a in all) { a.copyInto(r, o); o += a.size } }
    }.getOrNull()

    companion object {
        const val NAME = "opus"
        const val RATE = 16_000
        private const val BITRATE = 18_000
        private const val SUB_FRAME = RATE * 20 / 1000
        private const val MAX_PACKETS = 8
        private const val MAX_PACKET_BYTES = 1_500
        /** 120 ms at 16 kHz: the longest an Opus packet can be. */
        private const val MAX_DECODED = RATE * 120 / 1000
        private const val MAX_TOTAL = RATE * 400 / 1000

        /** Several Opus packets in one network packet (as the phone). */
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

        /** Inverse of [pack]; null = malformed. */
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
    }
}

/** G.711 μ-law, as the phone's CallAudio. */
object Ulaw {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    fun encode(sample: Short): Byte {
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

    fun decode(b: Byte): Short {
        val u = b.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        val magnitude = ((mantissa shl 3) + BIAS) shl exponent
        val sample = magnitude - BIAS
        return (if (sign != 0) -sample else sample).toShort()
    }
}
