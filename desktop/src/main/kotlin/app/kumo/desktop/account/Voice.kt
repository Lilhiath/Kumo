package app.kumo.desktop.account

import app.kumo.desktop.peer.FileInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.sourceforge.jaad.aac.Decoder
import net.sourceforge.jaad.aac.SampleBuffer
import org.jcodec.codecs.aac.AACUtils
import org.jcodec.common.io.ByteBufferSeekableByteChannel
import org.jcodec.common.io.NIOUtils
import org.jcodec.containers.mp4.MP4TrackType
import org.jcodec.containers.mp4.demuxer.MP4Demuxer
import org.jcodec.containers.mp4.demuxer.MP4DemuxerTrack
import java.io.IOException
import java.nio.ByteBuffer
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

/**
 * Voice notes as the phone records them (AAC in MP4), decoded ONLY by pure-Java code (jcodec's
 * MP4 demuxer and its JAAD AAC decoder), never by native codecs: a crafted file can at worst
 * raise an exception, not corrupt memory.
 *
 * Bounded before and during decoding: the input size, the MP4 structure (checked by [checkMp4]
 * before jcodec sees it, so no table can make it allocate more than the file holds), sample rate,
 * channels, frame size and duration. The sound is produced piece by piece and goes straight to
 * the sound card: no decoded copy in memory as a whole, nothing ever written to disk.
 */
object VoiceDecoder {
    const val MAX_INPUT = 16 * 1024 * 1024
    const val MAX_SECONDS = 30 * 60
    private const val MAX_FRAME = 64 * 1024
    private const val MAX_BOXES = 4_096
    private const val MAX_DEPTH = 12

    class Format(val sampleRate: Int, val channels: Int)

    /**
     * Calls [sink] with 16-bit little-endian PCM, until the end or until it returns false.
     * Returns the decoded duration in seconds. Any malformed input → IOException.
     */
    fun decode(m4a: ByteArray, sink: (Format, ByteArray) -> Boolean): Double {
        if (m4a.size > MAX_INPUT) throw IOException("voice note too large")
        // Recorded on a desktop: Opus in Ogg (see OggOpus), same bounds.
        if (OggOpus.isOgg(m4a)) return OggOpus.decode(m4a, MAX_SECONDS, sink)
        checkMp4(m4a)
        val track: MP4DemuxerTrack
        val decoder: Decoder
        try {
            val demuxer = MP4Demuxer.createRawMP4Demuxer(ByteBufferSeekableByteChannel.readFromByteBuffer(ByteBuffer.wrap(m4a)))
            track = demuxer.tracks.firstOrNull { it.type == MP4TrackType.SOUND } as? MP4DemuxerTrack ?: throw IOException("no audio track")
            val entry = track.sampleEntries?.firstOrNull() ?: throw IOException("no audio track")
            val config = AACUtils.getCodecPrivate(entry) ?: throw IOException("not AAC")
            if (config.remaining() !in 2..64) throw IOException("bad AAC config")
            decoder = Decoder(NIOUtils.toArray(config))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // Anything thrown by the parsers on bad input (index, state, arithmetic...).
            throw IOException("not a valid voice note", e)
        }
        val out = SampleBuffer().apply { isBigEndian = false }
        val storage = ByteBuffer.allocate(MAX_FRAME)
        var format: Format? = null
        var frames = 0L
        while (true) {
            val pcm = try {
                storage.clear()
                val packet = track.getNextFrame(storage) ?: break
                val data = packet.data
                if (data.remaining() > MAX_FRAME) throw IOException("frame too large")
                decoder.decodeFrame(NIOUtils.toArray(data), out)
                if (out.isBigEndian) out.isBigEndian = false
                out.data
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("not a valid voice note", e)
            }
            val rate = out.sampleRate
            val channels = out.channels
            if (rate !in 8_000..96_000 || channels !in 1..2 || out.bitsPerSample != 16) throw IOException("unsupported audio format")
            val f = format ?: Format(rate, channels).also { format = it }
            if (f.sampleRate != rate || f.channels != channels) throw IOException("audio format changed")
            frames += pcm.size / (2 * channels)
            if (frames > MAX_SECONDS.toLong() * rate) throw IOException("voice note too long")
            if (pcm.isNotEmpty() && !sink(f, pcm)) break
        }
        return format?.let { frames.toDouble() / it.sampleRate } ?: 0.0
    }

    /**
     * Walks the MP4 boxes before the real parser does: every box must fit in its parent, and every
     * sample table must hold as many entries as it declares (a table can't claim a billion entries
     * with a few bytes, which would make the parser allocate gigabytes).
     */
    fun checkMp4(b: ByteArray) = Mp4Check(b).walk(0, b.size, 0)

    private class Mp4Check(private val b: ByteArray) {
        private var boxes = 0

        private fun u32(at: Int): Long = ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or
            ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)

