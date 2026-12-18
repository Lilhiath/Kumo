package app.kumo.desktop.account

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom

/**
 * Voice notes recorded on the desktop: Opus (Concentus, a pure-Java port of libopus) in an Ogg
 * container written and read by this file (RFC 3533 / RFC 7845). The phones play them as voice
 * notes (".ogg" → audio/ogg). Reading is bounded like the MP4 path: size, one logical stream,
 * page and packet sizes, CRC, channels, duration.
 */
object OggOpus {
    const val RATE = 48_000
    /** 20 ms at 48 kHz. */
    const val FRAME = 960
    private const val BITRATE = 24_000
    private const val MAX_PACKET = 4_000 // an Opus packet is at most 1275 bytes per frame, 120 ms
    private const val MAX_PAGES = 200_000
    private const val MAX_FRAME_OUT = 5_760 // 120 ms at 48 kHz

    /** Mono 48 kHz encoder: feed it 20 ms frames, then [finish] for the whole file. */
    class Writer {
        private val encoder = OpusEncoder(RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
            bitrate = BITRATE
            setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
            complexity = 8
        }
        private val preSkip = encoder.lookahead
        private val out = ByteArrayOutputStream()
        private val serial = SecureRandom().nextInt()
        private var sequence = 0
        private var granule = 0L
        private val pending = mutableListOf<ByteArray>()
        private val packet = ByteArray(MAX_PACKET)
        var samples = 0L
            private set

        init {
            val head = ByteArrayOutputStream().apply {
                write("OpusHead".toByteArray()); write(1); write(1)
                le16(preSkip); le32(RATE); le16(0); write(0)
            }.toByteArray()
            page(listOf(head), granule = 0, flags = 2)
            val vendor = "Kumo".toByteArray()
            val tags = ByteArrayOutputStream().apply { write("OpusTags".toByteArray()); le32(vendor.size); write(vendor); le32(0) }.toByteArray()
            page(listOf(tags), granule = 0, flags = 0)
        }

        /** One 20 ms frame of 16-bit mono samples ([FRAME] of them). */
        fun frame(pcm: ShortArray) {
            require(pcm.size == FRAME)
            val n = encoder.encode(pcm, 0, FRAME, packet, 0, packet.size)
            pending += packet.copyOf(n)
            samples += FRAME
            granule += FRAME
            if (pending.size >= 50) flush(last = false) // about one page per second
        }

        fun finish(): ByteArray {
            flush(last = true)
            return out.toByteArray()
        }

        private fun flush(last: Boolean) {
            if (pending.isEmpty() && !last) return
            page(pending.toList(), granule + preSkip, if (last) 4 else 0)
            pending.clear()
        }

        private fun page(packets: List<ByteArray>, granule: Long, flags: Int) {
            val lacing = ByteArrayOutputStream()
            val body = ByteArrayOutputStream()
            for (p in packets) {
                var left = p.size
                while (left >= 255) { lacing.write(255); left -= 255 }
                lacing.write(left)
                body.write(p)
            }
            val lace = lacing.toByteArray()
            check(lace.size <= 255)
            val header = ByteArrayOutputStream().apply {
                write("OggS".toByteArray()); write(0); write(flags)
                le64(granule); le32(serial); le32(sequence++); le32(0); write(lace.size); write(lace)
            }.toByteArray()
            val pageBytes = header + body.toByteArray()
            val crc = crc(pageBytes)
            pageBytes[22] = crc.toByte(); pageBytes[23] = (crc ushr 8).toByte(); pageBytes[24] = (crc ushr 16).toByte(); pageBytes[25] = (crc ushr 24).toByte()
            out.write(pageBytes)
        }
    }

    fun isOgg(b: ByteArray) = b.size >= 4 && b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() && b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()

