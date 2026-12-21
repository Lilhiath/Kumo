package app.kumo.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.kumo.desktop.link.LinkedChats
import app.kumo.desktop.link.MsgItem
import app.kumo.desktop.link.Transfer
import com.example.tuio.link.LinkProtocol
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Images received from the phone, decoded, in memory only. They are JPEGs the phone re-encoded
 * itself: this computer never decodes an image file as a contact sent it.
 */
object MediaCache {
    private const val MAX = 120
    private val map = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > MAX
    }

    @Synchronized fun get(key: String): ImageBitmap? = map[key]
    @Synchronized private fun put(key: String, v: ImageBitmap) { map[key] = v }
    @Synchronized fun clear() = map.clear()

    /** Thumbnail ([LinkProtocol.W_THUMB]) or large view ([LinkProtocol.W_VIEW]) of a message. */
    suspend fun image(chats: LinkedChats, chat: Long, id: Long, what: String): ImageBitmap? {
        val key = "$chat:$id:$what"
        get(key)?.let { return it }
        val max = if (what == LinkProtocol.W_THUMB) 2 shl 20 else 12 shl 20
        val bytes = chats.fetchBytes(id, what, max) ?: return null
        val img = runCatching { org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull() ?: return null
        put(key, img)
        return img
    }
}

/** Voice notes: 16 kHz mono PCM decoded by the phone, played from memory. */
object VoicePlayer {
    private val _playing = MutableStateFlow<Long?>(null)
    /** Message being played. */
    val playing: StateFlow<Long?> = _playing.asStateFlow()
    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()
    @Volatile private var thread: Thread? = null

    fun play(id: Long, pcm: ByteArray) {
        stop()
        val format = AudioFormat(LinkProtocol.PCM_RATE.toFloat(), 16, 1, true, false)
        val step = LinkProtocol.PCM_RATE * 2 / 10 // 100 ms
        val t = Thread {
            val me = Thread.currentThread()
            try {
                AudioSystem.getSourceDataLine(format).use { line ->
                    line.open(format, step * 4)
                    line.start()
                    var o = 0
                    while (o < pcm.size && thread === me) {
                        val n = minOf(step, pcm.size - o) and 1.inv()
                        if (n <= 0) break
                        line.write(pcm, o, n)
                        o += n
                        _progress.value = o.toFloat() / pcm.size
                    }
                    if (thread === me) line.drain() else line.flush()
                    line.stop()
                }
            } catch (_: Exception) {
                // No audio device or line busy: simply stops.
            } finally {
                if (thread === me) { thread = null; _playing.value = null }
            }
        }
        t.isDaemon = true
        thread = t
        _progress.value = 0f
        _playing.value = id
        t.start()
    }

    fun stop() {
        thread = null
        _playing.value = null
    }
}

/**
 * Originals saved where the user chooses (the only plaintext copy this computer ever writes, on
 * explicit request, like "Save" on the phone). Written to a ".part" file and renamed when complete.
 */
object Saves {
    private val _progress = MutableStateFlow<Map<Long, Float>>(emptyMap())
    /** Message id → fraction saved (0..1), while saving. */
    val progress: StateFlow<Map<Long, Float>> = _progress.asStateFlow()
    private val _failed = MutableStateFlow<Set<Long>>(emptySet())
    val failed: StateFlow<Set<Long>> = _failed.asStateFlow()

    fun save(chats: LinkedChats, m: MsgItem) {
        if (m.id in _progress.value) return
        val dialog = FileDialog(null as Frame?, t("Salva"), FileDialog.SAVE).apply { file = defaultName(m) }
        dialog.isVisible = true
        val dir = dialog.directory ?: return
        val name = dialog.file ?: return
        val target = File(dir, name)
        val part = File(dir, "$name.part")
        val out = runCatching { FileOutputStream(part) }.getOrNull() ?: run { _failed.update { it + m.id }; return }
        _failed.update { it - m.id }
        _progress.update { it + (m.id to 0f) }
        var written = 0L
        var total = m.size
        var done = false
        var req: String? = null
        fun finish(ok: Boolean) {
            if (done) return
            done = true
            runCatching { out.close() }
            // Marked as downloaded before it gets its name (Windows), as in the desktop account.
            if (ok) SafeFiles.markDownloaded(part)
            val moved = ok && runCatching {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            if (!moved) { part.delete(); _failed.update { it + m.id } }
            _progress.update { it - m.id }
        }
        req = chats.fetch(m.id, LinkProtocol.W_FILE, object : Transfer {
            override fun begin(size: Long, mime: String, name: String) { if (size > 0) total = size }
            override fun data(bytes: ByteArray) {
                // Disk full or folder gone: stop the phone too.
                runCatching { out.write(bytes) }.onFailure { req?.let(chats::cancel); finish(false); return }
                written += bytes.size
                if (total > 0) _progress.update { it + (m.id to (written.toFloat() / total).coerceAtMost(1f)) }
            }
            override fun end() = finish(true)
            override fun fail() = finish(false)
        })
    }

    /** A program or script: the UI asks for a confirmation before [save]. */
    fun isRisky(m: MsgItem): Boolean = m.kind == LinkProtocol.K_FILE && SafeFiles.isRisky(defaultName(m))

    /** The name shown for a file from the phone (the sender chose it): safe to display. */
    fun displayName(m: MsgItem): String = defaultName(m)

    private fun defaultName(m: MsgItem): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(m.at))
        val raw = when (m.kind) {
            LinkProtocol.K_FILE -> m.text.ifBlank { "file_$stamp" }
            LinkProtocol.K_PHOTO -> "Kumo_foto_$stamp${ext(m.mime, "jpg")}"
            LinkProtocol.K_VIDEO -> "Kumo_video_$stamp${ext(m.mime, "mp4")}"
            LinkProtocol.K_VOICE -> "Kumo_vocale_$stamp${ext(m.mime, "m4a")}"
            else -> "Kumo_$stamp"
        }
        // The name comes from a contact: no path parts, bidi tricks, trailing dots or device names.
        return SafeFiles.name(raw, fallback = "Kumo_$stamp")
    }

    private fun ext(mime: String?, fallback: String) = "." + when (mime?.lowercase()) {
        "image/jpeg" -> "jpg"; "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"; "image/heic" -> "heic"
        "video/mp4" -> "mp4"; "video/webm" -> "webm"; "video/3gpp" -> "3gp"; "video/quicktime" -> "mov"
        "audio/mp4", "audio/aac", "audio/m4a" -> "m4a"; "audio/ogg" -> "ogg"; "audio/mpeg" -> "mp3"
        else -> fallback
    }
}

/** "1,2 MB" style size. */
fun humanSize(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
}

/** As [humanSize], with "0 B" instead of nothing (totals). */
fun sizeOf(bytes: Long): String = humanSize(bytes).ifEmpty { "0 B" }