        fun walk(start: Int, end: Int, depth: Int) {
            if (depth > MAX_DEPTH) throw IOException("MP4 nested too deep")
            var at = start
            while (at < end) {
                if (++boxes > MAX_BOXES) throw IOException("too many MP4 boxes")
                if (end - at < 8) throw IOException("truncated MP4 box")
                var size = u32(at)
                val type = String(b, at + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) {
                    if (end - at < 16) throw IOException("truncated MP4 box")
                    size = (u32(at + 8) shl 32) or u32(at + 12)
                    header = 16
                } else if (size == 0L) {
                    size = (end - at).toLong()
                }
                if (size < header || size > end - at) throw IOException("MP4 box out of bounds")
                val payload = at + header
                val boxEnd = (at + size).toInt()
                when (type) {
                    "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof", "traf" -> walk(payload, boxEnd, depth + 1)
                    "stsz" -> table(payload, boxEnd, countAt = 8, entry = 4, skipIfNonZeroAt = 4)
                    "stco", "stss", "stps" -> table(payload, boxEnd, countAt = 4, entry = 4)
                    "co64", "stts", "ctts" -> table(payload, boxEnd, countAt = 4, entry = 8)
                    "stsc" -> table(payload, boxEnd, countAt = 4, entry = 12)
                    "stsd" -> table(payload, boxEnd, countAt = 4, entry = 8) // each entry is at least a box header
                }
                at = boxEnd
            }
        }
        /** A full box with an entry count: the entries it declares must really be inside it. */
        private fun table(payload: Int, end: Int, countAt: Int, entry: Int, skipIfNonZeroAt: Int? = null) {
            if (end - payload < countAt + 4) throw IOException("truncated MP4 table")
            // stsz with a fixed sample size has no per-sample entries.
            if (skipIfNonZeroAt != null && u32(payload + skipIfNonZeroAt) != 0L) return
            val count = u32(payload + countAt)
            if (count * entry > (end - payload - countAt - 4).toLong()) throw IOException("MP4 table larger than its box")
        }
    }
}

/**
 * Plays one voice note at a time. Decoding runs on its own thread; a watchdog stops the playback
 * (and marks the note as unplayable) if the decoder stops making progress.
 */
object VoicePlayer {
    /** A voice note of one account (message ids restart from 1 in every account). */
    data class Note(val files: AttachmentStore, val messageId: Long)

    private val _playing = MutableStateFlow<Note?>(null)
    /** The note being played, if any. */
    val playing: StateFlow<Note?> = _playing.asStateFlow()
    private val _failed = MutableStateFlow<Set<Note>>(emptySet())
    /** Notes that could not be played (bad file, no audio device). */
    val failed: StateFlow<Set<Note>> = _failed.asStateFlow()

    private class Playback(val note: Note) {
        @Volatile var stopped = false
        @Volatile var progress = System.currentTimeMillis()
        @Volatile var line: SourceDataLine? = null
    }

    @Volatile private var current: Playback? = null

    fun toggle(files: AttachmentStore, messageId: Long, f: FileInfo) {
        val note = Note(files, messageId)
        if (current?.note == note) { stop(); return }
        stop()
        if (!f.available || f.size > VoiceDecoder.MAX_INPUT) { fail(note); return }
        val p = Playback(note)
        current = p
        _playing.value = note
        Thread.ofPlatform().daemon().name("kumo-voice").start { play(files, f, p) }
        Thread.ofVirtual().start { watch(p) }
    }

    fun stop() {
        val p = current ?: return
        p.stopped = true
        runCatching { p.line?.stop(); p.line?.close() }
        current = null
        _playing.value = null
    }

    private fun play(files: AttachmentStore, f: FileInfo, p: Playback) {
        var bytes: ByteArray? = null
        try {
            bytes = files.openInput(f.ref!!, f.key!!).use { it.readNBytes(VoiceDecoder.MAX_INPUT + 1) }
            VoiceDecoder.decode(bytes) { format, pcm ->
                if (p.stopped) return@decode false
                val line = p.line ?: AudioSystem.getSourceDataLine(AudioFormat(format.sampleRate.toFloat(), 16, format.channels, true, false)).also {
                    it.open(); it.start(); p.line = it
                }
                p.progress = System.currentTimeMillis()
                line.write(pcm, 0, pcm.size)
                p.progress = System.currentTimeMillis()
                !p.stopped
            }
            if (!p.stopped) p.line?.drain()
        } catch (_: Throwable) {
            // Malformed file, no audio device, or a decoder error (even OutOfMemoryError /
            // StackOverflowError): this note is marked as unplayable, nothing else is affected.
            if (!p.stopped) fail(p.note)
        } finally {
            bytes?.fill(0)
            runCatching { p.line?.close() }
            if (current === p) { current = null; _playing.value = null }
        }
    }

    private fun watch(p: Playback) {
        while (!p.stopped && current === p) {
            Thread.sleep(500)
            if (System.currentTimeMillis() - p.progress > STALL_MS && current === p) {
                fail(p.note)
                stop()
            }
        }
    }

    private fun fail(note: Note) { _failed.value = _failed.value + note }

    private const val STALL_MS = 5_000L
}
