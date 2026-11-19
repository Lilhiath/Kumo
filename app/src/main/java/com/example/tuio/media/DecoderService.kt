package com.example.tuio.media

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SharedMemory
import android.system.OsConstants
import java.nio.ByteBuffer

/**
 * Decodifica delle immagini RICEVUTE in un processo isolato (android:isolatedProcess): nessun
 * permesso, nessun accesso ai file di Kumo (chiavi, database, allegati), niente rete.
 *
 * I decoder di immagini di Android sono codice nativo e storicamente il modo più usato per attaccare
 * i telefoni con un'immagine costruita ad arte. Se un'immagine sfruttasse un difetto del decoder,
 * resterebbe chiusa qui dentro: al massimo questo processo si chiude e l'immagine non si vede.
 *
 * Riceve i byte dell'immagine (già decifrati dal processo principale) in una memoria condivisa e
 * restituisce solo pixel grezzi RGBA: il processo principale li copia in una Bitmap senza
 * interpretare nulla (vedi [SafeDecoder]).
 */
class DecoderService : Service() {

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != SafeDecoder.CODE_STATIC && code != SafeDecoder.CODE_ANIMATED) {
                return super.onTransact(code, data, reply, flags)
            }
            reply ?: return false
            data.enforceInterface(SafeDecoder.DESCRIPTOR)
            val input = SharedMemory.CREATOR.createFromParcel(data)
            val maxPx = data.readInt().coerceIn(1, SafeDecoder.MAX_OUTPUT_PX)
            val result = try {
                val bytes = input.use { shm ->
                    val buf = shm.mapReadOnly()
                    try {
                        ByteArray(buf.remaining()).also { buf.get(it) }
                    } finally {
                        SharedMemory.unmap(buf)
                    }
                }
                if (code == SafeDecoder.CODE_ANIMATED) decodeAnimated(bytes, maxPx) else decodeStatic(bytes, maxPx)
            } catch (_: Throwable) {
                null
            }
            if (result == null) {
                reply.writeInt(0)
                return true
            }
            reply.writeInt(1)
            reply.writeInt(result.width)
            reply.writeInt(result.height)
            reply.writeIntArray(result.durations)
            result.pixels.writeToParcel(reply, 0)
            result.pixels.close() // il Parcel ne ha già una copia del descrittore
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private class Decoded(val width: Int, val height: Int, val durations: IntArray, val pixels: SharedMemory)

    /** Immagine fissa, ridotta in modo che il lato più lungo non superi [maxPx]. */
    private fun decodeStatic(bytes: ByteArray, maxPx: Int): Decoded {
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (w <= 0 || h <= 0 || w > SafeDecoder.MAX_SOURCE_PX || h > SafeDecoder.MAX_SOURCE_PX) {
                throw IllegalArgumentException("Dimensioni non valide")
            }
            val scale = minOf(1f, maxPx.toFloat() / maxOf(w, h))
            d.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return pack(listOf(bmp.toArgb()), intArrayOf(0))
    }

    /**
     * GIF animata: i fotogrammi vengono disegnati qui (a intervalli regolari) e mandati come pixel.
     * Altri formati animati (WebP) diventano un'immagine fissa.
     */
    @Suppress("DEPRECATION")
    private fun decodeAnimated(bytes: ByteArray, maxPx: Int): Decoded? {
        val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
        if (movie == null || movie.width() <= 0 || movie.height() <= 0 || movie.duration() <= 0) {
            return decodeStatic(bytes, maxPx)
        }
        val w0 = movie.width()
        val h0 = movie.height()
        if (w0 > SafeDecoder.MAX_SOURCE_PX || h0 > SafeDecoder.MAX_SOURCE_PX) return null
        val scale = minOf(1f, maxPx.toFloat() / maxOf(w0, h0))
        val w = (w0 * scale).toInt().coerceAtLeast(1)
        val h = (h0 * scale).toInt().coerceAtLeast(1)
        val duration = movie.duration().coerceAtMost(SafeDecoder.MAX_ANIMATION_MS)
        // Fotogrammi entro un tetto di memoria: animazioni lunghe o grandi hanno meno fotogrammi.
        val budget = (SafeDecoder.MAX_ANIMATION_BYTES / (w.toLong() * h * 4)).toInt().coerceAtLeast(1)
        val count = minOf(budget, duration / SafeDecoder.FRAME_MS + 1, SafeDecoder.MAX_FRAMES).coerceAtLeast(1)
        val step = (duration / count).coerceAtLeast(1)
        val frames = ArrayList<Bitmap>(count)
        for (i in 0 until count) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.scale(w.toFloat() / w0, h.toFloat() / h0)
            movie.setTime(i * step)
            movie.draw(canvas, 0f, 0f)
            frames.add(bmp)
        }
        return pack(frames, IntArray(count) { step })
    }

    private fun Bitmap.toArgb(): Bitmap =
        if (config == Bitmap.Config.ARGB_8888) this else copy(Bitmap.Config.ARGB_8888, false)

    /** Tutti i fotogrammi (pixel ARGB), uno dopo l'altro, in una memoria condivisa in sola lettura. */
    private fun pack(frames: List<Bitmap>, durations: IntArray): Decoded {
        val w = frames[0].width
        val h = frames[0].height
        val shm = SharedMemory.create("kumo-pixels", w * h * 4 * frames.size)
        val buf = shm.mapReadWrite()
        try {
            val ints = buf.asIntBuffer()
            val row = IntArray(w * h)
            frames.forEach { it.getPixels(row, 0, w, 0, 0, w, h); ints.put(row); it.recycle() }
        } finally {
            SharedMemory.unmap(buf)
        }
        shm.setProtect(OsConstants.PROT_READ)
        return Decoded(w, h, durations, shm)
    }
}
