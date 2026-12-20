package app.kumo.desktop.account

import app.kumo.desktop.peer.FileInfo
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import org.apache.commons.imaging.Imaging
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Files of the desktop account: import for sending, safe decoding of photos, export on "Save...". */
object AccountFiles {

    /** Encrypts a file picked by the user into the store and queues its announcement. */
    /** [groups] given = [contactId] is a group chat: the file goes to its members, signed. */
    fun send(
        store: PeerStore, contactId: Long, source: File, groups: app.kumo.desktop.peer.GroupStore? = null,
        options: SendOptions = SendOptions(),
    ) {
        val size = source.length()
        require(source.isFile && size in 0..PeerWire.MAX_FILE_SIZE) { "file too large" }
        import(store, contactId, PeerWire.fileName(source.name), groups, options) { source.inputStream() }
    }

    /** Caption, timer and "view once" (1:1 and Vault only; groups send plain files for now). */
    data class SendOptions(val caption: String? = null, val expireMs: Long? = null, val viewOnce: Boolean = false)

    /**
     * Forwards a message to another chat (or the Vault): a text as new text, a file as a new
     * encrypted copy (new key) of the one here. "View once" photos are never forwarded.
     */
    fun forward(store: PeerStore, m: app.kumo.desktop.peer.ChatMessage, targetId: Long, groups: app.kumo.desktop.peer.GroupStore?) {
        require(m.viewOnce == 0 && m.kind != "NOTICE")
        val f = m.file
        if (f == null) {
            // A location stays a location (group texts drop the invisible markers of pasted text).
            val place = app.kumo.desktop.peer.Locations.parse(m.body)
            val ok = when {
                groups != null && place != null -> groups.sendLocation(targetId, place.lat, place.lon, place.label)
                groups != null -> groups.sendText(targetId, m.body)
                else -> store.sendText(targetId, m.body)
            }
            if (!ok) throw IOException("not sent")
            return
        }
        require(f.available) { "file not here" }
        import(store, targetId, f.name, groups, SendOptions(caption = f.caption)) { store.files.openInput(f.ref!!, f.key!!) }
    }

    /** A voice note recorded here: from memory straight into the encrypted store (never a plain file). */
    fun sendVoice(store: PeerStore, contactId: Long, ogg: ByteArray, groups: app.kumo.desktop.peer.GroupStore? = null) {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(java.util.Date())
        import(store, contactId, "Vocale_$stamp.ogg", groups, SendOptions()) { ogg.inputStream() }
    }

