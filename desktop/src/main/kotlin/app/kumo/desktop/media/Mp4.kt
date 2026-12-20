package app.kumo.desktop.media

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Random-access plaintext of a video: a decrypting channel over an attachment, or bytes in memory. */
interface MediaSource : Closeable {
    val size: Long

    /** Reads up to [len] bytes at [pos]; fewer (or -1) only at the end. */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int

    /** An independent reader of the same data (one per decoder process: no shared position). */
    fun fork(): MediaSource
}

class BytesSource(private val bytes: ByteArray) : MediaSource {
    override val size: Long get() = bytes.size.toLong()
    override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos >= bytes.size) return -1
        val n = minOf(len.toLong(), bytes.size - pos).toInt()
        System.arraycopy(bytes, pos.toInt(), buf, off, n)
        return n
    }
    override fun fork(): MediaSource = this
    override fun close() {}
}

/** Over a seekable channel (Tink's decrypting one: every segment is authenticated as it is read). */
class ChannelSource(private val open: () -> SeekableByteChannel) : MediaSource {
    private val ch = open()
    override val size: Long = ch.size()
    @Synchronized override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos >= size) return -1
        ch.position(pos)
        val bb = ByteBuffer.wrap(buf, off, len)
        var total = 0
        while (bb.hasRemaining()) {
            val n = ch.read(bb)
            if (n < 0) break
            total += n
        }
        return if (total == 0) -1 else total
    }
    override fun fork(): MediaSource = ChannelSource(open)
    override fun close() = ch.close()
}

class Mp4Exception(msg: String) : IOException(msg)

/** What the player needs to know before starting the decoder. */
data class VideoInfo(
    /** Display size before rotation (0 = unknown). */
    val width: Int, val height: Int,
    /** Clockwise rotation from the track matrix: 0, 90, 180 or 270. */
    val rotation: Int,
    val durationMs: Long,
    val hasVideo: Boolean, val hasAudio: Boolean,
) {
    /** Size of the frames the decoder will output: rotated, fitted in [maxSide], even numbers. */
    fun outputSize(maxSide: Int = 1280): Pair<Int, Int> {
        var w = width.takeIf { it in 16..16384 } ?: 640
        var h = height.takeIf { it in 16..16384 } ?: 360
        if (rotation == 90 || rotation == 270) { val t = w; w = h; h = t }
        val scale = minOf(1.0, maxSide.toDouble() / maxOf(w, h))
        fun even(v: Double) = (v.roundToInt() / 2 * 2).coerceAtLeast(16)
        return even(w * scale) to even(h * scale)
    }
}

/**
 * MP4/MOV container work done in Kotlin (memory-safe), before anything reaches the native decoder:
 * the box layout is checked, track info read, and a file whose index (moov) is at the end (as
 * Android writes them) is streamed with the index first ("faststart"), its chunk offsets moved,
 * because the decoder reads from a pipe and can't seek back. Only ftyp, moov and mdat are passed on.
 */
object Mp4 {
    private const val MAX_MOOV = 64 shl 20
    private const val MAX_BOXES = 10_000
    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")

    sealed interface Part
    class Bytes(val data: ByteArray) : Part
    class Range(val pos: Long, val len: Long) : Part

    class Plan(val info: VideoInfo, val parts: List<Part>)

    private class Box(val type: String, val pos: Long, val size: Long, val header: Int)

