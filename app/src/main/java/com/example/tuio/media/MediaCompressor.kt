package com.example.tuio.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Qualità "normale" di invio: foto e video ridotti prima di entrare nell'archivio cifrato.
 * Attraverso Tor la banda è poca (spesso meno di 1 Mbit/s) e nei gruppi l'autore manda il file a
 * ogni membro: una foto da 7 MB diventa ~300 KB e arriva 20 volte prima, un video da 1080p a 720p
 * pesa 3-5 volte meno. A qualità massima si invia l'originale (vedi impostazioni).
 *
 * Il risultato è un file temporaneo in chiaro nella cache privata dell'app: chi chiama lo cifra
 * nell'archivio e lo cancella subito. Se qualcosa va storto si invia l'originale.
 */
object MediaCompressor {
    private const val TAG = "MediaCompressor"

    /** Lato più lungo delle foto ridotte (come le app di messaggistica più diffuse). */
    const val IMAGE_MAX_PX = 1600
    private const val IMAGE_QUALITY = 80

    /** Lato corto dei video ridotti (720p) e bitrate video: ~9 MB al minuto con l'audio. */
    private const val VIDEO_SHORT_SIDE = 720
    private const val VIDEO_BITRATE = 1_200_000

    /** Tipi di foto che si riducono; PNG con trasparenza, GIF e WebP (sticker) restano originali. */
    private val IMAGE_TYPES = setOf("image/jpeg", "image/jpg", "image/heic", "image/heif", "image/avif", "image/png")

    fun isImage(mime: String) = mime.lowercase() in IMAGE_TYPES
    fun isVideo(mime: String) = mime.lowercase().startsWith("video/")

    /** Cartella dei file temporanei (svuotata a ogni avvio, vedi [clearTemp]). */
    private fun tempDir(context: Context) = File(context.cacheDir, "shrink").apply { mkdirs() }

    fun newTempFile(context: Context, ext: String): File = File.createTempFile("shrink", ".$ext", tempDir(context))

    /** File temporanei rimasti da un'esportazione interrotta (app chiusa a metà). */
    fun clearTemp(context: Context) {
        tempDir(context).listFiles()?.forEach { it.delete() }
    }

    /**
     * Foto ridotta (al massimo [IMAGE_MAX_PX], JPEG) in [out]. false = va inviato l'originale
     * (tipo non adatto, foto già piccola, errore).
     */
    fun shrinkImage(context: Context, uri: Uri, mime: String, originalSize: Long, out: File): Boolean {
        if (!isImage(mime)) return false
        return runCatching {
            var longest = 0
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                val w = info.size.width
                val h = info.size.height
                longest = maxOf(w, h)
                if (longest > IMAGE_MAX_PX) {
                    val f = IMAGE_MAX_PX.toFloat() / longest
                    d.setTargetSize((w * f).roundToInt().coerceAtLeast(1), (h * f).roundToInt().coerceAtLeast(1))
                }
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try {
                // Trasparenza (sticker, loghi): in JPEG diventerebbe nera.
                if (mime.lowercase() == "image/png" && bmp.hasAlpha()) return false
                // Già piccola: non vale la pena ricomprimerla.
                if (longest <= IMAGE_MAX_PX && originalSize in 1..SMALL_IMAGE_BYTES) return false
                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, IMAGE_QUALITY, it) }
            } finally {
                bmp.recycle()
            }
            out.length() > 0 && (originalSize <= 0 || out.length() < originalSize)
        }.onFailure { Log.w(TAG, "Foto non ridotta: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    /**
     * Video ridotto a 720p H.264/AAC in [out]. false = va inviato l'originale (già leggero,
     * formato non supportato dal telefono, errore).
     */
    @OptIn(UnstableApi::class)
    suspend fun shrinkVideo(context: Context, uri: Uri, out: File): Boolean {
        val (shortSide, bitrate) = withContext(Dispatchers.IO) {
            runCatching {
                // Niente use{}: MediaMetadataRetriever è AutoCloseable solo da Android 10.
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(context, uri)
                    val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val b = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                    minOf(w, h) to b
                } finally {
                    r.release()
                }
            }.getOrDefault(0 to 0)
        }
        if (shortSide <= 0) return false
        // Già leggero (piccolo e con pochi bit al secondo): nessun guadagno.
        if (shortSide <= VIDEO_SHORT_SIDE && bitrate in 1..(VIDEO_BITRATE * 3 / 2)) return false
        val result = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val encoders = DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(VIDEO_BITRATE).build())
                    .build()
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            Log.w(TAG, "Video non ridotto: ${exportException.errorCodeName}")
                            if (cont.isActive) cont.resume(false)
                        }
                    })
                    .build()
                val videoEffects = if (shortSide > VIDEO_SHORT_SIDE) listOf(Presentation.createForShortSide(VIDEO_SHORT_SIDE)) else emptyList()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
                transformer.start(item, out.absolutePath)
                cont.invokeOnCancellation { transformer.cancel() }
            }
        }
        return result && out.length() > 0
    }

    /** Foto sotto questa dimensione (e già entro [IMAGE_MAX_PX]) si inviano così come sono. */
    private const val SMALL_IMAGE_BYTES = 500L * 1024
}
