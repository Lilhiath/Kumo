package com.example.tuio.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Tink's channel cannot report its size (size()) before the first read, and the video/audio player
 * asks for it right when opening: without this, playback failed silently (black videos, silent
 * voice messages). We read one byte and seek back to the start.
 */
internal fun primeSeekable(channel: SeekableByteChannel): SeekableByteChannel {
    try {
        channel.read(ByteBuffer.allocate(1))
        channel.position(0)
    } catch (e: Exception) {
        runCatching { channel.close() }
        throw e
    }
    return channel
}

/** Metadata of a file imported into the encrypted store. */
class ImportedFile(val uuid: String, val name: String, val mime: String, val size: Long, val sha256: ByteArray)

/**
 * Encrypted attachment store.
 *
 * Each file is stream-encrypted (AES-256-GCM with HKDF, 4 KB segments) with a key that is itself
 * protected by the Android Keystore. Even with file-system access, images and documents cannot be
 * read. Plaintext files exist only, temporarily, when the user chooses to open them with another
 * app.
 */
class AttachmentStore(
    private val context: Context,
    /** False only on an old installation whose vault keyset is in clear (never locked out, see KeystoreKeysets). */
    private val requireKeystore: () -> Boolean = { true },
) {

    private val dir = File(context.filesDir, "attachments").apply { mkdirs() }
    private val viewDir get() = File(context.cacheDir, "view").apply { mkdirs() }

    private val aead: StreamingAead by lazy {
        StreamingAeadConfig.register()
        val template = KeyTemplates.get("AES256_GCM_HKDF_4KB")
        (if (requireKeystore()) {
            com.example.tuio.crypto.KeystoreKeysets.build(context, "tuio_files_keyset", "tuio_keyset", template, "android-keystore://tuio_master_key")
        } else {
            AndroidKeysetManager.Builder()
                .withSharedPref(context, "tuio_files_keyset", "tuio_keyset")
                .withKeyTemplate(template)
                .withMasterKeyUri("android-keystore://tuio_master_key")
                .build()
        })
            .keysetHandle
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
    }

    private fun file(key: String): File {
        // Defense in depth: the key can never contain path separators.
        require(KEY_REGEX.matches(key)) { "Chiave allegato non valida" }
        return File(dir, "$key.bin")
    }
    private fun aad(uuid: String) = "tuio-file:$uuid".toByteArray()

    fun openInput(uuid: String): InputStream = aead.newDecryptingStream(FileInputStream(file(uuid)), aad(uuid))

    fun openOutput(uuid: String): OutputStream = aead.newEncryptingStream(FileOutputStream(file(uuid)), aad(uuid))

    fun delete(uuid: String) {
        file(uuid).delete()
        thumbCache.snapshot().keys.filter { it.startsWith("$uuid:") }.forEach(thumbCache::remove)
    }

    fun exists(uuid: String): Boolean = file(uuid).exists()

    /** Disk space used by an attachment (0 if not present). */
    fun sizeOf(uuid: String): Long = runCatching { file(uuid).length() }.getOrDefault(0L)

    /** Free space in the phone storage where Kumo saves attachments. */
    fun freeSpace(): Long = dir.usableSpace

    fun totalSpace(): Long = dir.totalSpace

    /**
     * Is there room for a file of [bytes] while keeping a margin free, so the phone never gets
     * completely full (other apps and Android itself need it)?
     */
    fun hasRoomFor(bytes: Long): Boolean = freeSpace() - bytes >= SAFETY_MARGIN

    /** Deletes all attachments (used only when restoring a backup). */
    fun wipeAll() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Copies (encrypting) a file chosen by the user. */
    fun import(uri: Uri, uuid: String, maxSize: Long): ImportedFile {
        val resolver = context.contentResolver
        var name = "file"
        var declaredSize = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) declaredSize = c.getLong(1)
            }
        }
        if (declaredSize > maxSize) throw IOException("File troppo grande")
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val input = resolver.openInputStream(uri) ?: throw IOException("Impossibile leggere il file")
        // Photos and videos: GPS location, phone model and other metadata removed (see MediaMetadata).
        return importStream(input, uuid, name, mime, maxSize, stripMetadata = true)
    }

    /**
     * "Normal" quality: a photo or video chosen by the user, downscaled (see [MediaCompressor]) and
     * then encrypted into the store. null = cannot be downscaled (unsuitable type, already light,
     * error): import the original with [import]. The plaintext downscaled copy is deleted right away.
     */
    suspend fun importShrunk(uri: Uri, uuid: String, maxSize: Long): ImportedFile? {
        val resolver = context.contentResolver
        var name = "file"
        var declaredSize = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) declaredSize = c.getLong(1)
                }
            }
        }
        val mime = resolver.getType(uri) ?: return null
        val video = com.example.tuio.media.MediaCompressor.isVideo(mime)
        if (!video && !com.example.tuio.media.MediaCompressor.isImage(mime)) return null
        val ext = if (video) "mp4" else "jpg"
        val tmp = runCatching { com.example.tuio.media.MediaCompressor.newTempFile(context, ext) }.getOrNull() ?: return null
        return try {
            val ok = if (video) com.example.tuio.media.MediaCompressor.shrinkVideo(context, uri, tmp)
            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                com.example.tuio.media.MediaCompressor.shrinkImage(context, uri, mime, declaredSize, tmp)
            }
            // Not lighter than the original (video already compressed, nearly static...): send the original.
            if (!ok || tmp.length() > maxSize || (declaredSize > 0 && tmp.length() >= declaredSize)) return null
            val base = name.substringBeforeLast('.', name).ifBlank { "file" }
            // Strip metadata here too (downscaled videos can keep the location).
            importStream(FileInputStream(tmp), uuid, "$base.$ext", if (video) "video/mp4" else "image/jpeg", maxSize, stripMetadata = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            tmp.delete()
        }
    }

    /**
     * A file that arrived from a linked computer, already encrypted in the store under [staged]
     * (it never exists in plaintext on this phone): copied as a normal attachment with photo and
     * video metadata stripped, like a file chosen on the phone. [staged] stays: the caller deletes it.
     */
    fun importStaged(staged: String, uuid: String, name: String, mime: String, maxSize: Long): ImportedFile =
        importStream(openInput(staged), uuid, name, mime, maxSize, stripMetadata = true)

    /** Deletes leftover entries named [prefix]… older than [olderThanMs] (e.g. transfers cut by a crash). */
    fun deleteStale(prefix: String, olderThanMs: Long) {
        val limit = System.currentTimeMillis() - olderThanMs
        dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".bin") && f.lastModified() < limit }
            ?.forEach { f -> runCatching { delete(f.name.removeSuffix(".bin")) } }
    }

    /** Encrypts a local app file (e.g. a just-recorded voice message) into the store. */
    fun importFile(file: File, uuid: String, mime: String, maxSize: Long): ImportedFile =
        importStream(FileInputStream(file), uuid, file.name, mime, maxSize)

    private fun importStream(
        source: InputStream, uuid: String, name: String, mime: String, maxSize: Long, stripMetadata: Boolean = false,
    ): ImportedFile {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var result = MediaMetadata.Result(mime, name)
        try {
            source.use { input ->
                openOutput(uuid).use { encrypted ->
                    // Everything written is counted (limit), added to the hash and encrypted.
                    val sink = object : OutputStream() {
                        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            size += len
                            if (size > maxSize) throw IOException("File troppo grande")
                            digest.update(b, off, len)
                            encrypted.write(b, off, len)
                        }
                    }
                    if (stripMetadata) result = MediaMetadata.copyStripped(mime, name, input, sink, maxSize)
                    else input.copyTo(sink, 64 * 1024)
                }
            }
        } catch (e: Exception) {
            delete(uuid)
            throw e
        }
        return ImportedFile(uuid, withExtension(Sanitize.fileName(result.name), result.mime), result.mime, size, digest.digest())
    }

    /**
     * The recipient infers the file type from the name (it doesn't trust the declared one): if the
     * name lacks the right extension (e.g. "1000034567" from the photo picker) it is added,
     * otherwise a photo would arrive as a generic document.
     */
    private fun withExtension(name: String, mime: String): String {
        if (Sanitize.mimeFor(name) == mime) return name
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: return name
        return "$name.$ext"
    }

    private companion object {
        val KEY_REGEX = Regex("^[A-Za-z0-9_-]{1,80}$")
        const val MAX_IMAGE_DECODE = 40L * 1024 * 1024
        const val MAX_ANIMATED_DECODE = 25L * 1024 * 1024
        /** Maximum side of a GIF's frames (prepared in the isolated process). */
        const val ANIMATED_PX = 360
        /** Thumbnails up to this side stay in memory (chat, gallery, avatars); large photos don't. */
        const val CACHE_MAX_PX = 720
        const val SAFETY_MARGIN = 200L * 1024 * 1024
        /** Side of a contact photo: enough for the large avatar on the contact screen. */
        const val AVATAR_PX = 512
        /** Longest side of a wallpaper: sharp on tablets too. */
        const val WALLPAPER_PX = 1600
    }

    // ------------------------------------------------------------ Contact photos

    /**
     * Saves a contact photo encrypted: centered square crop, downscaled to [AVATAR_PX].
     * Stays on this phone only (never sent to the contact).
     */
    fun saveAvatar(key: String, source: Bitmap) {
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(source, (source.width - side) / 2, (source.height - side) / 2, side, side)
        val scaled = if (side > AVATAR_PX) Bitmap.createScaledBitmap(square, AVATAR_PX, AVATAR_PX, true) else square
        try {
            openOutput(key).use { scaled.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        } catch (e: Exception) {
            delete(key)
            throw e
        }
    }

    fun loadAvatar(key: String): Bitmap? = thumbnail(key, AVATAR_PX)

    /** Chat wallpaper chosen by the user: downscaled (at most [WALLPAPER_PX]) and saved encrypted. */
    fun saveWallpaper(key: String, source: Bitmap) {
        val longest = maxOf(source.width, source.height)
        val bmp = if (longest > WALLPAPER_PX) {
            val f = WALLPAPER_PX.toFloat() / longest
            Bitmap.createScaledBitmap(source, (source.width * f).toInt().coerceAtLeast(1), (source.height * f).toInt().coerceAtLeast(1), true)
        } else source
        try {
            openOutput(key).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } catch (e: Exception) {
            delete(key)
            throw e
        }
    }

    /** Image chosen from the phone, decoded (downscaled) in memory only: no plaintext copy. */
    fun decodeUri(uri: Uri, maxPx: Int): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            var sample = 1
            while (longest / (sample * 2) >= maxPx) sample *= 2
            decoder.setTargetSampleSize(sample)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull()

    /**
     * Downscaled thumbnail of an image, decrypted in memory only and decoded in the isolated process
     * ([SafeDecoder]): an image crafted to exploit a decoder bug cannot reach keys, database or
     * attachments. The camera's EXIF orientation is applied.
     */
    fun thumbnail(uuid: String, maxPx: Int): Bitmap? = runCatching {
        val cacheKey = "$uuid:$maxPx"
        if (maxPx <= CACHE_MAX_PX) thumbCache.get(cacheKey)?.let { return it }
        if (file(uuid).length() > MAX_IMAGE_DECODE) return null
        val bytes = openInput(uuid).use { it.readBytes() }
        com.example.tuio.media.SafeDecoder.decodeBitmap(context, bytes, maxPx)
            ?.also { if (maxPx <= CACHE_MAX_PX) thumbCache.put(cacheKey, it) }
    }.getOrNull()

    /**
     * Already-decoded thumbnails, in memory only: when scrolling the chat a photo isn't decrypted
     * and decoded again every time it comes back on screen. At most one eighth of the app's memory;
     * emptied when the app goes to the background.
     */
    private val thumbCache = object : android.util.LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** The app goes to the background: decrypted thumbnails don't stay in memory. */
    fun clearThumbnails() = thumbCache.evictAll()

    /** Image received as bytes (e.g. group photo), decoded in the isolated process. */
    fun decodeReceived(bytes: ByteArray, maxPx: Int): Bitmap? =
        com.example.tuio.media.SafeDecoder.decodeBitmap(context, bytes, maxPx)

    /**
     * GIF (or animated WebP) decrypted in memory only, ready to animate in the chat.
     * Returns an animated drawable if the image is animated, otherwise a still image.
     */
    fun animatedDrawable(uuid: String): android.graphics.drawable.Drawable? = runCatching {
        if (file(uuid).length() > MAX_ANIMATED_DECODE) return null
        val bytes = openInput(uuid).use { it.readBytes() }
        com.example.tuio.media.SafeDecoder.decodeAnimated(context, bytes, ANIMATED_PX)
    }.getOrNull()

    /**
     * Decrypted random-access (seekable) channel: used by the video player to play and seek
     * forward/back without ever writing the plaintext video to disk.
     */
    fun openSeekable(uuid: String): SeekableByteChannel =
        primeSeekable(aead.newSeekableDecryptingChannel(FileInputStream(file(uuid)).channel, aad(uuid)))

    /** Decrypts into a temporary copy to open it with another app (deleted at the next launch). */
    fun exportForViewing(uuid: String, name: String): Uri {
        val out = File(File(viewDir, file(uuid).nameWithoutExtension).apply { mkdirs() }, Sanitize.fileName(name))
        openInput(uuid).use { input -> FileOutputStream(out).use { input.copyTo(it) } }
        return FileProvider.getUriForFile(context, "${context.packageName}.files", out)
    }

    /** Decrypts the file into a destination chosen by the user (e.g. Downloads). */
    fun exportTo(uuid: String, target: Uri) {
        val output = context.contentResolver.openOutputStream(target) ?: throw IOException("Destinazione non valida")
        openInput(uuid).use { input -> output.use { input.copyTo(it) } }
    }

    /**
     * Temporary file where the camera app saves a photo or video. It is encrypted into the store
     * right after capture and then deleted.
     */
    fun newCameraFile(video: Boolean): Pair<File, Uri> {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        val file = File(dir, if (video) "VID_$stamp.mp4" else "IMG_$stamp.jpg")
        return file to FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }

    /**
     * Image/GIF/sticker inserted from the keyboard or pasted: the read permission granted by the
     * keyboard is temporary, so it is copied RIGHT AWAY into a private file (same folder as the
     * camera, deleted after sending or cancelling and in any case at cleanup). The type stays the
     * real one (a GIF stays a GIF: it isn't downscaled). Above [maxBytes] = error.
     */
    fun stagePasted(uri: Uri, maxBytes: Long): Pair<File, Uri> {
        // Only content from other apps: never Kumo's own temporary files (e.g. a link put on the
        // clipboard by a malicious app to get a decrypted copy re-sent), as for "Share".
        if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT ||
            uri.authority?.substringAfterLast('@')?.trim().equals("${context.packageName}.files", ignoreCase = true)
        ) throw IOException("Origine non ammessa")
        val mime = context.contentResolver.getType(uri)?.lowercase()?.takeIf { it.startsWith("image/") }
            ?: throw IOException("Non è un'immagine")
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "png"
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "PASTE_${System.nanoTime()}.$ext")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Non leggibile")
            input.use { src ->
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("File troppo grande")
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return file to FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }

    /**
     * Playback fallback: decrypted copy in a PRIVATE app folder (not shared with other apps),
     * deleted when the video is closed and at every launch.
     */
    fun decryptForPlayback(uuid: String): File {
        val out = File(File(context.cacheDir, "play").apply { mkdirs() }, "${file(uuid).nameWithoutExtension}.media")
        if (!out.exists() || out.length() == 0L) {
            openInput(uuid).use { input -> FileOutputStream(out).use { input.copyTo(it, 256 * 1024) } }
        }
        return out
    }

    /** Deletes temporary plaintext copies (opened files, not-yet-encrypted shots, videos). */
    fun clearViewCache() {
        File(context.cacheDir, "view").deleteRecursively()
        // Camera: only abandoned shots (older than one hour). If Android killed Kumo while the camera
        // was open, Kumo restarts precisely when the shot is saved: the shot in progress (and its
        // folder) must not be deleted, otherwise the photo is lost.
        val cutoff = System.currentTimeMillis() - 60 * 60_000L
        File(context.cacheDir, "camera").listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        File(context.cacheDir, "play").deleteRecursively()
        File(context.cacheDir, "voice").deleteRecursively()
    }

    /** Temporary file for recording a voice message (encrypted and deleted as soon as it ends). */
    fun newVoiceFile(): File {
        val dir = File(context.cacheDir, "voice").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        return File(dir, "Vocale_$stamp.m4a")
    }
}
