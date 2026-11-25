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
 * Il canale di Tink non sa dire la propria dimensione (size()) prima della prima lettura, e il
 * lettore video/audio la chiede subito all'apertura: senza questo la riproduzione falliva in
 * silenzio (video neri, vocali muti). Si legge un byte e si torna all'inizio.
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

/** Metadati di un file importato nell'archivio cifrato. */
class ImportedFile(val uuid: String, val name: String, val mime: String, val size: Long, val sha256: ByteArray)

/**
 * Archivio cifrato degli allegati.
 *
 * Ogni file è cifrato a flussi (AES-256-GCM con HKDF, segmenti da 4 KB) con una chiave a sua
 * volta protetta dall'Android Keystore. Nemmeno con accesso al file system si possono leggere
 * immagini o documenti. I file in chiaro esistono solo, temporaneamente, quando l'utente
 * sceglie di aprirli con un'altra app.
 */
class AttachmentStore(private val context: Context) {

    private val dir = File(context.filesDir, "attachments").apply { mkdirs() }
    private val viewDir get() = File(context.cacheDir, "view").apply { mkdirs() }

    private val aead: StreamingAead by lazy {
        StreamingAeadConfig.register()
        AndroidKeysetManager.Builder()
            .withSharedPref(context, "tuio_files_keyset", "tuio_keyset")
            .withKeyTemplate(KeyTemplates.get("AES256_GCM_HKDF_4KB"))
            .withMasterKeyUri("android-keystore://tuio_master_key")
            .build()
            .keysetHandle
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
    }

    private fun file(key: String): File {
        // Difesa in profondità: la chiave non può mai contenere separatori di percorso.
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

    /** Spazio occupato su disco da un allegato (0 se non presente). */
    fun sizeOf(uuid: String): Long = runCatching { file(uuid).length() }.getOrDefault(0L)

    /** Spazio libero nella memoria del telefono dove Kumo salva gli allegati. */
    fun freeSpace(): Long = dir.usableSpace

    fun totalSpace(): Long = dir.totalSpace

    /**
     * C'è posto per un file di [bytes] lasciando libero un margine, così il telefono non resta mai
     * completamente pieno (altre app e Android stesso ne hanno bisogno)?
     */
    fun hasRoomFor(bytes: Long): Boolean = freeSpace() - bytes >= SAFETY_MARGIN

    /** Cancella tutti gli allegati (usato solo dal ripristino di un backup). */
    fun wipeAll() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Copia (cifrando) un file scelto dall'utente. */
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
        // Foto e video: via posizione GPS, modello del telefono e altri metadati (vedi MediaMetadata).
        return importStream(input, uuid, name, mime, maxSize, stripMetadata = true)
    }