    fun plan(src: MediaSource): Plan {
        val boxes = topLevel(src)
        val moovs = boxes.filter { it.type == "moov" }
        if (moovs.size != 1) throw Mp4Exception("moov boxes: ${moovs.size}")
        val moov = moovs[0]
        if (moov.size > MAX_MOOV || moov.header != 8) throw Mp4Exception("bad moov")
        val mdats = boxes.filter { it.type == "mdat" }
        if (mdats.isEmpty()) throw Mp4Exception("no mdat")
        val moovBytes = readFully(src, moov.pos, moov.size.toInt())
        val info = info(moovBytes)
        val ftyp = boxes.firstOrNull { it.type == "ftyp" }
        if (boxes.indexOf(moov) < boxes.indexOf(mdats[0])) {
            // Already index first (also fragmented files): passed as they are.
            return Plan(info, listOf(Range(0, src.size)))
        }
        if (boxes.any { it.type == "moof" }) throw Mp4Exception("fragmented with moov at the end")
        val head = ftyp?.size ?: 0L
        var at = head + moov.size
        val deltas = mdats.map { m -> Triple(m.pos, m.pos + m.size, at - m.pos).also { at += m.size } }
        patchOffsets(moovBytes, 8, moovBytes.size, deltas)
        val parts = mutableListOf<Part>()
        if (ftyp != null) parts += Range(ftyp.pos, ftyp.size)
        parts += Bytes(moovBytes)
        mdats.forEach { parts += Range(it.pos, it.size) }
        return Plan(info, parts)
    }

    /** Writes [plan] to [out] (a decoder's stdin), reading from [src]. */
    fun stream(src: MediaSource, plan: Plan, out: OutputStream, stop: () -> Boolean) {
        val buf = ByteArray(64 shl 10)
        for (p in plan.parts) {
            if (stop()) return
            when (p) {
                is Bytes -> out.write(p.data)
                is Range -> {
                    var pos = p.pos
                    val end = p.pos + p.len
                    while (pos < end && !stop()) {
                        val n = src.read(pos, buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                        if (n <= 0) throw Mp4Exception("short read")
                        out.write(buf, 0, n)
                        pos += n
                    }
                }
            }
        }
        out.flush()
    }

    private fun topLevel(src: MediaSource): List<Box> {
        val out = mutableListOf<Box>()
        val h = ByteArray(16)
        var pos = 0L
        while (pos < src.size) {
            if (out.size >= MAX_BOXES) throw Mp4Exception("too many boxes")
            if (src.size - pos < 8) break // trailing padding
            if (readInto(src, pos, h, 8) < 8) throw Mp4Exception("short header")
            var size = u32(h, 0)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (readInto(src, pos, h, 16) < 16) throw Mp4Exception("short header")
                size = ByteBuffer.wrap(h, 8, 8).long
                header = 16
            } else if (size == 0L) size = src.size - pos
            if (size < header || size > src.size - pos) throw Mp4Exception("bad box")
            out += Box(type, pos, size, header)
            pos += size
        }
        return out
    }

    private fun info(moov: ByteArray): VideoInfo {
        var durationMs = 0L
        var w = 0; var h = 0; var rot = 0
        var video = false; var audio = false
        children(moov, 8, moov.size) { type, s, e ->
            when (type) {
                "mvhd" -> durationMs = mvhdDuration(moov, s, e)
                "trak" -> {
                    var tk: IntArray? = null
                    var handler = ""
                    children(moov, s, e) { t2, s2, e2 ->
                        if (t2 == "tkhd") tk = tkhd(moov, s2, e2)
                        if (t2 == "mdia") children(moov, s2, e2) { t3, s3, e3 ->
                            if (t3 == "hdlr" && e3 - s3 >= 12) handler = String(moov, s3 + 8, 4, Charsets.ISO_8859_1)
                        }
                    }
                    if (handler == "vide" && !video) { video = true; tk?.let { w = it[0]; h = it[1]; rot = it[2] } }
                    if (handler == "soun") audio = true
                }
            }
        }
        return VideoInfo(w, h, rot, durationMs, video, audio)
    }

