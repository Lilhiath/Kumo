package com.example.tuio.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lato "sicuro" della decodifica delle immagini ricevute: i byte vanno al processo isolato
 * [DecoderService], che restituisce solo pixel grezzi. Qui non si interpreta nessun formato:
 * si controllano le dimensioni dichiarate e si copiano i pixel in una Bitmap. Anche un processo
 * di decodifica compromesso può al massimo restituire un'immagine sbagliata.
 *
 * Da chiamare SOLO fuori dal thread principale (attende il collegamento al servizio).
 */
object SafeDecoder {
    internal const val DESCRIPTOR = "com.example.tuio.media.Decoder"
    internal const val CODE_STATIC = IBinder.FIRST_CALL_TRANSACTION
    internal const val CODE_ANIMATED = IBinder.FIRST_CALL_TRANSACTION + 1

    /** Immagini sorgente oltre questo lato vengono rifiutate (protezione da immagini "bomba"). */
    internal const val MAX_SOURCE_PX = 16_384
    /** Lato massimo dell'immagine restituita. */
    internal const val MAX_OUTPUT_PX = 4_096
    internal const val MAX_FRAMES = 150
    internal const val FRAME_MS = 80
    internal const val MAX_ANIMATION_MS = 15_000
    /** Tetto di memoria dei fotogrammi di una GIF: con più GIF a schermo l'app resta leggera. */
    internal const val MAX_ANIMATION_BYTES = 16L * 1024 * 1024
    private const val MAX_INPUT_BYTES = 64 * 1024 * 1024
    private const val TAG = "SafeDecoder"

    private val lock = Any()
    @Volatile private var binder: IBinder? = null
    private var connection: ServiceConnection? = null
    @Volatile private var appContext: Context? = null
    /** Il processo di decodifica si chiude dopo un minuto senza immagini da decodificare (memoria). */
    private const val IDLE_UNBIND_MS = 60_000L
    private val idle = android.os.Handler(Looper.getMainLooper())
    private val unbindIdle = Runnable { appContext?.let { reset(it) } }

    /** Immagine fissa ridotta a [maxPx] sul lato più lungo, oppure null se non è un'immagine valida. */
    fun decodeBitmap(context: Context, bytes: ByteArray, maxPx: Int): Bitmap? =
        decode(context, bytes, maxPx, animated = false)?.first?.firstOrNull()

    /** GIF animata (fotogrammi preparati nel processo isolato) o immagine fissa. */
    fun decodeAnimated(context: Context, bytes: ByteArray, maxPx: Int): Drawable? {
        val (frames, durations) = decode(context, bytes, maxPx, animated = true) ?: return null
        if (frames.size == 1) return BitmapDrawable(context.resources, frames[0])
        return AnimationDrawable().apply {
            frames.forEachIndexed { i, bmp -> addFrame(BitmapDrawable(context.resources, bmp), durations[i].coerceIn(20, 1_000)) }
            isOneShot = false
        }
    }

    private fun decode(context: Context, bytes: ByteArray, maxPx: Int, animated: Boolean): Pair<List<Bitmap>, IntArray>? {
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "Decodifica chiesta dal thread principale: ignorata")
            return null
        }
        val target = maxPx.coerceIn(1, MAX_OUTPUT_PX)
        appContext = context.applicationContext
        idle.removeCallbacks(unbindIdle)
        try {
            return decodeWithRetry(context, bytes, target, animated)
        } finally {
            idle.postDelayed(unbindIdle, IDLE_UNBIND_MS)
        }
    }

    private fun decodeWithRetry(context: Context, bytes: ByteArray, target: Int, animated: Boolean): Pair<List<Bitmap>, IntArray>? {
        repeat(2) { attempt ->
            val b = binder(context) ?: return null
            try {
                return transact(b, bytes, target, animated)
            } catch (e: android.os.DeadObjectException) {
                // Il processo di decodifica si è chiuso (immagine malevola o memoria finita): lo si
                // riavvia una volta per le immagini successive, questa non si mostra.
                Log.w(TAG, "Processo di decodifica terminato")
                reset(context)
                if (attempt == 1) return null
            } catch (e: Exception) {
                Log.w(TAG, "Decodifica fallita: ${e.javaClass.simpleName}")
                return null
            }
        }
        return null
    }

    private fun transact(b: IBinder, bytes: ByteArray, maxPx: Int, animated: Boolean): Pair<List<Bitmap>, IntArray>? {
        val input = SharedMemory.create("kumo-image", bytes.size)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val w = input.mapReadWrite()
            try { w.put(bytes) } finally { SharedMemory.unmap(w) }
            input.setProtect(OsConstants.PROT_READ)
            data.writeInterfaceToken(DESCRIPTOR)
            input.writeToParcel(data, 0)
            data.writeInt(maxPx)
            b.transact(if (animated) CODE_ANIMATED else CODE_STATIC, data, reply, 0)
            if (reply.readInt() != 1) return null
            val width = reply.readInt()
            val height = reply.readInt()
            val durations = reply.createIntArray() ?: return null
            val pixels = SharedMemory.CREATOR.createFromParcel(reply)
            pixels.use { shm ->
                // Valori dal processo isolato: mai fidarsi, si controlla tutto prima di copiare.
                if (width !in 1..MAX_OUTPUT_PX || height !in 1..MAX_OUTPUT_PX) return null
                if (durations.isEmpty() || durations.size > MAX_FRAMES) return null
                val frameInts = width * height
                if (frameInts.toLong() * 4 * durations.size > shm.size) return null
                val buf = shm.mapReadOnly()
                try {
                    val ints = buf.asIntBuffer()
                    val row = IntArray(frameInts)
                    val frames = durations.indices.map {
                        ints.get(row)
                        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                            setPixels(row, 0, width, 0, 0, width, height)
                        }
                    }
                    return frames to durations
                } finally {
                    SharedMemory.unmap(buf)
                }
            }
        } finally {
            input.close()
            data.recycle()
            reply.recycle()
        }
    }

    private fun binder(context: Context): IBinder? {
        binder?.takeIf { it.isBinderAlive }?.let { return it }
        synchronized(lock) {
            binder?.takeIf { it.isBinderAlive }?.let { return it }
            reset(context)
            val latch = CountDownLatch(1)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    binder = service
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    binder = null
                }

                override fun onNullBinding(name: ComponentName?) {
                    latch.countDown()
                }
            }
            val app = context.applicationContext
            val bound = runCatching {
                app.bindService(Intent(app, DecoderService::class.java), conn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) return null
            connection = conn
            latch.await(5, TimeUnit.SECONDS)
            return binder
        }
    }

    private fun reset(context: Context) = synchronized(lock) {
        binder = null
        connection?.let { runCatching { context.applicationContext.unbindService(it) } }
        connection = null
    }
}