    private fun import(
        store: PeerStore, contactId: Long, name: String, groups: app.kumo.desktop.peer.GroupStore?, options: SendOptions,
        open: () -> java.io.InputStream,
    ) {
        val sealed = store.files.newSealed()
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            var copied = 0L
            store.files.openOutput(sealed).use { out ->
                open().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > PeerWire.MAX_FILE_SIZE) throw IOException("file too large")
                        sha.update(buf, 0, n); out.write(buf, 0, n)
                    }
                }
            }
            store.files.commit(sealed.ref)
            if (groups != null) {
                if (!groups.sendFile(contactId, sealed.ref, sealed.key, name, PeerWire.mimeFor(name), copied, sha.digest())) throw IOException("not in the group")
            } else store.sendFile(
                contactId, sealed.ref, sealed.key, name, PeerWire.mimeFor(name), copied, sha.digest(),
                caption = options.caption, expireMs = options.expireMs, viewOnce = options.viewOnce,
            )
        } catch (e: Exception) {
            store.files.discard(sealed.ref); store.files.delete(sealed.ref)
            throw e
        }
    }

    /**
     * A received photo, decoded with Commons Imaging (pure Java: a malicious image can at most
     * throw, never corrupt memory). Size checked from the header before decoding (no
     * decompression bombs); the result is scaled down to [maxSide]. Null if not decodable.
     */
    fun decodePhoto(store: PeerStore, f: FileInfo, maxSide: Int): BufferedImage? {
        if (!f.available || f.mime !in DECODABLE || f.size > MAX_DECODE_BYTES) return null
        return runCatching {
            val bytes = store.files.openInput(f.ref!!, f.key!!).use { it.readNBytes(MAX_DECODE_BYTES.toInt() + 1) }
            if (bytes.size > MAX_DECODE_BYTES) return null
            val dim = Imaging.getImageSize(bytes)
            if (dim.width <= 0 || dim.height <= 0 || dim.width.toLong() * dim.height > MAX_PIXELS) return null
            val img = Imaging.getBufferedImage(bytes)
            scale(img, maxSide)
        }.getOrNull()
    }

    /** A received or sent video for the player: decrypted piece by piece in memory, never to a file. */
    fun videoSource(store: PeerStore, f: FileInfo): app.kumo.desktop.media.MediaSource? {
        if (!f.available) return null
        val ref = f.ref!!; val key = f.key!!
        return runCatching { app.kumo.desktop.media.ChannelSource { store.files.openSeekable(ref, key) } }.getOrNull()
    }

    /**
     * An image file of this computer (a wallpaper the user picks), decoded with the same pure-Java
     * decoder and limits as received photos: the file may come from anywhere. Null if not decodable.
     */
    fun decodeLocalImage(file: File, maxSide: Int): BufferedImage? {
        if (!file.isFile || file.length() > MAX_DECODE_BYTES) return null
        return runCatching {
            val bytes = file.readBytes()
            val dim = Imaging.getImageSize(bytes)
            if (dim.width <= 0 || dim.height <= 0 || dim.width.toLong() * dim.height > MAX_PIXELS) return null
            scale(Imaging.getBufferedImage(bytes), maxSide)
        }.getOrNull()
    }

    /** Re-encoded as JPEG by Java's own encoder: nothing of the original file survives. */
    fun toJpeg(img: BufferedImage, quality: Float = 0.88f): ByteArray {
        val rgb = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply { drawImage(img, 0, 0, java.awt.Color.BLACK, null); dispose() }
        val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.createImageOutputStream(out).use { ios ->
            writer.output = ios
            val p = writer.defaultWriteParam.apply { compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality }
            writer.write(null, javax.imageio.IIOImage(rgb, null, null), p)
            writer.dispose()
        }
        return out.toByteArray()
    }

    private fun scale(img: BufferedImage, maxSide: Int): BufferedImage {
        val s = minOf(1.0, maxSide.toDouble() / maxOf(img.width, img.height))
        val w = maxOf(1, (img.width * s).toInt()); val h = maxOf(1, (img.height * s).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(img, 0, 0, w, h, null)
            dispose()
        }
        return out
    }

    /** Programs and scripts: saving them gets an explicit warning. */
    fun isRisky(name: String) = app.kumo.desktop.SafeFiles.isRisky(name)

    /**
     * "Save...": decrypts to [target] (through a .part file, renamed only when complete and
     * authenticated). On Windows the file is marked as downloaded from the Internet (Mark of the
     * Web) before it gets its name, so SmartScreen and Office open it with their protections.
     */
    fun export(store: PeerStore, f: FileInfo, target: File) {
        check(f.available)
        val part = File(target.parentFile, target.name + ".part")
        try {
            store.files.openInput(f.ref!!, f.key!!).use { input -> part.outputStream().use { input.copyTo(it) } }
            app.kumo.desktop.SafeFiles.markDownloaded(part)
            java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    /** Reads an NTFS alternate data stream (null if missing); for checks and tests. */
    internal fun readStream(file: File, stream: String): String? = app.kumo.desktop.SafeFiles.readStream(file, stream)

    private val DECODABLE = setOf("image/jpeg", "image/png", "image/gif", "image/bmp")
    private const val MAX_DECODE_BYTES = 16L * 1024 * 1024
    private const val MAX_PIXELS = 50_000_000L
}