    private fun mvhdDuration(b: ByteArray, s: Int, e: Int): Long {
        if (e - s < 4) return 0
        val v1 = b[s].toInt() == 1
        val need = if (v1) 4 + 8 + 8 + 4 + 8 else 4 + 4 + 4 + 4 + 4
        if (e - s < need) return 0
        val scale = if (v1) u32(b, s + 20) else u32(b, s + 12)
        val dur = if (v1) ByteBuffer.wrap(b, s + 24, 8).long else u32(b, s + 16)
        if (scale <= 0 || dur < 0 || dur == 0xFFFFFFFFL) return 0
        return (dur.toDouble() * 1000 / scale).toLong().coerceIn(0, 24L * 3600 * 1000)
    }

    /** width, height, rotation of a tkhd. */
    private fun tkhd(b: ByteArray, s: Int, e: Int): IntArray? {
        if (e - s < 4) return null
        val m = s + if (b[s].toInt() == 1) 4 + 32 + 16 else 4 + 20 + 16
        if (e - m < 36 + 8) return null
        val a = ByteBuffer.wrap(b, m, 4).int.toDouble()
        val bb = ByteBuffer.wrap(b, m + 4, 4).int.toDouble()
        val deg = Math.toDegrees(atan2(bb, a)).roundToInt()
        val rot = ((deg + 360 + 45) / 90 * 90) % 360
        val w = (u32(b, m + 36) shr 16).toInt()
        val h = (u32(b, m + 40) shr 16).toInt()
        return intArrayOf(w, h, rot)
    }

    /** Moves every stco/co64 entry in the payload [s, e) by the delta of the mdat it points into. */
    private fun patchOffsets(b: ByteArray, s: Int, e: Int, deltas: List<Triple<Long, Long, Long>>) {
        fun moved(o: Long): Long {
            val d = deltas.firstOrNull { o >= it.first && o < it.second } ?: throw Mp4Exception("chunk outside mdat")
            return o + d.third
        }
        children(b, s, e) { type, cs, ce ->
            when (type) {
                in CONTAINERS -> patchOffsets(b, cs, ce, deltas)
                "stco", "co64" -> {
                    if (ce - cs < 8) throw Mp4Exception("short $type")
                    val n = u32(b, cs + 4)
                    val width = if (type == "stco") 4 else 8
                    if (n * width > ce - cs - 8) throw Mp4Exception("bad $type count")
                    for (i in 0 until n.toInt()) {
                        val at = cs + 8 + i * width
                        if (width == 4) {
                            val v = moved(u32(b, at))
                            if (v > 0xFFFFFFFFL) throw Mp4Exception("offset overflow")
                            ByteBuffer.wrap(b, at, 4).putInt(v.toInt())
                        } else ByteBuffer.wrap(b, at, 8).putLong(moved(ByteBuffer.wrap(b, at, 8).long))
                    }
                }
            }
        }
    }

    /** Child boxes of the payload [s, e): type, payload start, payload end. */
    private fun children(b: ByteArray, s: Int, e: Int, f: (String, Int, Int) -> Unit) {
        var p = s
        var count = 0
        while (e - p >= 8) {
            if (++count > MAX_BOXES) throw Mp4Exception("too many boxes")
            var size = u32(b, p)
            var header = 8
            if (size == 1L) {
                if (e - p < 16) throw Mp4Exception("short box")
                size = ByteBuffer.wrap(b, p + 8, 8).long; header = 16
            } else if (size == 0L) size = (e - p).toLong()
            if (size < header || size > e - p) throw Mp4Exception("bad box")
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            f(type, p + header, p + size.toInt())
            p += size.toInt()
        }
    }

    private fun u32(b: ByteArray, at: Int): Long = ByteBuffer.wrap(b, at, 4).int.toLong() and 0xFFFFFFFFL

    private fun readInto(src: MediaSource, pos: Long, buf: ByteArray, len: Int): Int {
        var got = 0
        while (got < len) {
            val n = src.read(pos + got, buf, got, len - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    private fun readFully(src: MediaSource, pos: Long, len: Int): ByteArray {
        val b = ByteArray(len)
        if (readInto(src, pos, b, len) != len) throw Mp4Exception("short read")
        return b
    }
}
