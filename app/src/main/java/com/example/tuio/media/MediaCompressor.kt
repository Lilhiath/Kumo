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
 * "Normal" sending quality: photos and videos are downscaled before entering the encrypted store.
 * Bandwidth over Tor is low (often under 1 Mbit/s) and in groups the author sends the file to
 * every member: a 7 MB photo becomes ~300 KB and arrives 20 times sooner, a video from 1080p to
 * 720p is 3-5 times smaller. At maximum quality the original is sent (see settings).
 *
 * The result is a plaintext temporary file in the app's private cache: the caller encrypts it
 * into the store and deletes it right away. If anything goes wrong the original is sent.
 */
object MediaCompressor {
    private const val TAG = "MediaCompressor"

    /** Longest side of downscaled photos (like the most popular messaging apps). */
    const val IMAGE_MAX_PX = 1600
    private const val IMAGE_QUALITY = 80

    /** Short side of downscaled videos (720p) and video bitrate: ~9 MB per minute with audio. */
    private const val VIDEO_SHORT_SIDE = 720
    private const val VIDEO_BITRATE = 1_200_000

    /** Photo types that get downscaled; PNG with transparency, GIF and WebP (stickers) stay original. */
    private val IMAGE_TYPES = setOf("image/jpeg", "image/jpg", "image/heic", "image/heif", "image/avif", "image/png")

    fun isImage(mime: String) = mime.lowercase() in IMAGE_TYPES
    fun isVideo(mime: String) = mime.lowercase().startsWith("video/")

    /** Temporary files folder (emptied at every launch, see [clearTemp]). */
    private fun tempDir(context: Context) = File(context.cacheDir, "shrink").apply { mkdirs() }

    fun newTempFile(context: Context, ext: String): File = File.createTempFile("shrink", ".$ext", tempDir(context))

    /** Temporary files left over from an interrupted export (app closed halfway). */
    fun clearTemp(context: Context) {
        tempDir(context).listFiles()?.forEach { it.delete() }
    }

    /**
     * Downscaled photo (at most [IMAGE_MAX_PX], JPEG) in [out]. false = send the original
     * (unsuitable type, photo already small, error).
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
                // Transparency (stickers, logos): in JPEG it would turn black.
                if (mime.lowercase() == "image/png" && bmp.hasAlpha()) return false
                // Already small: not worth recompressing.
                if (longest <= IMAGE_MAX_PX && originalSize in 1..SMALL_IMAGE_BYTES) return false
                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, IMAGE_QUALITY, it) }
            } finally {
                bmp.recycle()
            }
            out.length() > 0 && (originalSize <= 0 || out.length() < originalSize)
        }.onFailure { Log.w(TAG, "Foto non ridotta: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    /**
     * Video downscaled to 720p H.264/AAC in [out]. false = send the original (already light,
     * format not supported by the phone, error).
     */
    @OptIn(UnstableApi::class)
    suspend fun shrinkVideo(context: Context, uri: Uri, out: File): Boolean {
        val (shortSide, bitrate) = withContext(Dispatchers.IO) {
            runCatching {
                // No use{}: MediaMetadataRetriever is AutoCloseable only since Android 10.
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
        // Already light (small and with a low bitrate): nothing to gain.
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

    /** Photos below this size (and already within [IMAGE_MAX_PX]) are sent as they are. */
    private const val SMALL_IMAGE_BYTES = 500L * 1024
}