    /**
     * Qualità "normale": foto o video scelto dall'utente, ridotto (vedi [MediaCompressor]) e poi
     * cifrato nell'archivio. null = non riducibile (tipo non adatto, già leggero, errore): si
     * importa l'originale con [import]. La copia ridotta in chiaro viene cancellata subito.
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
            // Non più leggero dell'originale (video già compresso, quasi fermo...): si invia l'originale.
            if (!ok || tmp.length() > maxSize || (declaredSize > 0 && tmp.length() >= declaredSize)) return null
            val base = name.substringBeforeLast('.', name).ifBlank { "file" }
            // Anche qui via i metadati (i video ridotti possono conservare la posizione).
            importStream(FileInputStream(tmp), uuid, "$base.$ext", if (video) "video/mp4" else "image/jpeg", maxSize, stripMetadata = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            tmp.delete()
        }
    }

    /** Cifra un file locale dell'app (es. un vocale appena registrato) nell'archivio. */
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
                    // Tutto ciò che viene scritto è contato (limite), sommato all'hash e cifrato.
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
     * Chi riceve deduce il tipo del file dal nome (non si fida di quello dichiarato): se il nome non
     * ha l'estensione giusta (es. "1000034567" dal selettore foto) la si aggiunge, altrimenti una
     * foto arriverebbe come documento generico.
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
        /** Lato massimo dei fotogrammi di una GIF (preparati nel processo isolato). */
        const val ANIMATED_PX = 360
        /** Anteprime fino a questo lato restano in memoria (chat, galleria, avatar); le foto grandi no. */
        const val CACHE_MAX_PX = 720
        const val SAFETY_MARGIN = 200L * 1024 * 1024
        /** Lato della foto di un contatto: basta per l'avatar grande della scheda. */
        const val AVATAR_PX = 512
        /** Lato più lungo di uno sfondo: nitido anche sui tablet. */
        const val WALLPAPER_PX = 1600
    }

    // ------------------------------------------------------------ Foto dei contatti

    /**
     * Salva cifrata la foto di un contatto: ritaglio quadrato centrale, ridotta a [AVATAR_PX].
     * Resta solo su questo telefono (non viene mai inviata al contatto).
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

    /** Sfondo di chat scelto dall'utente: ridotto (al massimo [WALLPAPER_PX]) e salvato cifrato. */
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

    /** Immagine scelta dal telefono, decodificata (ridotta) solo in memoria: nessuna copia in chiaro. */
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
     * Anteprima ridotta di un'immagine, decifrata solo in memoria e decodificata nel processo
     * isolato ([SafeDecoder]): un'immagine costruita per sfruttare un difetto del decoder non può
     * raggiungere chiavi, database o allegati. L'orientamento EXIF della fotocamera viene applicato.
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
     * Anteprime già decodificate, solo in memoria: scorrendo la chat una foto non viene decifrata e
     * decodificata di nuovo ogni volta che torna sullo schermo. Un ottavo della memoria dell'app al
     * massimo; svuotata quando l'app va in background.
     */
    private val thumbCache = object : android.util.LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** L'app va in background: le anteprime decifrate non restano in memoria. */
    fun clearThumbnails() = thumbCache.evictAll()

    /** Immagine ricevuta come byte (es. foto del gruppo), decodificata nel processo isolato. */
    fun decodeReceived(bytes: ByteArray, maxPx: Int): Bitmap? =
        com.example.tuio.media.SafeDecoder.decodeBitmap(context, bytes, maxPx)

    /**
     * GIF (o WebP animata) decifrata solo in memoria, pronta da animare nella chat.
     * Restituisce un AnimatedImageDrawable se l'immagine è animata, altrimenti un'immagine fissa.
     */
    fun animatedDrawable(uuid: String): android.graphics.drawable.Drawable? = runCatching {
        if (file(uuid).length() > MAX_ANIMATED_DECODE) return null
        val bytes = openInput(uuid).use { it.readBytes() }
        com.example.tuio.media.SafeDecoder.decodeAnimated(context, bytes, ANIMATED_PX)
    }.getOrNull()

    /**
     * Canale decifrato con accesso casuale (seek): usato dal lettore video per riprodurre e
     * saltare avanti/indietro senza mai scrivere il video in chiaro su disco.
     */
    fun openSeekable(uuid: String): SeekableByteChannel =
        primeSeekable(aead.newSeekableDecryptingChannel(FileInputStream(file(uuid)).channel, aad(uuid)))

    /** Decifra in una copia temporanea per aprirla con un'altra app (cancellata al prossimo avvio). */
    fun exportForViewing(uuid: String, name: String): Uri {
        val out = File(File(viewDir, file(uuid).nameWithoutExtension).apply { mkdirs() }, Sanitize.fileName(name))
        openInput(uuid).use { input -> FileOutputStream(out).use { input.copyTo(it) } }
        return FileProvider.getUriForFile(context, "${context.packageName}.files", out)
    }

    /** Decifra il file in una destinazione scelta dall'utente (es. Download). */
    fun exportTo(uuid: String, target: Uri) {
        val output = context.contentResolver.openOutputStream(target) ?: throw IOException("Destinazione non valida")
        openInput(uuid).use { input -> output.use { input.copyTo(it) } }
    }

    /**
     * File temporaneo in cui l'app fotocamera salva una foto o un video. Viene cifrato
     * nell'archivio appena scattato e poi cancellato.
     */
    fun newCameraFile(video: Boolean): Pair<File, Uri> {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        val file = File(dir, if (video) "VID_$stamp.mp4" else "IMG_$stamp.jpg")
        return file to FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }

    /**
     * Immagine/GIF/sticker inserita dalla tastiera o incollata: il permesso di lettura concesso
     * dalla tastiera è temporaneo, quindi la si copia SUBITO in un file privato (stessa cartella
     * della fotocamera, cancellato dopo l'invio o l'annullamento e comunque alla pulizia). Il tipo
     * resta quello vero (una GIF resta GIF: non viene ridotta). Oltre [maxBytes] = errore.
     */
    fun stagePasted(uri: Uri, maxBytes: Long): Pair<File, Uri> {
        // Solo contenuti di altre app: mai i file temporanei di Kumo stessa (es. un link messo negli
        // appunti da un'app malevola per far reinviare una copia decifrata), come per "Condividi".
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
     * Ripiego per la riproduzione: copia decifrata in una cartella PRIVATA dell'app (non
     * condivisa con altre app), cancellata alla chiusura del video e a ogni avvio.
     */
    fun decryptForPlayback(uuid: String): File {
        val out = File(File(context.cacheDir, "play").apply { mkdirs() }, "${file(uuid).nameWithoutExtension}.media")
        if (!out.exists() || out.length() == 0L) {
            openInput(uuid).use { input -> FileOutputStream(out).use { input.copyTo(it, 256 * 1024) } }
        }
        return out
    }

    /** Elimina le copie in chiaro temporanee (file aperti, scatti non ancora cifrati, video). */
    fun clearViewCache() {
        File(context.cacheDir, "view").deleteRecursively()
        // Fotocamera: solo gli scatti abbandonati (più vecchi di un'ora). Se Android ha chiuso Kumo
        // mentre la fotocamera era aperta, è proprio salvando lo scatto che Kumo si riavvia: lo
        // scatto in corso (e la sua cartella) non va cancellato, altrimenti la foto si perde.
        val cutoff = System.currentTimeMillis() - 60 * 60_000L
        File(context.cacheDir, "camera").listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        File(context.cacheDir, "play").deleteRecursively()
        File(context.cacheDir, "voice").deleteRecursively()
    }

    /** File temporaneo per la registrazione di un vocale (cifrato e cancellato appena finita). */
    fun newVoiceFile(): File {
        val dir = File(context.cacheDir, "voice").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        return File(dir, "Vocale_$stamp.m4a")
    }
}