    /** Same contract as [VoiceDecoder.decode]: 16-bit little-endian PCM to [sink]; any malformed input → IOException. */
    fun decode(b: ByteArray, maxSeconds: Int, sink: (VoiceDecoder.Format, ByteArray) -> Boolean): Double {
        var at = 0
        var serial: Int? = null
        var pages = 0
        var packetIndex = 0
        var channels = 0
        var preSkip = 0
        var decoder: OpusDecoder? = null
        val partial = ByteArrayOutputStream()
        val pcm = ShortArray(MAX_FRAME_OUT * 2)
        var frames = 0L
        var stop = false
        while (at < b.size && !stop) {
            if (++pages > MAX_PAGES) throw IOException("too many Ogg pages")
            if (b.size - at < 27 || !isOgg(b.copyOfRange(at, at + 4))) throw IOException("bad Ogg page")
            if (b[at + 4].toInt() != 0) throw IOException("unknown Ogg version")
            val s = u32(b, at + 14)
            if (serial == null) serial = s else if (serial != s) throw IOException("more than one Ogg stream")
            val segments = b[at + 26].toInt() and 0xFF
            val headerLen = 27 + segments
            if (b.size - at < headerLen) throw IOException("truncated Ogg page")
            var bodyLen = 0
            for (i in 0 until segments) bodyLen += b[at + 27 + i].toInt() and 0xFF
            if (b.size - at - headerLen < bodyLen) throw IOException("truncated Ogg page")
            val page = b.copyOfRange(at, at + headerLen + bodyLen)
            val declared = u32(page, 22)
            page[22] = 0; page[23] = 0; page[24] = 0; page[25] = 0
            if (crc(page) != declared) throw IOException("Ogg checksum mismatch")
            var pos = headerLen
            for (i in 0 until segments) {
                val len = b[at + 27 + i].toInt() and 0xFF
                partial.write(page, pos, len)
                pos += len
                if (partial.size() > MAX_PACKET) throw IOException("Opus packet too large")
                if (len == 255) continue
                val packet = partial.toByteArray()
                partial.reset()
                when (packetIndex++) {
                    0 -> {
                        if (packet.size < 19 || String(packet, 0, 8, Charsets.ISO_8859_1) != "OpusHead" || (packet[8].toInt() and 0xF0) != 0) throw IOException("not Opus")
                        channels = packet[9].toInt() and 0xFF
                        if (channels !in 1..2 || packet[18].toInt() != 0) throw IOException("unsupported Opus channels")
                        preSkip = (packet[10].toInt() and 0xFF) or ((packet[11].toInt() and 0xFF) shl 8)
                        decoder = try { OpusDecoder(RATE, channels) } catch (e: Exception) { throw IOException("bad Opus header", e) }
                    }
                    1 -> if (packet.size < 8 || String(packet, 0, 8, Charsets.ISO_8859_1) != "OpusTags") throw IOException("missing Opus tags")
                    else -> {
                        val d = decoder ?: throw IOException("not Opus")
                        val n = try {
                            d.decode(packet, 0, packet.size, pcm, 0, MAX_FRAME_OUT, false)
                        } catch (e: Exception) {
                            throw IOException("bad Opus packet", e)
                        }
                        if (n !in 0..MAX_FRAME_OUT) throw IOException("bad Opus packet")
                        var from = 0
                        if (preSkip > 0) { from = minOf(preSkip, n); preSkip -= from }
                        frames += n - from
                        if (frames > maxSeconds.toLong() * RATE) throw IOException("voice note too long")
                        if (n > from) {
                            val out = ByteArray((n - from) * channels * 2)
                            var o = 0
                            for (k in from * channels until n * channels) { val v = pcm[k].toInt(); out[o++] = v.toByte(); out[o++] = (v shr 8).toByte() }
                            if (!sink(VoiceDecoder.Format(RATE, channels), out)) { stop = true; break }
                        }
                    }
                }
            }
            at += headerLen + bodyLen
        }
        if (packetIndex < 2) throw IOException("not Opus")
        return frames.toDouble() / RATE
    }

    private fun u32(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
        ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun ByteArrayOutputStream.le16(v: Int) { write(v); write(v ushr 8) }
    private fun ByteArrayOutputStream.le32(v: Int) { le16(v); le16(v ushr 16) }
    private fun ByteArrayOutputStream.le64(v: Long) { le32(v.toInt()); le32((v ushr 32).toInt()) }

    private val CRC = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
        r
    }

    /** Ogg's CRC-32 (polynomial 0x04C11DB7, not reflected, initial value 0). */
    private fun crc(b: ByteArray): Int {
        var c = 0
        for (x in b) c = (c shl 8) xor CRC[((c ushr 24) xor (x.toInt() and 0xFF)) and 0xFF]
        return c
    }
}
